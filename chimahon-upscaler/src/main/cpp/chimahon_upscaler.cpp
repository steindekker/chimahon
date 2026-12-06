#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <mutex>
#include <thread>

#include "gpu.h"
#include "net.h"
#include "pipelinecache.h"

#define LOG_TAG "ChimahonUpscaler"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::once_flag g_gpu_init_flag;
bool g_vulkan_available = false;
ncnn::PipelineCache* g_pipeline_cache = nullptr;
std::atomic<bool> g_ui_busy{false};

void ensure_gpu_initialized() {
    std::call_once(g_gpu_init_flag, []() {
        int rc = ncnn::create_gpu_instance();
        if (rc == 0 && ncnn::get_gpu_count() > 0) {
            g_vulkan_available = true;
            g_pipeline_cache = new ncnn::PipelineCache(ncnn::get_gpu_device(0));
            LOGI("Vulkan GPU initialized (count=%d)", ncnn::get_gpu_count());
        } else {
            g_vulkan_available = false;
            LOGI("Vulkan GPU unavailable (rc=%d, count=%d); using CPU fallback", rc, ncnn::get_gpu_count());
        }
    });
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

    ensure_gpu_initialized();

    auto* ctx = new UpscalerContext();
    ctx->scale = scale;
    ctx->prepadding = prepadding;
    ctx->shrink_pad = (shrinkPad == JNI_TRUE);
    ctx->align_multiple = std::max(1, static_cast<int>(alignMultiple));
    std::snprintf(ctx->input_blob, sizeof(ctx->input_blob), "%s", in_blob);
    std::snprintf(ctx->output_blob, sizeof(ctx->output_blob), "%s", out_blob);

    ctx->use_vulkan = g_vulkan_available;
    ctx->net.opt.use_vulkan_compute = ctx->use_vulkan;
    ctx->net.opt.use_fp16_packed = true;
    ctx->net.opt.use_fp16_storage = true;
    ctx->net.opt.use_fp16_arithmetic = ctx->use_vulkan;
    ctx->net.opt.use_int8_storage = false;
    // Disable cooperative matrix & shader local memory to avoid 60s+ SPIR-V shader
    // compilation stalls on Adreno 8xx Vulkan drivers.
    ctx->net.opt.use_cooperative_matrix = false;
    ctx->net.opt.use_shader_local_memory = false;
    ctx->net.opt.num_threads = 4;
    if (ctx->use_vulkan) {
        ctx->net.set_vulkan_device(0);
        if (g_pipeline_cache != nullptr) {
            ctx->net.opt.pipeline_cache = g_pipeline_cache;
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
    jint tileSize
) {
    if (handle == 0 || !srcBitmap || !dstBitmap) {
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
            // Yield GPU to SurfaceFlinger while the user is actively swiping/flinging pages
            int waited = 0;
            while (g_ui_busy.load(std::memory_order_relaxed) && waited < 600) {
                std::this_thread::sleep_for(std::chrono::milliseconds(16));
                ++waited;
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

extern "C" JNIEXPORT void JNICALL
Java_chimahon_upscaler_NativeUpscaler_nativeSetUiBusy(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jboolean busy
) {
    g_ui_busy.store(busy == JNI_TRUE, std::memory_order_relaxed);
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
