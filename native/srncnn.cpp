// ncnn 超分 JNI 桥（仅离线超分工厂 IconScanService 使用，不进 SystemUI）
// 模型: waifu2x upconv_7_anime_style_art_rgb scale2.0x (MIT), Input1 -> Eltwise4 (0-255 straight RGB)
//
// 升级要点：
// 1. 透明边缘多趟 RGB 外扩（Color Bleeding）：消除透明轮廓附近被填黑引发的黑边/锯齿振铃；
// 2. Alpha 通道采用抗振铃边缘感知 2x 上采样（Catmull-Rom + 局部 2x2 min/max 钳位 + 梯度斜向平滑），
//    消除图标外轮廓阶梯锯齿与过冲光晕；
// 3. 16KB 页对齐编译（-Wl,-z,max-page-size=16384），适配 Android 15–18+。

#include <jni.h>
#include <android/asset_manager_jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <cstring>
#include <mutex>
#include <vector>

#include <ncnn/cpu.h>
#include <ncnn/gpu.h>
#include <ncnn/mat.h>
#include <ncnn/net.h>

#define LOG_TAG "NcnnSr"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::mutex g_lock;
ncnn::Net* g_net = nullptr;
bool g_gpu_instance = false;
bool g_vulkan = false;

void releaseLocked() {
    delete g_net;
    g_net = nullptr;
    if (g_gpu_instance) {
        ncnn::destroy_gpu_instance();
        g_gpu_instance = false;
    }
    g_vulkan = false;
}

// 4 趟透明边缘颜色外扩：将不透明邻居的 RGB 平滑扩散到透明像素，防止卷积网络在边缘采样纯黑 (0,0,0)
void bleedTransparentRgb(std::vector<unsigned char>& rgb, std::vector<unsigned char>& validMask, int w, int h) {
    std::vector<unsigned char> nextRgb(rgb);
    std::vector<unsigned char> nextMask(validMask);
    static constexpr int dx[8] = {-1, 0, 1, -1, 1, -1, 0, 1};
    static constexpr int dy[8] = {-1, -1, -1, 0, 0, 1, 1, 1};
    static constexpr int wt[8] = {1, 2, 1, 2, 2, 1, 2, 1};

    for (int pass = 0; pass < 4; ++pass) {
        bool anyFilled = false;
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                const size_t idx = (size_t)y * w + x;
                if (validMask[idx]) continue;
                int sumR = 0, sumG = 0, sumB = 0, sumW = 0;
                for (int k = 0; k < 8; ++k) {
                    const int nx = x + dx[k];
                    const int ny = y + dy[k];
                    if (nx < 0 || nx >= w || ny < 0 || ny >= h) continue;
                    const size_t nidx = (size_t)ny * w + nx;
                    if (!validMask[nidx]) continue;
                    const int wgt = wt[k];
                    sumR += rgb[nidx * 3 + 0] * wgt;
                    sumG += rgb[nidx * 3 + 1] * wgt;
                    sumB += rgb[nidx * 3 + 2] * wgt;
                    sumW += wgt;
                }
                if (sumW > 0) {
                    nextRgb[idx * 3 + 0] = (unsigned char)((sumR + sumW / 2) / sumW);
                    nextRgb[idx * 3 + 1] = (unsigned char)((sumG + sumW / 2) / sumW);
                    nextRgb[idx * 3 + 2] = (unsigned char)((sumB + sumW / 2) / sumW);
                    nextMask[idx] = 1;
                    anyFilled = true;
                }
            }
        }
        rgb.swap(nextRgb);
        validMask.swap(nextMask);
        if (!anyFilled) break;
        if (pass < 3) {
            nextRgb = rgb;
            nextMask = validMask;
        }
    }
}

inline float catmullRom(float x) {
    const float ax = std::fabs(x);
    if (ax < 1.0f) return (1.5f * ax - 2.5f) * ax * ax + 1.0f;
    if (ax < 2.0f) return ((-0.5f * ax + 2.5f) * ax - 4.0f) * ax + 2.0f;
    return 0.0f;
}

inline float sampleAlpha(const std::vector<float>& src, int w, int h, int x, int y) {
    const int cx = std::max(0, std::min(w - 1, x));
    const int cy = std::max(0, std::min(h - 1, y));
    return src[(size_t)cy * w + cx];
}

