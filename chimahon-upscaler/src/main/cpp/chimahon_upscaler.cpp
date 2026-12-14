#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <jni.h>

#if defined(__aarch64__)
#include <arm_neon.h>
#define HAS_NEON 1
#else
#define HAS_NEON 0
#endif

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <mutex>
#include <thread>
#include <vector>

#include "gpu.h"
#include "gpu_context.h"
#include "net.h"
#include "pipelinecache.h"

#define LOG_TAG "ChimahonUpscaler"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace chimahon_gpu {

namespace {
std::once_flag g_gpu_init_flag;
GpuProfile g_gpu_profile{};
ncnn::PipelineCache* g_pipeline_cache = nullptr;
} // namespace

const GpuProfile& ensure_gpu_initialized() {
    std::call_once(g_gpu_init_flag, []() {
        const int rc = ncnn::create_gpu_instance();
        const int count = (rc == 0) ? ncnn::get_gpu_count() : 0;
        if (rc == 0 && count > 0) {
            int best_idx = ncnn::get_default_gpu_index();
            if (best_idx < 0 || best_idx >= count) {
                best_idx = 0;
            }
            // Prefer a discrete desktop GPU (type == 0) or NVIDIA vendor (0x10de) when multiple
            // Vulkan devices are exposed (e.g. desktop hybrid graphics or Venus passthrough).
            uint32_t best_score = 0;
            bool found_discrete = false;
            for (int i = 0; i < count; ++i) {
                const ncnn::GpuInfo& info = ncnn::get_gpu_info(i);
                const bool is_discrete = (info.type() == 0) || (info.vendor_id() == kVendorNvidia);
                const uint32_t score = info.rough_score();
                if (is_discrete && (!found_discrete || score > best_score)) {
                    best_idx = i;
                    best_score = score;
                    found_discrete = true;
                }
            }

            const ncnn::GpuInfo& chosen = ncnn::get_gpu_info(best_idx);
            g_gpu_profile.vulkan_available = true;
            g_gpu_profile.device_index = best_idx;
            g_gpu_profile.device_type = chosen.type();
            g_gpu_profile.vendor_id = chosen.vendor_id();
            g_gpu_profile.is_adreno = (chosen.vendor_id() == kVendorQualcomm);
            g_gpu_profile.is_discrete_desktop =
                !g_gpu_profile.is_adreno &&
                ((chosen.type() == 0) || (chosen.vendor_id() == kVendorNvidia));
            g_gpu_profile.support_cooperative_matrix = chosen.support_cooperative_matrix();
            g_pipeline_cache = new ncnn::PipelineCache(ncnn::get_gpu_device(best_idx));

            LOGI(
                "Vulkan GPU initialized (count=%d, idx=%d, name=%s, type=%d, vendor=0x%04x, desktop=%d, coopmat=%d)",
                count,
                best_idx,
                chosen.device_name(),
                chosen.type(),
                chosen.vendor_id(),
                g_gpu_profile.is_discrete_desktop ? 1 : 0,
                g_gpu_profile.support_cooperative_matrix ? 1 : 0
            );
        } else {
            g_gpu_profile.vulkan_available = false;
            LOGI("Vulkan GPU unavailable (rc=%d, count=%d); using CPU fallback", rc, count);
        }
    });
    return g_gpu_profile;
}

ncnn::PipelineCache* get_pipeline_cache() {
    ensure_gpu_initialized();
    return g_pipeline_cache;
}

} // namespace chimahon_gpu

