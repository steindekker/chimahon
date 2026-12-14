#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

#include "gpu.h"
#include "gpu_context.h"
#include "net.h"

#define DET_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "MangaTextDetector", __VA_ARGS__)
#define DET_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "MangaTextDetector", __VA_ARGS__)
#define DET_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MangaTextDetector", __VA_ARGS__)

namespace {

struct DetectorState {
    ncnn::Net net;
    bool loaded = false;
    bool usingVulkan = false;
    std::string paramPath;
    std::string binPath;
};

std::mutex g_det_mutex;
DetectorState g_det;

constexpr float kMeanVals[3] = {0.485f * 255.0f, 0.456f * 255.0f, 0.406f * 255.0f};
constexpr float kNormVals[3] = {
    1.0f / (0.229f * 255.0f),
    1.0f / (0.224f * 255.0f),
    1.0f / (0.225f * 255.0f),
};

struct DetectedBox {
    float left;
    float top;
    float right;
    float bottom;
    float isVertical;
};

std::vector<DetectedBox> postprocessDbMap(
    const float* prob,
    int mapW,
    int mapH,
    float thresh,
    float boxThresh,
    float unclipRatio
) {
    std::vector<DetectedBox> boxes;
    if (!prob || mapW <= 0 || mapH <= 0) return boxes;

    const int total = mapW * mapH;
    std::vector<uint8_t> visited(total, 0);
    std::vector<int> queue;
    queue.reserve(1024);

    const float invW = 1.0f / static_cast<float>(mapW);
    const float invH = 1.0f / static_cast<float>(mapH);

    for (int idx = 0; idx < total; ++idx) {
        if (visited[idx] || prob[idx] < thresh) continue;

        queue.clear();
        queue.push_back(idx);
        visited[idx] = 1;

        int minX = idx % mapW;
        int maxX = minX;
        int minY = idx / mapW;
        int maxY = minY;
        float scoreSum = 0.0f;
        int count = 0;

        for (size_t head = 0; head < queue.size(); ++head) {
            const int cur = queue[head];
            const int cx = cur % mapW;
            const int cy = cur / mapW;
            scoreSum += prob[cur];
            ++count;

            if (cx < minX) minX = cx;
            if (cx > maxX) maxX = cx;
            if (cy < minY) minY = cy;
            if (cy > maxY) maxY = cy;

            if (cx > 0) {
                const int n = cur - 1;
                if (!visited[n] && prob[n] >= thresh) {
                    visited[n] = 1;
                    queue.push_back(n);
                }
            }
            if (cx + 1 < mapW) {
                const int n = cur + 1;
                if (!visited[n] && prob[n] >= thresh) {
                    visited[n] = 1;
                    queue.push_back(n);
                }
            }
            if (cy > 0) {
                const int n = cur - mapW;
                if (!visited[n] && prob[n] >= thresh) {
                    visited[n] = 1;
                    queue.push_back(n);
                }
            }
            if (cy + 1 < mapH) {
                const int n = cur + mapW;
                if (!visited[n] && prob[n] >= thresh) {
                    visited[n] = 1;
                    queue.push_back(n);
                }
            }
        }

        if (count < 8) continue;
        const float meanScore = scoreSum / static_cast<float>(count);
        if (meanScore < boxThresh) continue;

        const float bw = static_cast<float>(maxX - minX + 1);
        const float bh = static_cast<float>(maxY - minY + 1);
        if (bw < 2.0f || bh < 2.0f) continue;

        // DBNet unclip expansion: d = (area * unclipRatio) / perimeter
        const float area = bw * bh;
        const float perimeter = 2.0f * (bw + bh);
        const float expand = (perimeter > 1e-4f) ? (area * unclipRatio / perimeter) : 0.0f;
        // Clamp expansion to a reasonable multiple of the short side so tiny boxes don't explode
        const float shortSide = std::min(bw, bh);
        const float clampedExpand = std::min(expand, shortSide * 0.75f);

        const float left = std::clamp((static_cast<float>(minX) - clampedExpand) * invW, 0.0f, 1.0f);
        const float top = std::clamp((static_cast<float>(minY) - clampedExpand) * invH, 0.0f, 1.0f);
        const float right = std::clamp((static_cast<float>(maxX + 1) + clampedExpand) * invW, 0.0f, 1.0f);
        const float bottom = std::clamp((static_cast<float>(maxY + 1) + clampedExpand) * invH, 0.0f, 1.0f);

        if (right <= left || bottom <= top) continue;

        // Vertical if taller than wide (matching manga text line geometry)
        const float isVert = (bh > bw * 1.15f) ? 1.0f : 0.0f;
        boxes.push_back({left, top, right, bottom, isVert});
    }

    return boxes;
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_chimahon_upscaler_MangaTextDetector_nativeInit(
    JNIEnv* env,
    jobject /* thiz */,
    jstring jParamPath,
    jstring jBinPath,
    jint numThreads
) {
    const char* pChars = env->GetStringUTFChars(jParamPath, nullptr);
    const char* bChars = env->GetStringUTFChars(jBinPath, nullptr);
    std::string paramPath(pChars ? pChars : "");
    std::string binPath(bChars ? bChars : "");
    if (pChars) env->ReleaseStringUTFChars(jParamPath, pChars);
    if (bChars) env->ReleaseStringUTFChars(jBinPath, bChars);

    std::lock_guard<std::mutex> lock(g_det_mutex);
    if (g_det.loaded && g_det.paramPath == paramPath && g_det.binPath == binPath) {
        return JNI_TRUE;
    }

    g_det.net.clear();
    g_det.loaded = false;
    g_det.usingVulkan = false;

    const auto t0 = std::chrono::steady_clock::now();
    const auto& gpu = chimahon_gpu::ensure_gpu_initialized();
    const bool hasGpu = gpu.vulkan_available;

    g_det.net.opt.use_vulkan_compute = hasGpu;
    g_det.net.opt.use_fp16_packed = true;
    g_det.net.opt.use_fp16_storage = true;
    g_det.net.opt.use_fp16_arithmetic = true;
    g_det.net.opt.use_packing_layout = true;
    if (gpu.is_discrete_desktop) {
        g_det.net.opt.use_shader_local_memory = true;
        g_det.net.opt.use_cooperative_matrix = gpu.support_cooperative_matrix;
    } else {
        g_det.net.opt.use_shader_local_memory = false;
        g_det.net.opt.use_cooperative_matrix = false;
    }
    g_det.net.opt.num_threads = std::max(1, static_cast<int>(numThreads));
    if (hasGpu) {
        g_det.net.set_vulkan_device(gpu.device_index);
        if (auto* cache = chimahon_gpu::get_pipeline_cache()) {
            g_det.net.opt.pipeline_cache = cache;
        }
    }

    if (g_det.net.load_param(paramPath.c_str()) != 0 || g_det.net.load_model(binPath.c_str()) != 0) {
        DET_LOGE("Failed to load manga_det model from %s", paramPath.c_str());
        g_det.net.clear();
        return JNI_FALSE;
    }

    g_det.loaded = true;
    g_det.usingVulkan = hasGpu;
    g_det.paramPath = paramPath;
    g_det.binPath = binPath;

    const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - t0
    ).count();
    DET_LOGI("Loaded manga_det_fp16 in %lldms (vulkan=%d, threads=%d)",
             static_cast<long long>(ms), hasGpu ? 1 : 0, g_det.net.opt.num_threads);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_chimahon_upscaler_MangaTextDetector_nativeDetect(
    JNIEnv* env,
    jobject /* thiz */,
    jobject bitmap,
    jint maxSideLen,
    jfloat thresh,
    jfloat boxThresh,
    jfloat unclipRatio
) {
    std::lock_guard<std::mutex> lock(g_det_mutex);
    if (!g_det.loaded || !bitmap) return nullptr;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return nullptr;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || info.width == 0 || info.height == 0) {
        return nullptr;
    }

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return nullptr;
    }