// 边缘定向 + 抗振铃 2x Alpha 上采样：沿斜边切线插值，并用局部 2x2 极值钳位消除轮廓毛刺与振铃
void upscaleAlphaEdgeAware2x(const std::vector<float>& src, int w, int h, std::vector<unsigned char>& dst) {
    const int w2 = w * 2;
    const int h2 = h * 2;
    dst.resize((size_t)w2 * (size_t)h2);

    for (int y2 = 0; y2 < h2; ++y2) {
        const float sy = (y2 + 0.5f) * 0.5f - 0.5f;
        const int by = (int)std::floor(sy);
        const float fy = sy - by;
        float wy[4];
        for (int j = 0; j < 4; ++j) wy[j] = catmullRom((j - 1) - fy);

        for (int x2 = 0; x2 < w2; ++x2) {
            const float sx = (x2 + 0.5f) * 0.5f - 0.5f;
            const int bx = (int)std::floor(sx);
            const float fx = sx - bx;
            float wx[4];
            for (int i = 0; i < 4; ++i) wx[i] = catmullRom((i - 1) - fx);

            // 4x4 Catmull-Rom + 局部 2x2 防振铃范围
            float bicubic = 0.0f;
            float wsum = 0.0f;
            const float p00 = sampleAlpha(src, w, h, bx, by);
            const float p10 = sampleAlpha(src, w, h, bx + 1, by);
            const float p01 = sampleAlpha(src, w, h, bx, by + 1);
            const float p11 = sampleAlpha(src, w, h, bx + 1, by + 1);
            const float lo = std::min(std::min(p00, p10), std::min(p01, p11));
            const float hi = std::max(std::max(p00, p10), std::max(p01, p11));

            for (int j = 0; j < 4; ++j) {
                for (int i = 0; i < 4; ++i) {
                    const float wt = wx[i] * wy[j];
                    bicubic += sampleAlpha(src, w, h, bx - 1 + i, by - 1 + j) * wt;
                    wsum += wt;
                }
            }
            if (wsum != 0.0f) bicubic /= wsum;
            bicubic = std::max(lo, std::min(hi, bicubic));

            // 对角边缘定向修正（消除 45° 透明轮廓阶梯锯齿）
            const float dMain = std::fabs(p00 - p11);
            const float dAnti = std::fabs(p10 - p01);
            const float diff = std::fabs(dMain - dAnti);
            float outVal = bicubic;
            if (diff > 18.0f) {
                const float diagEst = (dMain < dAnti)
                    ? (p00 * (1.0f - (fx + fy) * 0.5f) + p11 * ((fx + fy) * 0.5f))
                    : (p10 * ((fx + (1.0f - fy)) * 0.5f) + p01 * (((1.0f - fx) + fy) * 0.5f));
                const float blend = std::min(0.65f, (diff - 18.0f) / 140.0f);
                outVal = bicubic * (1.0f - blend) + diagEst * blend;
            }
            const int a = outVal <= 0.0f ? 0 : (outVal >= 255.0f ? 255 : (int)std::lround(outVal));
            dst[(size_t)y2 * w2 + x2] = (unsigned char)a;
        }
    }
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_SplashScreenAdvanced_xposedmodule_utils_sr_NcnnSr_nativeInit(
    JNIEnv* env, jclass, jobject assetManager, jstring paramPath, jstring binPath) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_net) return g_vulkan ? 1 : 2;

    AAssetManager* mgr = AAssetManager_fromJava(env, assetManager);
    if (!mgr) {
        LOGE("AAssetManager_fromJava failed");
        return -1;
    }
    const char* param = env->GetStringUTFChars(paramPath, nullptr);
    const char* bin = env->GetStringUTFChars(binPath, nullptr);
    if (!param || !bin) {
        if (param) env->ReleaseStringUTFChars(paramPath, param);
        if (bin) env->ReleaseStringUTFChars(binPath, bin);
        return -1;
    }

    int ret;
    bool vulkan = false;
    if (ncnn::create_gpu_instance() == 0) {
        g_gpu_instance = true;
        vulkan = ncnn::get_gpu_count() > 0;
    } else {
        LOGE("create_gpu_instance failed, cpu-only");
    }

    ncnn::Net* net = new ncnn::Net();
    net->opt.num_threads = std::max(1, ncnn::get_big_cpu_count());
    if (vulkan) {
        net->opt.use_vulkan_compute = 1;
        net->set_vulkan_device(ncnn::get_default_gpu_index());
    }

    if (net->load_param(mgr, param) != 0 || net->load_model(mgr, bin) != 0) {
        LOGE("model load failed: %s / %s", param, bin);
        delete net;
        releaseLocked();
        ret = -2;
    } else {
        g_net = net;
        g_vulkan = vulkan;
        LOGI("init ok, vulkan=%d", (int)vulkan);
        ret = vulkan ? 1 : 2;
    }

    env->ReleaseStringUTFChars(paramPath, param);
    env->ReleaseStringUTFChars(binPath, bin);
    return ret;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_SplashScreenAdvanced_xposedmodule_utils_sr_NcnnSr_nativeEnhance(
    JNIEnv* env, jclass, jobject srcBmp, jobject dstBmp) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (!g_net) return JNI_FALSE;

    AndroidBitmapInfo si, di;
    if (AndroidBitmap_getInfo(env, srcBmp, &si) != ANDROID_BITMAP_RESULT_SUCCESS ||
        si.format != ANDROID_BITMAP_FORMAT_RGBA_8888)
        return JNI_FALSE;
    if (AndroidBitmap_getInfo(env, dstBmp, &di) != ANDROID_BITMAP_RESULT_SUCCESS ||
        di.format != ANDROID_BITMAP_FORMAT_RGBA_8888)
        return JNI_FALSE;

    const int w = (int)si.width, h = (int)si.height;
    if (w <= 0 || h <= 0 || w > 4096 || h > 4096)
        return JNI_FALSE;
    const int w2 = w * 2, h2 = h * 2;
    if ((int)di.width != w2 || (int)di.height != h2 ||
        si.stride < (uint32_t)w * 4u || di.stride < (uint32_t)w2 * 4u)
        return JNI_FALSE;

    void* srcPixels = nullptr;
    void* dstPixels = nullptr;
    if (AndroidBitmap_lockPixels(env, srcBmp, &srcPixels) != ANDROID_BITMAP_RESULT_SUCCESS)
        return JNI_FALSE;
    if (AndroidBitmap_lockPixels(env, dstBmp, &dstPixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        AndroidBitmap_unlockPixels(env, srcBmp);
        return JNI_FALSE;
    }

    const size_t npix = (size_t)w * (size_t)h;
    std::vector<unsigned char> rgba(npix * 4);
    for (int y = 0; y < h; ++y) {
        std::memcpy(rgba.data() + (size_t)y * w * 4,
                    (const unsigned char*)srcPixels + (size_t)y * si.stride, (size_t)w * 4);
    }

    // 解预乘 → straight RGB + 有效像素掩码 + 浮点 Alpha
    std::vector<unsigned char> rgb(npix * 3, 0);
    std::vector<unsigned char> validMask(npix, 0);
    std::vector<float> alphaSrc(npix, 0.0f);
    for (size_t i = 0; i < npix; ++i) {
        const unsigned char* s = rgba.data() + i * 4;
        unsigned char* d = rgb.data() + i * 3;
        const unsigned int a = s[3];
        alphaSrc[i] = (float)a;
        if (a >= 8) {
            validMask[i] = 1;
            if (a == 255) {
                d[0] = s[0]; d[1] = s[1]; d[2] = s[2];
            } else {
                d[0] = (unsigned char)std::min(255u, (s[0] * 255u + a / 2) / a);
                d[1] = (unsigned char)std::min(255u, (s[1] * 255u + a / 2) / a);
                d[2] = (unsigned char)std::min(255u, (s[2] * 255u + a / 2) / a);
            }
        }
    }
    bleedTransparentRgb(rgb, validMask, w, h);

    ncnn::Mat in = ncnn::Mat::from_pixels(rgb.data(), ncnn::Mat::PIXEL_RGB, w, h);
    ncnn::Mat out;
    bool ok = false;
    {
        ncnn::Extractor ex = g_net->create_extractor();
        if (ex.input("Input1", in) == 0 && ex.extract("Eltwise4", out) == 0)
            ok = true;
    }
    ok = ok && out.c == 3 && out.w == w2 && out.h == h2;

    if (ok) {
        std::vector<unsigned char> alpha2;
        upscaleAlphaEdgeAware2x(alphaSrc, w, h, alpha2);

        const size_t npix2 = (size_t)w2 * (size_t)h2;
        std::vector<unsigned char> outRgba(npix2 * 4);
        out.to_pixels(outRgba.data(), ncnn::Mat::PIXEL_RGB2RGBA);
        for (size_t i = 0; i < npix2; ++i) {
            const int a = alpha2[i];
            unsigned char* px = outRgba.data() + i * 4;
            if (a <= 0) {
                px[0] = px[1] = px[2] = px[3] = 0;
            } else if (a == 255) {
                px[3] = 255;
            } else {
                px[0] = (unsigned char)((px[0] * a + 127) / 255);
                px[1] = (unsigned char)((px[1] * a + 127) / 255);
                px[2] = (unsigned char)((px[2] * a + 127) / 255);
                px[3] = (unsigned char)a;
            }
        }
        for (int y = 0; y < h2; ++y) {
            std::memcpy((unsigned char*)dstPixels + (size_t)y * di.stride,
                        outRgba.data() + (size_t)y * w2 * 4, (size_t)w2 * 4);
        }
    }

    AndroidBitmap_unlockPixels(env, dstBmp);
    AndroidBitmap_unlockPixels(env, srcBmp);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_SplashScreenAdvanced_xposedmodule_utils_sr_NcnnSr_nativeRelease(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_lock);
    releaseLocked();
}