namespace {

std::atomic<bool> g_ui_busy{false};
std::atomic<int64_t> g_cancel_generation{0};
std::atomic<int64_t> g_cancelled_request_id{0};

std::once_flag g_srgb_lut_flag;
float g_srgb_to_lin[256];
uint8_t g_lin_to_srgb[4096];

void ensure_srgb_luts() {
    std::call_once(g_srgb_lut_flag, []() {
        for (int i = 0; i < 256; ++i) {
            float c = i / 255.0f;
            g_srgb_to_lin[i] = (c <= 0.04045f)
                ? (c / 12.92f)
                : std::pow((c + 0.055f) / 1.055f, 2.4f);
        }
        for (int i = 0; i < 4096; ++i) {
            float lin = i / 4095.0f;
            float s = (lin <= 0.0031308f)
                ? (lin * 12.92f)
                : (1.055f * std::pow(lin, 1.0f / 2.4f) - 0.055f);
            int v = static_cast<int>(s * 255.0f + 0.5f);
            g_lin_to_srgb[i] = static_cast<uint8_t>(std::clamp(v, 0, 255));
        }
    });
}

inline uint8_t linear_to_srgb_u8(float lin) {
    int idx = static_cast<int>(lin * 4095.0f + 0.5f);
    if (idx <= 0) return 0;
    if (idx >= 4095) return 255;
    return g_lin_to_srgb[idx];
}

inline bool is_cancelled(int64_t expected_generation, int64_t request_id) {
    return g_cancel_generation.load(std::memory_order_acquire) > expected_generation ||
           (request_id != 0 && g_cancelled_request_id.load(std::memory_order_acquire) == request_id);
}

struct UpscalerContext {
    ncnn::Net net;
    int scale = 2;
    int prepadding = 18;
    bool shrink_pad = true;
    int align_multiple = 2;
    char input_blob[32] = {0};
    char output_blob[32] = {0};
    bool use_vulkan = false;
};

inline uint8_t float_to_u8(float v) {
    float scaled = v * 255.0f + 0.5f;
    if (scaled <= 0.0f) return 0;
    if (scaled >= 255.0f) return 255;
    return static_cast<uint8_t>(scaled);
}

inline uint8_t clamp_u8_int(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

// Mitchell-Netravali cubic kernel (B=1/3, C=1/3)
inline float mitchell_weight(float x) {
    x = std::fabs(x);
    if (x < 1.0f) {
        return ((7.0f * x - 12.0f) * x * x + 16.0f / 3.0f) / 6.0f;
    } else if (x < 2.0f) {
        return (((-7.0f / 3.0f * x + 12.0f) * x - 20.0f) * x + 32.0f / 3.0f) / 6.0f;
    }
    return 0.0f;
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_chimahon_upscaler_NativeUpscaler_nativeCreate(
    JNIEnv* env,
    jobject /* thiz */,
    jobject jAssetManager,
    jstring jParamAsset,
    jstring jBinAsset,
    jint scale,
    jint prepadding,
    jboolean shrinkPad,
    jint alignMultiple,
    jstring jInputBlob,
    jstring jOutputBlob
) {
    if (!jAssetManager || !jParamAsset || !jBinAsset || !jInputBlob || !jOutputBlob) {
        return 0;
    }

    AAssetManager* mgr = AAssetManager_fromJava(env, jAssetManager);
    if (!mgr) {
        LOGE("Failed to get AAssetManager");
        return 0;
    }

    const char* param_path = env->GetStringUTFChars(jParamAsset, nullptr);
    const char* bin_path = env->GetStringUTFChars(jBinAsset, nullptr);
    const char* in_blob = env->GetStringUTFChars(jInputBlob, nullptr);
    const char* out_blob = env->GetStringUTFChars(jOutputBlob, nullptr);

    const auto& gpu = chimahon_gpu::ensure_gpu_initialized();

    auto* ctx = new UpscalerContext();
    ctx->scale = scale;
    ctx->prepadding = prepadding;
    ctx->shrink_pad = (shrinkPad == JNI_TRUE);
    ctx->align_multiple = std::max(1, static_cast<int>(alignMultiple));
    std::snprintf(ctx->input_blob, sizeof(ctx->input_blob), "%s", in_blob);
    std::snprintf(ctx->output_blob, sizeof(ctx->output_blob), "%s", out_blob);

    ctx->use_vulkan = gpu.vulkan_available;
    ctx->net.opt.use_vulkan_compute = ctx->use_vulkan;
    ctx->net.opt.use_fp16_packed = true;
    ctx->net.opt.use_fp16_storage = true;
    ctx->net.opt.use_fp16_arithmetic = ctx->use_vulkan;
    ctx->net.opt.use_int8_storage = false;
    if (gpu.is_discrete_desktop) {
        // Discrete desktop GPUs (e.g. NVIDIA Vulkan) compile SPIR-V quickly and benefit
        // from shared/local memory and cooperative matrix paths.
        ctx->net.opt.use_shader_local_memory = true;
        ctx->net.opt.use_cooperative_matrix = gpu.support_cooperative_matrix;
    } else {
        // Keep cooperative matrix & shader local memory disabled on mobile GPUs (especially
        // Adreno 8xx) to avoid 60s+ SPIR-V shader compilation stalls.
        ctx->net.opt.use_cooperative_matrix = false;
        ctx->net.opt.use_shader_local_memory = false;
    }
#if defined(__x86_64__)
    const int hw_threads = static_cast<int>(std::thread::hardware_concurrency());
    ctx->net.opt.num_threads = std::clamp(hw_threads / 2, 4, 8);
#else
    ctx->net.opt.num_threads = 4;
#endif
    if (ctx->use_vulkan) {
        ctx->net.set_vulkan_device(gpu.device_index);
        if (auto* cache = chimahon_gpu::get_pipeline_cache()) {
            ctx->net.opt.pipeline_cache = cache;
        }
    }

    int ret_param = ctx->net.load_param(mgr, param_path);
    int ret_model = (ret_param == 0) ? ctx->net.load_model(mgr, bin_path) : -1;

    env->ReleaseStringUTFChars(jParamAsset, param_path);
    env->ReleaseStringUTFChars(jBinAsset, bin_path);
    env->ReleaseStringUTFChars(jInputBlob, in_blob);
    env->ReleaseStringUTFChars(jOutputBlob, out_blob);

    if (ret_param != 0 || ret_model != 0) {
        LOGE("Failed to load ncnn model (param=%d, model=%d)", ret_param, ret_model);
        delete ctx;
        return 0;
    }

    LOGI("Loaded upscaler model (scale=%d, vulkan=%d)", ctx->scale, ctx->use_vulkan ? 1 : 0);
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_chimahon_upscaler_NativeUpscaler_nativeUpscaleBitmap(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jobject srcBitmap,
    jobject dstBitmap,
    jint tileSize,
    jlong expectedGeneration,
    jlong requestId
) {
    if (handle == 0 || !srcBitmap || !dstBitmap) {
        return JNI_FALSE;
    }
    const int64_t expected_gen = static_cast<int64_t>(expectedGeneration);
    const int64_t req_id = static_cast<int64_t>(requestId);
    if (is_cancelled(expected_gen, req_id)) {
        return JNI_FALSE;
    }
    auto* ctx = reinterpret_cast<UpscalerContext*>(handle);

    AndroidBitmapInfo srcInfo{};
    AndroidBitmapInfo dstInfo{};
    if (AndroidBitmap_getInfo(env, srcBitmap, &srcInfo) != ANDROID_BITMAP_RESULT_SUCCESS ||
        AndroidBitmap_getInfo(env, dstBitmap, &dstInfo) != ANDROID_BITMAP_RESULT_SUCCESS) {
        LOGE("Failed to read AndroidBitmapInfo");
        return JNI_FALSE;
    }

    if (srcInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        dstInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        LOGE("Unsupported bitmap format (src=%d, dst=%d)", srcInfo.format, dstInfo.format);
        return JNI_FALSE;
    }

    const int w = static_cast<int>(srcInfo.width);
    const int h = static_cast<int>(srcInfo.height);
    const int scale = ctx->scale;
    if (static_cast<int>(dstInfo.width) != w * scale ||
        static_cast<int>(dstInfo.height) != h * scale) {
        LOGE("Output bitmap size mismatch");
        return JNI_FALSE;
    }

    void* srcRaw = nullptr;
    void* dstRaw = nullptr;
    if (AndroidBitmap_lockPixels(env, srcBitmap, &srcRaw) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return JNI_FALSE;
    }
    if (AndroidBitmap_lockPixels(env, dstBitmap, &dstRaw) != ANDROID_BITMAP_RESULT_SUCCESS) {
        AndroidBitmap_unlockPixels(env, srcBitmap);
        return JNI_FALSE;
    }

    const auto* srcPixels = static_cast<const uint8_t*>(srcRaw);
    auto* dstPixels = static_cast<uint8_t*>(dstRaw);
    const int srcStride = static_cast<int>(srcInfo.stride);
    const int dstStride = static_cast<int>(dstInfo.stride);

    const int tile = std::max(64, static_cast<int>(tileSize));
    const int prepad = ctx->prepadding;
    const int align = ctx->align_multiple;
    const float norm_vals[3] = {1.0f / 255.0f, 1.0f / 255.0f, 1.0f / 255.0f};

    const int xtiles = (w + tile - 1) / tile;
    const int ytiles = (h + tile - 1) / tile;
    bool ok = true;

    for (int yi = 0; yi < ytiles && ok; ++yi) {
        if (is_cancelled(expected_gen, req_id)) {
            LOGI("Upscale aborted mid-page before tile row %d/%d", yi, ytiles);
            ok = false;
            break;
        }
        const int tile_y0 = yi * tile;
        const int tile_y1 = std::min(tile_y0 + tile, h);
        const int tile_h = tile_y1 - tile_y0;
        const int extra_bottom = (align > 1)
            ? (((tile_h + align - 1) / align) * align - tile_h)
            : 0;

        const int req_y0 = tile_y0 - prepad;
        const int req_y1 = tile_y1 + prepad + extra_bottom;
        const int in_y0 = std::max(req_y0, 0);
        const int in_y1 = std::min(req_y1, h);
        const int border_top = in_y0 - req_y0;
        const int border_bottom = req_y1 - in_y1;

        for (int xi = 0; xi < xtiles && ok; ++xi) {
            if (is_cancelled(expected_gen, req_id)) {
                LOGI("Upscale aborted mid-page at tile (%d,%d)/%dx%d", xi, yi, xtiles, ytiles);
                ok = false;
                break;
            }
            int waited = 0;
            while (g_ui_busy.load(std::memory_order_relaxed) && waited < 600) {
                if (is_cancelled(expected_gen, req_id)) {
                    LOGI("Upscale aborted while UI busy at tile (%d,%d)/%dx%d", xi, yi, xtiles, ytiles);
                    ok = false;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(16));
                ++waited;
            }
            if (!ok || is_cancelled(expected_gen, req_id)) {
                ok = false;
                break;
            }

            const int tile_x0 = xi * tile;
            const int tile_x1 = std::min(tile_x0 + tile, w);
            const int tile_w = tile_x1 - tile_x0;
            const int extra_right = (align > 1)
                ? (((tile_w + align - 1) / align) * align - tile_w)
                : 0;

            const int req_x0 = tile_x0 - prepad;
            const int req_x1 = tile_x1 + prepad + extra_right;
            const int in_x0 = std::max(req_x0, 0);
            const int in_x1 = std::min(req_x1, w);
            const int border_left = in_x0 - req_x0;
            const int border_right = req_x1 - in_x1;

            ncnn::Mat in_mat = ncnn::Mat::from_pixels_roi(
                srcPixels,
                ncnn::Mat::PIXEL_RGBA2RGB,
                w,
                h,
                srcStride,
                in_x0,
                in_y0,
                in_x1 - in_x0,
                in_y1 - in_y0
            );
            in_mat.substract_mean_normalize(nullptr, norm_vals);

            ncnn::Mat in_padded;
            if (border_top > 0 || border_bottom > 0 || border_left > 0 || border_right > 0) {
                ncnn::copy_make_border(
                    in_mat,
                    in_padded,
                    border_top,
                    border_bottom,
                    border_left,
                    border_right,
                    ncnn::BORDER_REPLICATE,
                    0.0f
                );
            } else {
                in_padded = in_mat;
            }

            ncnn::Extractor ex = ctx->net.create_extractor();
            if (ex.input(ctx->input_blob, in_padded) != 0) {
                LOGE("ncnn extractor input failed");
                ok = false;
                break;
            }

            ncnn::Mat out_mat;
            if (ex.extract(ctx->output_blob, out_mat) != 0 || out_mat.empty() || out_mat.c < 3) {
                LOGE("ncnn extractor extract failed");
                ok = false;
                break;
            }
            if (is_cancelled(expected_gen, req_id)) {
                LOGI("Upscale aborted after tile (%d,%d)/%dx%d", xi, yi, xtiles, ytiles);
                ok = false;
                break;
            }

            const int crop_x = ctx->shrink_pad ? 0 : (prepad * scale);
            const int crop_y = ctx->shrink_pad ? 0 : (prepad * scale);
            const int out_w = tile_w * scale;
            const int out_h = tile_h * scale;

            if (crop_x + out_w > out_mat.w || crop_y + out_h > out_mat.h) {
                LOGE(
                    "Unexpected output tile size (%dx%d), expected at least (%dx%d)",
                    out_mat.w,
                    out_mat.h,
                    crop_x + out_w,
                    crop_y + out_h
                );
                ok = false;
                break;
            }

            const float* r_ch = out_mat.channel(0);
            const float* g_ch = out_mat.channel(1);
            const float* b_ch = out_mat.channel(2);
            const int mat_w = out_mat.w;
            const int dst_x0 = tile_x0 * scale;
            const int dst_y0 = tile_y0 * scale;

            for (int y = 0; y < out_h; ++y) {
                const int src_row = (crop_y + y) * mat_w + crop_x;
                uint8_t* dst_row = dstPixels + (dst_y0 + y) * dstStride + dst_x0 * 4;
                for (int x = 0; x < out_w; ++x) {
                    const int idx = src_row + x;
                    dst_row[x * 4 + 0] = float_to_u8(r_ch[idx]);
                    dst_row[x * 4 + 1] = float_to_u8(g_ch[idx]);
                    dst_row[x * 4 + 2] = float_to_u8(b_ch[idx]);
                    dst_row[x * 4 + 3] = 255;
                }
            }
        }
    }

    AndroidBitmap_unlockPixels(env, dstBitmap);
    AndroidBitmap_unlockPixels(env, srcBitmap);
    return ok ? JNI_TRUE : JNI_FALSE;
}

/**
 * 3-class sepia-safe page color classifier using median-centered YCbCr chroma dispersion.
 * Returns:
 *   0 = BW (pure grayscale)
 *   1 = TINTED (sepia / cream / yellowed paper: uniform chroma bias, low dispersion)
 *   2 = COLOR (true color illustration / cover / webtoon)
 */
extern "C" JNIEXPORT jint JNICALL
Java_chimahon_upscaler_NativeUpscaler_nativeClassifyPageColor(
    JNIEnv* env,
    jobject /* thiz */,
    jobject bitmap
) {
    if (!bitmap) return 0;
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return 0;
    }
    void* raw = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &raw) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return 0;
    }

    const auto* pixels = static_cast<const uint8_t*>(raw);
    const int w = static_cast<int>(info.width);
    const int h = static_cast<int>(info.height);
    const int stride = static_cast<int>(info.stride);
    const int stepX = std::max(1, w / 96);
    const int stepY = std::max(1, h / 96);

    int histCb[256] = {0};
    int histCr[256] = {0};
    std::vector<uint8_t> cbs;
    std::vector<uint8_t> crs;
    cbs.reserve(10000);
    crs.reserve(10000);

    for (int y = 0; y < h; y += stepY) {
        const uint8_t* row = pixels + y * stride;
        for (int x = 0; x < w; x += stepX) {
            const int r = row[x * 4 + 0];
            const int g = row[x * 4 + 1];
            const int b = row[x * 4 + 2];
            // BT.601 Cb, Cr in [0, 255] centered at 128
            int cb = 128 + ((-43 * r - 85 * g + 128 * b) >> 8);
            int cr = 128 + ((128 * r - 107 * g - 21 * b) >> 8);
            uint8_t ucb = clamp_u8_int(cb);
            uint8_t ucr = clamp_u8_int(cr);
            histCb[ucb]++;
            histCr[ucr]++;
            cbs.push_back(ucb);
            crs.push_back(ucr);
        }
    }

    AndroidBitmap_unlockPixels(env, bitmap);

    const int n = static_cast<int>(cbs.size());
    if (n == 0) return 0;

    auto find_median = [n](const int hist[256]) -> int {
        int acc = 0;
        const int half = n / 2;
        for (int i = 0; i < 256; ++i) {
            acc += hist[i];
            if (acc >= half) return i;
        }
        return 128;
    };

    const int medCb = find_median(histCb);
    const int medCr = find_median(histCr);

    int colorful = 0;
    const int threshSq = 14 * 14; // 14.0 chroma radius around page median
    for (int i = 0; i < n; ++i) {
        const int dcb = static_cast<int>(cbs[i]) - medCb;
        const int dcr = static_cast<int>(crs[i]) - medCr;
        if (dcb * dcb + dcr * dcr > threshSq) {
            colorful++;
        }
    }

    // > 3.5% pixels with true multi-hue chroma deviation from page median => COLOR
    if (colorful * 1000 > n * 35) {
        return 2;
    }
    // Check if the page median itself is tinted (cream/sepia paper)
    const int biasCb = medCb - 128;
    const int biasCr = medCr - 128;
    if (biasCb * biasCb + biasCr * biasCr > 36) {
        return 1; // TINTED
    }
    return 0; // BW
}

/**
 * C++/NEON pack RGBA_8888 bitmap region into a DirectByteBuffer for QNN HTP inference.
 * format:
 *   0 = uint8 NHWC RGB [1, inDim, inDim, 3]
 *   1 = float32 NCHW RGB [1, 3, inDim, inDim] (normalized 0..1)
 *   2 = uint8 NHWC Luminance Y [1, inDim, inDim, 1]
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_chimahon_upscaler_NativeUpscaler_nativePackQnnTile(
    JNIEnv* env,
    jobject /* thiz */,
    jobject srcBitmap,
    jobject dstDirectBuffer,
    jint startX,
    jint startY,
    jint inDim,
    jint format
) {
    if (!srcBitmap || !dstDirectBuffer || inDim <= 0) return JNI_FALSE;
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, srcBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return JNI_FALSE;
    }
    void* dstRaw = env->GetDirectBufferAddress(dstDirectBuffer);
    if (!dstRaw) return JNI_FALSE;
    void* srcRaw = nullptr;
    if (AndroidBitmap_lockPixels(env, srcBitmap, &srcRaw) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return JNI_FALSE;
    }

    const auto* src = static_cast<const uint8_t*>(srcRaw);
    const int w = static_cast<int>(info.width);
    const int h = static_cast<int>(info.height);
    const int stride = static_cast<int>(info.stride);
    const int x0 = static_cast<int>(startX);
    const int y0 = static_cast<int>(startY);
    const int dim = static_cast<int>(inDim);

    if (format == 0) {
        // uint8 NHWC RGB [1, dim, dim, 3]
        auto* dst = static_cast<uint8_t*>(dstRaw);
        for (int dy = 0; dy < dim; ++dy) {
            const int sy = std::clamp(y0 + dy, 0, h - 1);
            const uint8_t* srow = src + sy * stride;
            uint8_t* drow = dst + dy * dim * 3;
            int dx = 0;
            // Fast NEON interior span where x0 + dx is strictly inside [0, w - 16]
#if HAS_NEON
            while (dx < dim && (x0 + dx) < 0) {
                const uint8_t* p = srow;
                drow[dx * 3 + 0] = p[0];
                drow[dx * 3 + 1] = p[1];
                drow[dx * 3 + 2] = p[2];
                ++dx;
            }
            while (dx + 16 <= dim && (x0 + dx + 16) <= w) {
                uint8x16x4_t rgba = vld4q_u8(srow + (x0 + dx) * 4);
                uint8x16x3_t rgb;
                rgb.val[0] = rgba.val[0];
                rgb.val[1] = rgba.val[1];
                rgb.val[2] = rgba.val[2];
                vst3q_u8(drow + dx * 3, rgb);
                dx += 16;
            }
#endif
            for (; dx < dim; ++dx) {
                const int sx = std::clamp(x0 + dx, 0, w - 1);
                const uint8_t* p = srow + sx * 4;
                drow[dx * 3 + 0] = p[0];
                drow[dx * 3 + 1] = p[1];
                drow[dx * 3 + 2] = p[2];
            }
        }
    } else if (format == 1) {
        // float32 NCHW RGB [1, 3, dim, dim]
        auto* dst = static_cast<float*>(dstRaw);
        const int plane = dim * dim;
        float* rDst = dst;
        float* gDst = dst + plane;
        float* bDst = dst + plane * 2;
        constexpr float inv255 = 1.0f / 255.0f;
        for (int dy = 0; dy < dim; ++dy) {
            const int sy = std::clamp(y0 + dy, 0, h - 1);
            const uint8_t* srow = src + sy * stride;
            const int rowOff = dy * dim;
            for (int dx = 0; dx < dim; ++dx) {
                const int sx = std::clamp(x0 + dx, 0, w - 1);
                const uint8_t* p = srow + sx * 4;
                const int idx = rowOff + dx;
                rDst[idx] = p[0] * inv255;
                gDst[idx] = p[1] * inv255;
                bDst[idx] = p[2] * inv255;
            }
        }
    } else if (format == 2) {
        // uint8 NHWC Luminance Y [1, dim, dim, 1] using BT.601 fixed-point (77*R + 150*G + 29*B + 128) >> 8
        auto* dst = static_cast<uint8_t*>(dstRaw);
        for (int dy = 0; dy < dim; ++dy) {
            const int sy = std::clamp(y0 + dy, 0, h - 1);
            const uint8_t* srow = src + sy * stride;
            uint8_t* drow = dst + dy * dim;
            int dx = 0;
#if HAS_NEON
            while (dx < dim && (x0 + dx) < 0) {
                drow[dx] = static_cast<uint8_t>((77 * srow[0] + 150 * srow[1] + 29 * srow[2] + 128) >> 8);
                ++dx;
            }
            const uint8x8_t wR = vdup_n_u8(77);
            const uint8x8_t wG = vdup_n_u8(150);
            const uint8x8_t wB = vdup_n_u8(29);
            while (dx + 8 <= dim && (x0 + dx + 8) <= w) {
                uint8x8x4_t rgba = vld4_u8(srow + (x0 + dx) * 4);
                uint16x8_t acc = vmull_u8(rgba.val[0], wR);
                acc = vmlal_u8(acc, rgba.val[1], wG);
                acc = vmlal_u8(acc, rgba.val[2], wB);
                vst1_u8(drow + dx, vrshrn_n_u16(acc, 8));
                dx += 8;
            }
#endif
            for (; dx < dim; ++dx) {
                const int sx = std::clamp(x0 + dx, 0, w - 1);
                const uint8_t* p = srow + sx * 4;
                drow[dx] = static_cast<uint8_t>((77 * p[0] + 150 * p[1] + 29 * p[2] + 128) >> 8);
            }
        }
    }

    AndroidBitmap_unlockPixels(env, srcBitmap);
    return JNI_TRUE;
}

