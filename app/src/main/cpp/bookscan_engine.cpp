#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <cmath>
#include <cstdint>
#include <vector>
#include <algorithm>

#define LOG_TAG "BookScanNDK"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static constexpr int MESH_N = 64;
static constexpr int MESH_LEN = 2 + MESH_N * 2 + 2; // [leftX, rightX, topY[64], botY[64], spineX, conf]

static inline uint8_t clampU8(float v) {
    if (v <= 0.0f) return 0;
    if (v >= 255.0f) return 255;
    return static_cast<uint8_t>(v + 0.5f);
}

static inline bool isSkinPixel(int r, int g, int b) {
    float cb = 128.0f - 0.168736f * r - 0.331264f * g + 0.5f * b;
    float cr = 128.0f + 0.5f * r - 0.418688f * g - 0.081312f * b;
    return (cb >= 77.0f && cb <= 128.0f && cr >= 133.0f && cr <= 176.0f && r > 85 && r > g && r > b);
}

static void buildIntegral(const std::vector<uint8_t>& lum, int w, int h, std::vector<int64_t>& sat) {
    int stride = w + 1;
    sat.assign(static_cast<size_t>(stride) * (h + 1), 0);
    for (int y = 1; y <= h; ++y) {
        int64_t rowSum = 0;
        const uint8_t* lRow = &lum[(y - 1) * w];
        int64_t* sRow = &sat[y * stride];
        const int64_t* sPrev = &sat[(y - 1) * stride];
        for (int x = 1; x <= w; ++x) {
            rowSum += lRow[x - 1];
            sRow[x] = sPrev[x] + rowSum;
        }
    }
}

static inline float boxMean(const std::vector<int64_t>& sat, int w, int h, int x, int y, int r) {
    int x1 = std::max(0, x - r);
    int y1 = std::max(0, y - r);
    int x2 = std::min(w, x + r + 1);
    int y2 = std::min(h, y + r + 1);
    int stride = w + 1;
    int64_t sum = sat[y2 * stride + x2] - sat[y1 * stride + x2]
                - sat[y2 * stride + x1] + sat[y1 * stride + x1];
    return static_cast<float>(sum) / static_cast<float>((x2 - x1) * (y2 - y1));
}

static void removeEdgeFingers(uint32_t* pixels, int w, int h) {
    int marginX = std::max(16, static_cast<int>(w * 0.11f));
    int marginY = std::max(16, static_cast<int>(h * 0.09f));
    std::vector<uint8_t> mask(static_cast<size_t>(w) * h, 0);

    for (int y = 0; y < h; ++y) {
        bool inY = (y < marginY || y >= h - marginY);
        uint32_t* row = pixels + y * w;
        for (int x = 0; x < w; ++x) {
            if (!inY && x >= marginX && x < w - marginX) continue;
            uint32_t px = row[x];
            if (isSkinPixel(px & 0xFF, (px >> 8) & 0xFF, (px >> 16) & 0xFF)) {
                mask[y * w + x] = 1;
            }
        }
    }

    std::vector<uint8_t> dilated(static_cast<size_t>(w) * h, 0);
    const int rad = 5;
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            if (!mask[y * w + x]) continue;
            int y0 = std::max(0, y - rad), y1 = std::min(h - 1, y + rad);
            int x0 = std::max(0, x - rad), x1 = std::min(w - 1, x + rad);
            for (int yy = y0; yy <= y1; ++yy) {
                uint8_t* dRow = &dilated[yy * w];
                for (int xx = x0; xx <= x1; ++xx) dRow[xx] = 1;
            }
        }
    }

    for (int y = 0; y < h; ++y) {
        uint32_t* row = pixels + y * w;
        for (int x = 0; x < w; ++x) {
            if (!dilated[y * w + x]) continue;
            int refX = (x < w / 2) ? std::min(w - 1, marginX + 14) : std::max(0, w - marginX - 14);
            uint32_t refPx = row[refX];
            uint8_t nr = clampU8((refPx & 0xFF) * 0.85f + 255.0f * 0.15f);
            uint8_t ng = clampU8(((refPx >> 8) & 0xFF) * 0.85f + 255.0f * 0.15f);
            uint8_t nb = clampU8(((refPx >> 16) & 0xFF) * 0.85f + 255.0f * 0.15f);
            row[x] = 0xFF000000u | (static_cast<uint32_t>(nb) << 16) | (static_cast<uint32_t>(ng) << 8) | nr;
        }
    }
}