    const auto t0 = std::chrono::steady_clock::now();

    const int srcW = static_cast<int>(info.width);
    const int srcH = static_cast<int>(info.height);
    const int maxDim = std::max(srcW, srcH);
    const float ratio = (maxDim > maxSideLen) ? (static_cast<float>(maxSideLen) / static_cast<float>(maxDim)) : 1.0f;

    int dstW = std::max(32, static_cast<int>(std::round(srcW * ratio / 32.0f)) * 32);
    int dstH = std::max(32, static_cast<int>(std::round(srcH * ratio / 32.0f)) * 32);

    ncnn::Mat in = ncnn::Mat::from_pixels_resize(
        static_cast<const unsigned char*>(pixels),
        ncnn::Mat::PIXEL_RGBA2RGB,
        srcW,
        srcH,
        static_cast<int>(info.stride),
        dstW,
        dstH
    );
    AndroidBitmap_unlockPixels(env, bitmap);

    in.substract_mean_normalize(kMeanVals, kNormVals);

    const auto tPrep = std::chrono::steady_clock::now();

    ncnn::Mat out;
    {
        ncnn::Extractor ex = g_det.net.create_extractor();
        ex.input("input", in);
        if (ex.extract("output", out) != 0) {
            DET_LOGE("manga_det extract failed");
            return nullptr;
        }
    }

    const auto tDet = std::chrono::steady_clock::now();

    const float* probPtr = out.channel(0);
    auto boxes = postprocessDbMap(probPtr, out.w, out.h, thresh, boxThresh, unclipRatio);

    const auto tPost = std::chrono::steady_clock::now();

    const auto prepMs = std::chrono::duration_cast<std::chrono::milliseconds>(tPrep - t0).count();
    const auto detMs = std::chrono::duration_cast<std::chrono::milliseconds>(tDet - tPrep).count();
    const auto postMs = std::chrono::duration_cast<std::chrono::milliseconds>(tPost - tDet).count();
    DET_LOGI("detect-only (%dx%d -> %dx%d): total=%lldms (prep=%lldms, det=%lldms, post=%lldms) | boxes=%zu (vulkan=%d)",
             srcW, srcH, dstW, dstH,
             static_cast<long long>(prepMs + detMs + postMs),
             static_cast<long long>(prepMs),
             static_cast<long long>(detMs),
             static_cast<long long>(postMs),
             boxes.size(),
             g_det.usingVulkan ? 1 : 0);

    const jsize outLen = static_cast<jsize>(boxes.size() * 5);
    jfloatArray result = env->NewFloatArray(outLen);
    if (!result) return nullptr;
    if (!boxes.empty()) {
        std::vector<jfloat> flat;
        flat.reserve(outLen);
        for (const auto& b : boxes) {
            flat.push_back(b.left);
            flat.push_back(b.top);
            flat.push_back(b.right);
            flat.push_back(b.bottom);
            flat.push_back(b.isVertical);
        }
        env->SetFloatArrayRegion(result, 0, outLen, flat.data());
    }
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_chimahon_upscaler_MangaTextDetector_nativeRelease(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    std::lock_guard<std::mutex> lock(g_det_mutex);
    g_det.net.clear();
    g_det.loaded = false;
    g_det.usingVulkan = false;
}