/**
 * C++/NEON unpack QNN HTP output DirectByteBuffer into RGBA_8888 dstBitmap.
 * format:
 *   0 = uint8 NHWC RGB [1, outDim, outDim, 3]
 *   1 = float32 NCHW RGB [1, 3, outDim, outDim]
 *   2 = uint8 NHWC Luminance Y [1, outDim, outDim, 1] (preserves tint/sepia via srcBitmap chroma if preserveTint)
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_chimahon_upscaler_NativeUpscaler_nativeUnpackQnnTile(
    JNIEnv* env,
    jobject /* thiz */,
    jobject srcDirectBuffer,
    jobject srcOrigBitmap,
    jobject dstBitmap,
    jint outDim,
    jint cropX,
    jint cropY,
    jint dstX0,
    jint dstY0,
    jint copyW,
    jint copyH,
    jint format,
    jboolean preserveTint
) {
    if (!srcDirectBuffer || !dstBitmap || outDim <= 0 || copyW <= 0 || copyH <= 0) {
        return JNI_FALSE;
    }
    AndroidBitmapInfo dstInfo{};
    if (AndroidBitmap_getInfo(env, dstBitmap, &dstInfo) != ANDROID_BITMAP_RESULT_SUCCESS ||
        dstInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return JNI_FALSE;
    }
    const void* srcRaw = env->GetDirectBufferAddress(srcDirectBuffer);
    if (!srcRaw) return JNI_FALSE;

    void* dstRaw = nullptr;
    if (AndroidBitmap_lockPixels(env, dstBitmap, &dstRaw) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return JNI_FALSE;
    }

    auto* dst = static_cast<uint8_t*>(dstRaw);
    const int dstStride = static_cast<int>(dstInfo.stride);
    const int odim = static_cast<int>(outDim);

    if (format == 0) {
        // uint8 NHWC RGB -> RGBA_8888
        const auto* src = static_cast<const uint8_t*>(srcRaw);
#if HAS_NEON
        const uint8x16_t alpha = vdupq_n_u8(255);
#endif
        for (int oy = 0; oy < copyH; ++oy) {
            const uint8_t* srow = src + ((cropY + oy) * odim + cropX) * 3;
            uint8_t* drow = dst + (dstY0 + oy) * dstStride + dstX0 * 4;
            int ox = 0;
#if HAS_NEON
            while (ox + 16 <= copyW) {
                uint8x16x3_t rgb = vld3q_u8(srow + ox * 3);
                uint8x16x4_t rgba;
                rgba.val[0] = rgb.val[0];
                rgba.val[1] = rgb.val[1];
                rgba.val[2] = rgb.val[2];
                rgba.val[3] = alpha;
                vst4q_u8(drow + ox * 4, rgba);
                ox += 16;
            }
#endif
            for (; ox < copyW; ++ox) {
                drow[ox * 4 + 0] = srow[ox * 3 + 0];
                drow[ox * 4 + 1] = srow[ox * 3 + 1];
                drow[ox * 4 + 2] = srow[ox * 3 + 2];
                drow[ox * 4 + 3] = 255;
            }
        }
    } else if (format == 1) {
        // float32 NCHW RGB -> RGBA_8888
        const auto* src = static_cast<const float*>(srcRaw);
        const int plane = odim * odim;
        const float* rCh = src;
        const float* gCh = src + plane;
        const float* bCh = src + plane * 2;
        for (int oy = 0; oy < copyH; ++oy) {
            const int sOff = (cropY + oy) * odim + cropX;
            uint8_t* drow = dst + (dstY0 + oy) * dstStride + dstX0 * 4;
            for (int ox = 0; ox < copyW; ++ox) {
                const int idx = sOff + ox;
                drow[ox * 4 + 0] = float_to_u8(rCh[idx]);
                drow[ox * 4 + 1] = float_to_u8(gCh[idx]);
                drow[ox * 4 + 2] = float_to_u8(bCh[idx]);
                drow[ox * 4 + 3] = 255;
            }
        }
    } else if (format == 2) {
        // uint8 NHWC Luminance Y -> RGBA_8888 (pure gray or sepia-preserved via srcOrigBitmap CbCr)
        const auto* srcY = static_cast<const uint8_t*>(srcRaw);
        if (preserveTint == JNI_TRUE && srcOrigBitmap != nullptr) {
            AndroidBitmapInfo origInfo{};
            void* origRaw = nullptr;
            if (AndroidBitmap_getInfo(env, srcOrigBitmap, &origInfo) == ANDROID_BITMAP_RESULT_SUCCESS &&
                origInfo.format == ANDROID_BITMAP_FORMAT_RGBA_8888 &&
                AndroidBitmap_lockPixels(env, srcOrigBitmap, &origRaw) == ANDROID_BITMAP_RESULT_SUCCESS) {
                const auto* orig = static_cast<const uint8_t*>(origRaw);
                const int ow = static_cast<int>(origInfo.width);
                const int oh = static_cast<int>(origInfo.height);
                const int oStride = static_cast<int>(origInfo.stride);
                for (int oy = 0; oy < copyH; ++oy) {
                    const uint8_t* yrow = srcY + (cropY + oy) * odim + cropX;
                    uint8_t* drow = dst + (dstY0 + oy) * dstStride + dstX0 * 4;
                    const int sy = std::clamp((dstY0 + oy) >> 1, 0, oh - 1);
                    const uint8_t* orow = orig + sy * oStride;
                    for (int ox = 0; ox < copyW; ++ox) {
                        const int sx = std::clamp((dstX0 + ox) >> 1, 0, ow - 1);
                        const uint8_t* op = orow + sx * 4;
                        const int oR = op[0], oG = op[1], oB = op[2];
                        const int oY = (77 * oR + 150 * oG + 29 * oB + 128) >> 8;
                        const int dY = static_cast<int>(yrow[ox]) - oY;
                        drow[ox * 4 + 0] = clamp_u8_int(oR + dY);
                        drow[ox * 4 + 1] = clamp_u8_int(oG + dY);
                        drow[ox * 4 + 2] = clamp_u8_int(oB + dY);
                        drow[ox * 4 + 3] = 255;
                    }
                }
                AndroidBitmap_unlockPixels(env, srcOrigBitmap);
            } else {
                preserveTint = JNI_FALSE;
            }
        }
        if (preserveTint != JNI_TRUE) {
#if HAS_NEON
            const uint8x16_t alpha = vdupq_n_u8(255);
#endif
            for (int oy = 0; oy < copyH; ++oy) {
                const uint8_t* yrow = srcY + (cropY + oy) * odim + cropX;
                uint8_t* drow = dst + (dstY0 + oy) * dstStride + dstX0 * 4;
                int ox = 0;
#if HAS_NEON
                while (ox + 16 <= copyW) {
                    uint8x16_t yv = vld1q_u8(yrow + ox);
                    uint8x16x4_t rgba;
                    rgba.val[0] = yv;
                    rgba.val[1] = yv;
                    rgba.val[2] = yv;
                    rgba.val[3] = alpha;
                    vst4q_u8(drow + ox * 4, rgba);
                    ox += 16;
                }
#endif
                for (; ox < copyW; ++ox) {
                    const uint8_t yv = yrow[ox];
                    drow[ox * 4 + 0] = yv;
                    drow[ox * 4 + 1] = yv;
                    drow[ox * 4 + 2] = yv;
                    drow[ox * 4 + 3] = 255;
                }
            }
        }
    }

    AndroidBitmap_unlockPixels(env, dstBitmap);
    return JNI_TRUE;
}