static void smoothCurve(std::vector<float>& arr) {
    const int n = static_cast<int>(arr.size());
    std::vector<float> med(n);
    for (int i = 0; i < n; ++i) {
        float win[7];
        int cnt = 0;
        for (int k = -3; k <= 3; ++k) {
            int j = std::clamp(i + k, 0, n - 1);
            win[cnt++] = arr[j];
        }
        std::sort(win, win + cnt);
        med[i] = win[cnt / 2];
    }
    std::vector<float> tmp(n);
    for (int pass = 0; pass < 2; ++pass) {
        for (int i = 0; i < n; ++i) {
            float v = med[std::max(0, i - 2)] * 1.0f
                    + med[std::max(0, i - 1)] * 2.0f
                    + med[i] * 4.0f
                    + med[std::min(n - 1, i + 1)] * 2.0f
                    + med[std::min(n - 1, i + 2)] * 1.0f;
            tmp[i] = v * 0.1f;
        }
        med.swap(tmp);
    }
    arr.swap(med);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_bookscan_local_nativeengine_NativeScanner_detectCurvedMeshNative(
        JNIEnv* env,
        jobject /* thiz */,
        jobject srcBitmap
) {
    jfloatArray outArr = env->NewFloatArray(MESH_LEN);
    if (!outArr) return nullptr;

    std::vector<float> mesh(MESH_LEN, 0.0f);
    auto fillFallback = [&]() {
        mesh[0] = 0.03f;
        mesh[1] = 0.97f;
        for (int i = 0; i < MESH_N; ++i) {
            mesh[2 + i] = 0.04f;
            mesh[2 + MESH_N + i] = 0.96f;
        }
        mesh[2 + MESH_N * 2] = 0.50f;
        mesh[2 + MESH_N * 2 + 1] = 0.0f;
    };
    fillFallback();

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, srcBitmap, &info) < 0 ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        env->SetFloatArrayRegion(outArr, 0, MESH_LEN, mesh.data());
        return outArr;
    }

    void* ptr = nullptr;
    if (AndroidBitmap_lockPixels(env, srcBitmap, &ptr) < 0) {
        env->SetFloatArrayRegion(outArr, 0, MESH_LEN, mesh.data());
        return outArr;
    }

    const int sw = static_cast<int>(info.width);
    const int sh = static_cast<int>(info.height);
    const auto* sPx = static_cast<const uint32_t*>(ptr);

    const int gw = 240;
    const int gh = std::max(80, static_cast<int>(240.0f * sh / std::max(1, sw)));
    std::vector<uint8_t> gray(static_cast<size_t>(gw) * gh);
    std::vector<uint8_t> skin(static_cast<size_t>(gw) * gh, 0);
    int hist[256] = {0};

    for (int y = 0; y < gh; ++y) {
        int sy = std::min(sh - 1, (y * sh) / gh);
        const uint32_t* row = sPx + sy * sw;
        for (int x = 0; x < gw; ++x) {
            int sx = std::min(sw - 1, (x * sw) / gw);
            uint32_t px = row[sx];
            int r = px & 0xFF;
            int g = (px >> 8) & 0xFF;
            int b = (px >> 16) & 0xFF;
            uint8_t l = static_cast<uint8_t>((r * 77 + g * 150 + b * 29) >> 8);
            gray[y * gw + x] = l;
            if (isSkinPixel(r, g, b)) skin[y * gw + x] = 1;
            hist[l]++;
        }
    }
    AndroidBitmap_unlockPixels(env, srcBitmap);

    const float total = static_cast<float>(gw * gh);
    float sumAll = 0.0f;
    for (int i = 0; i < 256; ++i) sumAll += i * hist[i];
    float sumB = 0.0f, wB = 0.0f, maxVar = -1.0f;
    int otsuT = 120;
    for (int t = 0; t < 256; ++t) {
        wB += hist[t];
        if (wB <= 0.0f) continue;
        float wF = total - wB;
        if (wF <= 0.0f) break;
        sumB += t * hist[t];
        float mB = sumB / wB;
        float mF = (sumAll - sumB) / wF;
        float diff = mB - mF;
        float varBetween = wB * wF * diff * diff;
        if (varBetween > maxVar) { maxVar = varBetween; otsuT = t; }
    }
    int paperThresh = std::max(55, otsuT - 14);

    std::vector<uint8_t> mask(static_cast<size_t>(gw) * gh, 0);
    int paperCount = 0;
    for (int y = 1; y < gh - 1; ++y) {
        for (int x = 1; x < gw - 1; ++x) {
            int idx = y * gw + x;
            if (skin[idx]) continue;
            if (gray[idx] >= paperThresh) {
                mask[idx] = 1;
                paperCount++;
            }
        }
    }

    float coverage = static_cast<float>(paperCount) / total;
    if (coverage < 0.14f || coverage > 0.97f) {
        env->SetFloatArrayRegion(outArr, 0, MESH_LEN, mesh.data());
        return outArr;
    }

    std::vector<int> rowLefts, rowRights;
    for (int y = gh / 5; y < (gh * 4) / 5; ++y) {
        int lx = -1, rx = -1;
        for (int x = 2; x < gw - 2; ++x) {
            if (mask[y * gw + x] && mask[y * gw + x + 1] && mask[y * gw + x + 2]) { lx = x; break; }
        }
        for (int x = gw - 3; x >= 2; --x) {
            if (mask[y * gw + x] && mask[y * gw + x - 1] && mask[y * gw + x - 2]) { rx = x; break; }
        }
        if (lx >= 0 && rx > lx + gw / 4) {
            rowLefts.push_back(lx);
            rowRights.push_back(rx);
        }
    }
    if (rowLefts.size() < 10) {
        env->SetFloatArrayRegion(outArr, 0, MESH_LEN, mesh.data());
        return outArr;
    }
    std::sort(rowLefts.begin(), rowLefts.end());
    std::sort(rowRights.begin(), rowRights.end());
    int leftPx = rowLefts[rowLefts.size() / 8];
    int rightPx = rowRights[(rowRights.size() * 7) / 8];
    if (rightPx - leftPx < gw / 4) {
        env->SetFloatArrayRegion(outArr, 0, MESH_LEN, mesh.data());
        return outArr;
    }

    std::vector<float> topCurve(MESH_N, -1.0f);
    std::vector<float> botCurve(MESH_N, -1.0f);
    std::vector<float> colLum(MESH_N, 255.0f);

    for (int i = 0; i < MESH_N; ++i) {
        float t = static_cast<float>(i) / static_cast<float>(MESH_N - 1);
        int x = std::clamp(static_cast<int>(leftPx + t * (rightPx - leftPx)), 1, gw - 2);

        int topFound = -1;
        for (int y = 1; y < gh - 4; ++y) {
            if (mask[y * gw + x] && mask[(y + 1) * gw + x] && mask[(y + 2) * gw + x] && mask[(y + 3) * gw + x]) {
                topFound = y;
                break;
            }
        }
        int botFound = -1;
        for (int y = gh - 2; y >= 4; --y) {
            if (mask[y * gw + x] && mask[(y - 1) * gw + x] && mask[(y - 2) * gw + x] && mask[(y - 3) * gw + x]) {
                botFound = y;
                break;
            }
        }

        if (topFound >= 0 && botFound > topFound + gh / 4) {
            topCurve[i] = static_cast<float>(topFound) / static_cast<float>(gh);
            botCurve[i] = static_cast<float>(botFound) / static_cast<float>(gh);
            long sumL = 0;
            for (int y = topFound; y <= botFound; ++y) sumL += gray[y * gw + x];
            colLum[i] = static_cast<float>(sumL) / static_cast<float>(botFound - topFound + 1);
        }
    }

    int firstValid = -1;
    for (int i = 0; i < MESH_N; ++i) if (topCurve[i] >= 0.0f) { firstValid = i; break; }
    if (firstValid < 0) {
        env->SetFloatArrayRegion(outArr, 0, MESH_LEN, mesh.data());
        return outArr;
    }
    for (int i = 0; i < firstValid; ++i) {
        topCurve[i] = topCurve[firstValid];
        botCurve[i] = botCurve[firstValid];
    }
    for (int i = firstValid + 1; i < MESH_N; ++i) {
        if (topCurve[i] < 0.0f) {
            topCurve[i] = topCurve[i - 1];
            botCurve[i] = botCurve[i - 1];
        }
    }

    smoothCurve(topCurve);
    smoothCurve(botCurve);

    int bestSpineIdx = MESH_N / 2;
    float bestSpineScore = 1e9f;
    for (int i = (MESH_N * 38) / 100; i <= (MESH_N * 62) / 100; ++i) {
        float heightNorm = botCurve[i] - topCurve[i];
        float score = colLum[i] * 0.7f + heightNorm * 120.0f;
        if (score < bestSpineScore) {
            bestSpineScore = score;
            bestSpineIdx = i;
        }
    }

    mesh[0] = static_cast<float>(leftPx) / static_cast<float>(gw);
    mesh[1] = static_cast<float>(rightPx) / static_cast<float>(gw);
    for (int i = 0; i < MESH_N; ++i) {
        mesh[2 + i] = topCurve[i];
        mesh[2 + MESH_N + i] = botCurve[i];
    }
    mesh[2 + MESH_N * 2] = static_cast<float>(bestSpineIdx) / static_cast<float>(MESH_N - 1);
    mesh[2 + MESH_N * 2 + 1] = 1.0f;

    env->SetFloatArrayRegion(outArr, 0, MESH_LEN, mesh.data());
    return outArr;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_bookscan_local_nativeengine_NativeScanner_processPageNative(
        JNIEnv* env,
        jobject /* thiz */,
        jobject srcBitmap,
        jobject dstBitmap,
        jfloatArray curvedMeshArr,
        jfloat spineX,
        jboolean isBookMode,
        jfloat extraCurveArch,
        jfloat deskewDeg,
        jint filterMode,
        jboolean shadowRemove,
        jfloat shadowStrength,
        jfloat contrast,
        jboolean fingerRemove
) {
    AndroidBitmapInfo srcInfo, dstInfo;
    if (AndroidBitmap_getInfo(env, srcBitmap, &srcInfo) < 0 ||
        AndroidBitmap_getInfo(env, dstBitmap, &dstInfo) < 0) {
        LOGE("Failed to get bitmap info");
        return JNI_FALSE;
    }
    if (srcInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        dstInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return JNI_FALSE;
    }

    void* srcPtr = nullptr;
    void* dstPtr = nullptr;
    if (AndroidBitmap_lockPixels(env, srcBitmap, &srcPtr) < 0) return JNI_FALSE;
    if (AndroidBitmap_lockPixels(env, dstBitmap, &dstPtr) < 0) {
        AndroidBitmap_unlockPixels(env, srcBitmap);
        return JNI_FALSE;
    }

    std::vector<float> mesh(MESH_LEN);
    env->GetFloatArrayRegion(curvedMeshArr, 0, MESH_LEN, mesh.data());
    const float leftX = mesh[0];
    const float rightX = mesh[1];
    const float* topCurve = &mesh[2];
    const float* botCurve = &mesh[2 + MESH_N];

    const int sw = static_cast<int>(srcInfo.width);
    const int sh = static_cast<int>(srcInfo.height);
    const int dw = static_cast<int>(dstInfo.width);
    const int dh = static_cast<int>(dstInfo.height);
    const auto* sPx = static_cast<const uint32_t*>(srcPtr);
    auto* dPx = static_cast<uint32_t*>(dstPtr);

    std::vector<float> arcCum(MESH_N, 0.0f);
    for (int i = 1; i < MESH_N; ++i) {
        float dx = (rightX - leftX) / static_cast<float>(MESH_N - 1);
        float dyTop = topCurve[i] - topCurve[i - 1];
        float dyBot = botCurve[i] - botCurve[i - 1];
        float dy = (std::fabs(dyTop) + std::fabs(dyBot)) * 0.5f;
        arcCum[i] = arcCum[i - 1] + std::sqrt(dx * dx + dy * dy * 1.4f);
    }
    float totalArc = std::max(1e-5f, arcCum[MESH_N - 1]);

    std::vector<float> colUSrc(dw);
    std::vector<float> colTopY(dw);
    std::vector<float> colBotY(dw);
    const float archFactor = (extraCurveArch / 100.0f) * 0.16f;
    const float PI = 3.14159265f;

    for (int x = 0; x < dw; ++x) {
        float uOut = static_cast<float>(x) / static_cast<float>(std::max(1, dw - 1));
        float targetArc = uOut * totalArc;
        auto it = std::lower_bound(arcCum.begin(), arcCum.end(), targetArc);
        int idx = static_cast<int>(it - arcCum.begin());
        float uSrc;
        if (idx <= 0) uSrc = 0.0f;
        else if (idx >= MESH_N) uSrc = 1.0f;
        else {
            float seg = std::max(1e-6f, arcCum[idx] - arcCum[idx - 1]);
            float frac = (targetArc - arcCum[idx - 1]) / seg;
            uSrc = (static_cast<float>(idx - 1) + frac) / static_cast<float>(MESH_N - 1);
        }
        colUSrc[x] = uSrc;

        float fIdx = uSrc * static_cast<float>(MESH_N - 1);
        int i0 = std::clamp(static_cast<int>(fIdx), 0, MESH_N - 2);
        float f = fIdx - i0;
        float tY = topCurve[i0] * (1.0f - f) + topCurve[i0 + 1] * f;
        float bY = botCurve[i0] * (1.0f - f) + botCurve[i0 + 1] * f;

        if (std::fabs(archFactor) > 0.0005f) {
            float curveOffset;
            if (isBookMode) {
                float localU = (uSrc < spineX)
                    ? (uSrc / std::max(0.05f, spineX))
                    : ((uSrc - spineX) / std::max(0.05f, 1.0f - spineX));
                curveOffset = -std::sin(localU * PI) * archFactor;
            } else {
                curveOffset = -std::sin(uSrc * PI) * archFactor;
            }
            tY += curveOffset;
            bY += curveOffset;
        }
        colTopY[x] = tY;
        colBotY[x] = bY;
    }

    const float deskewRad = deskewDeg * 0.0174532925f;
    const float cosD = std::cos(deskewRad);
    const float sinD = std::sin(deskewRad);

    for (int y = 0; y < dh; ++y) {
        float v0 = static_cast<float>(y) / static_cast<float>(std::max(1, dh - 1));
        uint32_t* dRow = dPx + y * dw;
        for (int x = 0; x < dw; ++x) {
            float u0 = static_cast<float>(x) / static_cast<float>(std::max(1, dw - 1));

            int sxCol = x;
            float v = v0;
            if (std::fabs(deskewDeg) > 0.05f) {
                float du = u0 - 0.5f, dv = v0 - 0.5f;
                float uRot = std::clamp(0.5f + du * cosD - dv * sinD, 0.0f, 1.0f);
                v = std::clamp(0.5f + du * sinD + dv * cosD, 0.0f, 1.0f);
                sxCol = std::clamp(static_cast<int>(uRot * (dw - 1)), 0, dw - 1);
            }

            float sx = (leftX + (rightX - leftX) * colUSrc[sxCol]) * static_cast<float>(sw - 1);
            float sy = (colTopY[sxCol] + (colBotY[sxCol] - colTopY[sxCol]) * v) * static_cast<float>(sh - 1);

            int ix = static_cast<int>(sx);
            int iy = static_cast<int>(sy);
            if (ix >= 0 && ix < sw - 1 && iy >= 0 && iy < sh - 1) {
                float fx = sx - ix, fy = sy - iy;
                float fx1 = 1.0f - fx, fy1 = 1.0f - fy;
                float w00 = fx1 * fy1, w10 = fx * fy1, w01 = fx1 * fy, w11 = fx * fy;

                uint32_t p00 = sPx[iy * sw + ix];
                uint32_t p10 = sPx[iy * sw + ix + 1];
                uint32_t p01 = sPx[(iy + 1) * sw + ix];
                uint32_t p11 = sPx[(iy + 1) * sw + ix + 1];

                uint8_t r = clampU8((p00 & 0xFF) * w00 + (p10 & 0xFF) * w10 + (p01 & 0xFF) * w01 + (p11 & 0xFF) * w11);
                uint8_t g = clampU8(((p00 >> 8) & 0xFF) * w00 + ((p10 >> 8) & 0xFF) * w10 + ((p01 >> 8) & 0xFF) * w01 + ((p11 >> 8) & 0xFF) * w11);
                uint8_t b = clampU8(((p00 >> 16) & 0xFF) * w00 + ((p10 >> 16) & 0xFF) * w10 + ((p01 >> 16) & 0xFF) * w01 + ((p11 >> 16) & 0xFF) * w11);
                dRow[x] = 0xFF000000u | (static_cast<uint32_t>(b) << 16) | (static_cast<uint32_t>(g) << 8) | r;
            } else {
                dRow[x] = 0xFFFFFFFFu;
            }
        }
    }

    if (fingerRemove) {
        removeEdgeFingers(dPx, dw, dh);
    }

    if (filterMode != 0 || shadowRemove) {
        const size_t total = static_cast<size_t>(dw) * dh;
        std::vector<uint8_t> lum(total);
        for (size_t i = 0; i < total; ++i) {
            uint32_t px = dPx[i];
            int r = px & 0xFF;
            int g = (px >> 8) & 0xFF;
            int b = (px >> 16) & 0xFF;
            lum[i] = static_cast<uint8_t>((r * 77 + g * 150 + b * 29) >> 8);
        }

        std::vector<int64_t> sat;
        buildIntegral(lum, dw, dh, sat);
        int bgRadius = std::max(18, static_cast<int>(dw * 0.036f));
        float shMix = shadowRemove ? std::clamp(shadowStrength, 0.0f, 1.0f) : 0.0f;
        float crisp = std::clamp(contrast, 0.1f, 1.0f);

        for (int y = 0; y < dh; ++y) {
            uint32_t* row = dPx + y * dw;
            for (int x = 0; x < dw; ++x) {
                size_t idx = static_cast<size_t>(y) * dw + x;
                uint32_t px = row[x];
                float r = static_cast<float>(px & 0xFF);
                float g = static_cast<float>((px >> 8) & 0xFF);
                float b = static_cast<float>((px >> 16) & 0xFF);
                float l = static_cast<float>(lum[idx]);

                float localMean = boxMean(sat, dw, dh, x, y, bgRadius);
                float bg = std::clamp(localMean * 1.06f, 35.0f, 255.0f);
                float ratio = std::min(1.18f, (l + 1.0f) / bg);
                float normL = std::min(255.0f, ratio * 255.0f);
                float flatL = l * (1.0f - shMix) + normL * shMix;

                uint8_t outR, outG, outB;
                if (filterMode == 2) {
                    float thresh = 212.0f - crisp * 48.0f;
                    float v;
                    if (flatL >= thresh) v = 255.0f;
                    else if (flatL <= thresh - 45.0f) v = 12.0f;
                    else {
                        float t = (flatL - (thresh - 45.0f)) / 45.0f;
                        v = 12.0f + t * t * (255.0f - 12.0f);
                    }
                    outR = outG = outB = clampU8(v);
                } else if (filterMode == 1) {
                    float scale = (flatL + 1.0f) / (l + 1.0f);
                    float nr = std::min(255.0f, r * scale);
                    float ng = std::min(255.0f, g * scale);
                    float nb = std::min(255.0f, b * scale);

                    float maxC = std::max({nr, ng, nb});
                    float minC = std::min({nr, ng, nb});
                    float satVal = (maxC > 0.0f) ? (maxC - minC) / maxC : 0.0f;

                    if (satVal < 0.14f && flatL > (232.0f - crisp * 36.0f)) {
                        nr = ng = nb = 255.0f;
                    } else if (satVal < 0.16f && flatL < 165.0f) {
                        float boost = 1.0f - crisp * 0.42f;
                        nr *= boost; ng *= boost; nb *= boost;
                    } else if (satVal >= 0.14f) {
                        float avg = (nr + ng + nb) / 3.0f;
                        nr = std::clamp(avg + (nr - avg) * 1.25f, 0.0f, 255.0f);
                        ng = std::clamp(avg + (ng - avg) * 1.25f, 0.0f, 255.0f);
                        nb = std::clamp(avg + (nb - avg) * 1.25f, 0.0f, 255.0f);
                    }
                    outR = clampU8(nr); outG = clampU8(ng); outB = clampU8(nb);
                } else if (filterMode == 3) {
                    float whiteCut = 236.0f - crisp * 32.0f;
                    float blackCut = crisp * 55.0f;
                    float v = ((flatL - blackCut) / std::max(1.0f, whiteCut - blackCut)) * 255.0f;
                    outR = outG = outB = clampU8(v);
                } else {
                    float scale = (flatL + 1.0f) / (l + 1.0f);
                    outR = clampU8(r * scale);
                    outG = clampU8(g * scale);
                    outB = clampU8(b * scale);
                }
                row[x] = 0xFF000000u | (static_cast<uint32_t>(outB) << 16)
                       | (static_cast<uint32_t>(outG) << 8) | outR;
            }
        }
    }

    AndroidBitmap_unlockPixels(env, dstBitmap);
    AndroidBitmap_unlockPixels(env, srcBitmap);
    return JNI_TRUE;
}