/**
 * Linear-light separable Mitchell-Netravali (B=1/3, C=1/3) downscaler for crisp,
 * moire-free Fold 8 OLED base-view fit. Converts sRGB -> linear via LUT before filtering
 * and linear -> sRGB via LUT on write, preventing dark-line haloing on fine manga lineart.
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_chimahon_upscaler_NativeUpscaler_nativeDownscaleMitchellLinear(
    JNIEnv* env,
    jobject /* thiz */,
    jobject srcBitmap,
    jobject dstBitmap
) {
    if (!srcBitmap || !dstBitmap) return JNI_FALSE;
    AndroidBitmapInfo srcInfo{};
    AndroidBitmapInfo dstInfo{};
    if (AndroidBitmap_getInfo(env, srcBitmap, &srcInfo) != ANDROID_BITMAP_RESULT_SUCCESS ||
        AndroidBitmap_getInfo(env, dstBitmap, &dstInfo) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return JNI_FALSE;
    }
    if (srcInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        dstInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return JNI_FALSE;
    }
    const int sw = static_cast<int>(srcInfo.width);
    const int sh = static_cast<int>(srcInfo.height);
    const int dw = static_cast<int>(dstInfo.width);
    const int dh = static_cast<int>(dstInfo.height);
    if (sw <= 0 || sh <= 0 || dw <= 0 || dh <= 0) return JNI_FALSE;

    void* srcRaw = nullptr;
    void* dstRaw = nullptr;
    if (AndroidBitmap_lockPixels(env, srcBitmap, &srcRaw) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return JNI_FALSE;
    }
    if (AndroidBitmap_lockPixels(env, dstBitmap, &dstRaw) != ANDROID_BITMAP_RESULT_SUCCESS) {
        AndroidBitmap_unlockPixels(env, srcBitmap);
        return JNI_FALSE;
    }

    ensure_srgb_luts();

    const auto* src = static_cast<const uint8_t*>(srcRaw);
    auto* dst = static_cast<uint8_t*>(dstRaw);
    const int srcStride = static_cast<int>(srcInfo.stride);
    const int dstStride = static_cast<int>(dstInfo.stride);

    struct Tap { int idx; float w; };
    auto build_taps = [](int inSize, int outSize, std::vector<int>& offsets, std::vector<Tap>& taps) {
        const float ratio = static_cast<float>(inSize) / static_cast<float>(outSize);
        const float filterScale = std::max(1.0f, ratio);
        const float support = 2.0f * filterScale;
        offsets.resize(outSize + 1);
        taps.clear();
        taps.reserve(outSize * (static_cast<int>(std::ceil(support * 2.0f)) + 2));
        for (int o = 0; o < outSize; ++o) {
            offsets[o] = static_cast<int>(taps.size());
            const float center = (o + 0.5f) * ratio - 0.5f;
            const int left = std::max(0, static_cast<int>(std::floor(center - support)));
            const int right = std::min(inSize - 1, static_cast<int>(std::ceil(center + support)));
            float sum = 0.0f;
            const int start = static_cast<int>(taps.size());
            for (int i = left; i <= right; ++i) {
                float w = mitchell_weight((i - center) / filterScale);
                if (std::fabs(w) > 1e-6f) {
                    taps.push_back({i, w});
                    sum += w;
                }
            }
            if (sum > 1e-6f) {
                const float inv = 1.0f / sum;
                for (int k = start; k < static_cast<int>(taps.size()); ++k) {
                    taps[k].w *= inv;
                }
            }
        }
        offsets[outSize] = static_cast<int>(taps.size());
    };

    std::vector<int> xOff, yOff;
    std::vector<Tap> xTaps, yTaps;
    build_taps(sw, dw, xOff, xTaps);
    build_taps(sh, dh, yOff, yTaps);

    // Horizontal pass into linear float32 buffer [sh, dw, 3]
    std::vector<float> tmp(static_cast<size_t>(sh) * dw * 3);
    for (int y = 0; y < sh; ++y) {
        const uint8_t* srow = src + y * srcStride;
        float* trow = tmp.data() + static_cast<size_t>(y) * dw * 3;
        for (int x = 0; x < dw; ++x) {
            float r = 0.0f, g = 0.0f, b = 0.0f;
            const int t0 = xOff[x], t1 = xOff[x + 1];
            for (int t = t0; t < t1; ++t) {
                const uint8_t* p = srow + xTaps[t].idx * 4;
                const float w = xTaps[t].w;
                r += g_srgb_to_lin[p[0]] * w;
                g += g_srgb_to_lin[p[1]] * w;
                b += g_srgb_to_lin[p[2]] * w;
            }
            trow[x * 3 + 0] = r;
            trow[x * 3 + 1] = g;
            trow[x * 3 + 2] = b;
        }
    }

    // Vertical pass + linear -> sRGB LUT
    for (int y = 0; y < dh; ++y) {
        uint8_t* drow = dst + y * dstStride;
        const int t0 = yOff[y], t1 = yOff[y + 1];
        for (int x = 0; x < dw; ++x) {
            float r = 0.0f, g = 0.0f, b = 0.0f;
            for (int t = t0; t < t1; ++t) {
                const float* p = tmp.data() + (static_cast<size_t>(yTaps[t].idx) * dw + x) * 3;
                const float w = yTaps[t].w;
                r += p[0] * w;
                g += p[1] * w;
                b += p[2] * w;
            }
            drow[x * 4 + 0] = linear_to_srgb_u8(r);
            drow[x * 4 + 1] = linear_to_srgb_u8(g);
            drow[x * 4 + 2] = linear_to_srgb_u8(b);
            drow[x * 4 + 3] = 255;
        }
    }

    AndroidBitmap_unlockPixels(env, dstBitmap);
    AndroidBitmap_unlockPixels(env, srcBitmap);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_chimahon_upscaler_NativeUpscaler_nativeSetUiBusy(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jboolean busy
) {
    g_ui_busy.store(busy == JNI_TRUE, std::memory_order_relaxed);
}

extern "C" JNIEXPORT void JNICALL
Java_chimahon_upscaler_NativeUpscaler_nativeSetCancelGeneration(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong generation
) {
    int64_t target = static_cast<int64_t>(generation);
    int64_t cur = g_cancel_generation.load(std::memory_order_acquire);
    while (target > cur &&
           !g_cancel_generation.compare_exchange_weak(
               cur, target, std::memory_order_acq_rel, std::memory_order_acquire)) {
    }
}

extern "C" JNIEXPORT void JNICALL
Java_chimahon_upscaler_NativeUpscaler_nativeCancelRequest(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong requestId
) {
    int64_t target = static_cast<int64_t>(requestId);
    int64_t cur = g_cancelled_request_id.load(std::memory_order_acquire);
    while (target > cur &&
           !g_cancelled_request_id.compare_exchange_weak(
               cur, target, std::memory_order_acq_rel, std::memory_order_acquire)) {
    }
}

extern "C" JNIEXPORT jintArray JNICALL
Java_chimahon_upscaler_NativeUpscaler_nativeGetGpuProfile(
    JNIEnv* env,
    jobject /* thiz */
) {
    const auto& gpu = chimahon_gpu::ensure_gpu_initialized();
    jint vals[4] = {
        gpu.vulkan_available ? 1 : 0,
        static_cast<jint>(gpu.device_type),
        static_cast<jint>(gpu.vendor_id),
        gpu.is_discrete_desktop ? 1 : 0,
    };
    jintArray out = env->NewIntArray(4);
    if (out) {
        env->SetIntArrayRegion(out, 0, 4, vals);
    }
    return out;
}

extern "C" JNIEXPORT void JNICALL
Java_chimahon_upscaler_NativeUpscaler_nativeDestroy(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle != 0) {
        delete reinterpret_cast<UpscalerContext*>(handle);
    }
}
