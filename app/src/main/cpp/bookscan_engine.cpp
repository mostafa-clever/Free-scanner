#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <cmath>
#include <cstdint>
#include <vector>
#include <algorithm>

#define LOG_TAG "BookScanNDK"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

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

static void detectQuadFromGray(const uint8_t* gray, int w, int h, float out10[10]) {
    out10[0] = 0.06f; out10[1] = 0.06f;
    out10[2] = 0.94f; out10[3] = 0.06f;
    out10[4] = 0.94f; out10[5] = 0.94f;
    out10[6] = 0.06f; out10[7] = 0.94f;
    out10[8] = 0.0f;  out10[9] = 0.0f;
    if (w < 24 || h < 24) return;

    std::vector<uint8_t> blur(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            int sum = 0, cnt = 0;
            for (int dy = -1; dy <= 1; ++dy) {
                int yy = std::clamp(y + dy, 0, h - 1);
                for (int dx = -1; dx <= 1; ++dx) {
                    int xx = std::clamp(x + dx, 0, w - 1);
                    sum += gray[yy * w + xx];
                    cnt++;
                }
            }
            blur[y * w + x] = static_cast<uint8_t>(sum / cnt);
        }
    }

    std::vector<float> gradX(static_cast<size_t>(w) * h, 0.0f);
    std::vector<float> gradY(static_cast<size_t>(w) * h, 0.0f);
    for (int y = 1; y < h - 1; ++y) {
        for (int x = 1; x < w - 1; ++x) {
            int gx = -blur[(y - 1) * w + (x - 1)] + blur[(y - 1) * w + (x + 1)]
                     - 2 * blur[y * w + (x - 1)]   + 2 * blur[y * w + (x + 1)]
                     - blur[(y + 1) * w + (x - 1)] + blur[(y + 1) * w + (x + 1)];
            int gy = -blur[(y - 1) * w + (x - 1)] - 2 * blur[(y - 1) * w + x] - blur[(y - 1) * w + (x + 1)]
                     + blur[(y + 1) * w + (x - 1)] + 2 * blur[(y + 1) * w + x] + blur[(y + 1) * w + (x + 1)];
            gradX[y * w + x] = static_cast<float>(std::abs(gx));
            gradY[y * w + x] = static_cast<float>(std::abs(gy));
        }
    }

    auto findHorizEdge = [&](int x0, int x1, int yStart, int yEnd, bool fromTop) -> int {
        int bestY = fromTop ? yStart : yEnd;
        float bestScore = -1.0f;
        for (int y = yStart; y <= yEnd; ++y) {
            float edgeSum = 0.0f;
            float contrastBonus = 0.0f;
            int yIn = fromTop ? std::min(h - 1, y + 3) : std::max(0, y - 3);
            int yOut = fromTop ? std::max(0, y - 3) : std::min(h - 1, y + 3);
            for (int x = x0; x <= x1; ++x) {
                edgeSum += gradY[y * w + x];
                int diff = static_cast<int>(blur[yIn * w + x]) - static_cast<int>(blur[yOut * w + x]);
                if (diff > 6) contrastBonus += diff * 1.5f;
            }
            float score = edgeSum + contrastBonus;
            if (score > bestScore) { bestScore = score; bestY = y; }
        }
        return bestY;
    };

    auto findVertEdge = [&](int y0, int y1, int xStart, int xEnd, bool fromLeft) -> int {
        int bestX = fromLeft ? xStart : xEnd;
        float bestScore = -1.0f;
        for (int x = xStart; x <= xEnd; ++x) {
            float edgeSum = 0.0f;
            float contrastBonus = 0.0f;
            int xIn = fromLeft ? std::min(w - 1, x + 3) : std::max(0, x - 3);
            int xOut = fromLeft ? std::max(0, x - 3) : std::min(w - 1, x + 3);
            for (int y = y0; y <= y1; ++y) {
                edgeSum += gradX[y * w + x];
                int diff = static_cast<int>(blur[y * w + xIn]) - static_cast<int>(blur[y * w + xOut]);
                if (diff > 6) contrastBonus += diff * 1.5f;
            }
            float score = edgeSum + contrastBonus;
            if (score > bestScore) { bestScore = score; bestX = x; }
        }
        return bestX;
    };

    int lxTop = findVertEdge(h / 6, h / 2, 2, w * 35 / 100, true);
    int lxBot = findVertEdge(h / 2, h * 5 / 6, 2, w * 35 / 100, true);
    int rxTop = findVertEdge(h / 6, h / 2, w * 65 / 100, w - 3, false);
    int rxBot = findVertEdge(h / 2, h * 5 / 6, w * 65 / 100, w - 3, false);

    int xL = std::max(2, std::min(lxTop, lxBot) + 2);
    int xR = std::min(w - 3, std::max(rxTop, rxBot) - 2);
    if (xR - xL < w / 3) { xL = w / 12; xR = w * 11 / 12; }
    int span = xR - xL;
    int x1 = xL + span / 3;
    int x2 = xL + (span * 2) / 3;

    int tyLeft  = findHorizEdge(xL, x1, 2, h * 35 / 100, true);
    int tyMid   = findHorizEdge(x1, x2, 2, h * 35 / 100, true);
    int tyRight = findHorizEdge(x2, xR, 2, h * 35 / 100, true);

    int byLeft  = findHorizEdge(xL, x1, h * 65 / 100, h - 3, false);
    int byMid   = findHorizEdge(x1, x2, h * 65 / 100, h - 3, false);
    int byRight = findHorizEdge(x2, xR, h * 65 / 100, h - 3, false);

    float tlX = static_cast<float>(lxTop) / w;
    float blX = static_cast<float>(lxBot) / w;
    float trX = static_cast<float>(rxTop) / w;
    float brX = static_cast<float>(rxBot) / w;

    float tlY = static_cast<float>(tyLeft) / h;
    float trY = static_cast<float>(tyRight) / h;
    float blY = static_cast<float>(byLeft) / h;
    float brY = static_cast<float>(byRight) / h;

    float topMidY = static_cast<float>(tyMid) / h;
    float botMidY = static_cast<float>(byMid) / h;
    float topCurveDelta = std::clamp(topMidY - (tlY + trY) * 0.5f, -0.14f, 0.14f);
    float botCurveDelta = std::clamp(botMidY - (blY + brY) * 0.5f, -0.14f, 0.14f);

    if ((trX - tlX) > 0.30f && (brX - blX) > 0.30f &&
        (blY - tlY) > 0.30f && (brY - trY) > 0.30f) {
        out10[0] = std::clamp(tlX, 0.01f, 0.45f);
        out10[1] = std::clamp(tlY, 0.01f, 0.45f);
        out10[2] = std::clamp(trX, 0.55f, 0.99f);
        out10[3] = std::clamp(trY, 0.01f, 0.45f);
        out10[4] = std::clamp(brX, 0.55f, 0.99f);
        out10[5] = std::clamp(brY, 0.55f, 0.99f);
        out10[6] = std::clamp(blX, 0.01f, 0.45f);
        out10[7] = std::clamp(blY, 0.55f, 0.99f);
        out10[8] = topCurveDelta;
        out10[9] = botCurveDelta;
    }
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_bookscan_local_nativeengine_NativeScanner_detectLiveQuadYPlane(
        JNIEnv* env,
        jobject /* thiz */,
        jbyteArray yBytes,
        jint width,
        jint height
) {
    jfloatArray outArr = env->NewFloatArray(10);
    if (!outArr) return nullptr;
    float res[10];
    jbyte* ptr = env->GetByteArrayElements(yBytes, nullptr);
    if (ptr) {
        detectQuadFromGray(reinterpret_cast<const uint8_t*>(ptr), width, height, res);
        env->ReleaseByteArrayElements(yBytes, ptr, JNI_ABORT);
    } else {
        res[0] = 0.06f; res[1] = 0.06f; res[2] = 0.94f; res[3] = 0.06f;
        res[4] = 0.94f; res[5] = 0.94f; res[6] = 0.06f; res[7] = 0.94f;
        res[8] = 0.0f;  res[9] = 0.0f;
    }
    env->SetFloatArrayRegion(outArr, 0, 10, res);
    return outArr;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_bookscan_local_nativeengine_NativeScanner_detectSmartQuadBitmap(
        JNIEnv* env,
        jobject /* thiz */,
        jobject srcBitmap
) {
    jfloatArray outArr = env->NewFloatArray(10);
    if (!outArr) return nullptr;
    float res[10] = {0.05f, 0.05f, 0.95f, 0.05f, 0.95f, 0.95f, 0.05f, 0.95f, 0.0f, 0.0f};

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, srcBitmap, &info) < 0 ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        env->SetFloatArrayRegion(outArr, 0, 10, res);
        return outArr;
    }
    void* ptr = nullptr;
    if (AndroidBitmap_lockPixels(env, srcBitmap, &ptr) < 0) {
        env->SetFloatArrayRegion(outArr, 0, 10, res);
        return outArr;
    }

    const int sw = static_cast<int>(info.width);
    const int sh = static_cast<int>(info.height);
    const auto* sPx = static_cast<const uint32_t*>(ptr);
    const int gw = 160;
    const int gh = std::max(60, static_cast<int>(160.0f * sh / std::max(1, sw)));
    std::vector<uint8_t> gray(static_cast<size_t>(gw) * gh);

    for (int y = 0; y < gh; ++y) {
        int sy = std::min(sh - 1, (y * sh) / gh);
        const uint32_t* row = sPx + sy * sw;
        for (int x = 0; x < gw; ++x) {
            int sx = std::min(sw - 1, (x * sw) / gw);
            uint32_t px = row[sx];
            int r = px & 0xFF, g = (px >> 8) & 0xFF, b = (px >> 16) & 0xFF;
            gray[y * gw + x] = static_cast<uint8_t>((r * 77 + g * 150 + b * 29) >> 8);
        }
    }
    AndroidBitmap_unlockPixels(env, srcBitmap);

    detectQuadFromGray(gray.data(), gw, gh, res);
    env->SetFloatArrayRegion(outArr, 0, 10, res);
    return outArr;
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

extern "C" JNIEXPORT jboolean JNICALL
Java_com_bookscan_local_nativeengine_NativeScanner_processPageNative(
        JNIEnv* env,
        jobject /* thiz */,
        jobject srcBitmap,
        jobject dstBitmap,
        jfloatArray quad10Arr,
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

    jfloat q[10];
    env->GetFloatArrayRegion(quad10Arr, 0, 10, q);
    const float tlX = q[0], tlY = q[1];
    const float trX = q[2], trY = q[3];
    const float brX = q[4], brY = q[5];
    const float blX = q[6], blY = q[7];
    const float topDelta = q[8];
    const float botDelta = q[9];

    const int sw = static_cast<int>(srcInfo.width);
    const int sh = static_cast<int>(srcInfo.height);
    const int dw = static_cast<int>(dstInfo.width);
    const int dh = static_cast<int>(dstInfo.height);
    const auto* sPx = static_cast<const uint32_t*>(srcPtr);
    auto* dPx = static_cast<uint32_t*>(dstPtr);

    const float archFactor = (extraCurveArch / 100.0f) * 0.16f;
    const float deskewRad = deskewDeg * 0.0174532925f;
    const float cosD = std::cos(deskewRad);
    const float sinD = std::sin(deskewRad);
    const float PI = 3.14159265f;

    for (int y = 0; y < dh; ++y) {
        float v0 = static_cast<float>(y) / static_cast<float>(std::max(1, dh - 1));
        uint32_t* dRow = dPx + y * dw;
        for (int x = 0; x < dw; ++x) {
            float u0 = static_cast<float>(x) / static_cast<float>(std::max(1, dw - 1));
            float u = u0, v = v0;
            if (std::fabs(deskewDeg) > 0.05f) {
                float du = u0 - 0.5f, dv = v0 - 0.5f;
                u = std::clamp(0.5f + du * cosD - dv * sinD, 0.0f, 1.0f);
                v = std::clamp(0.5f + du * sinD + dv * cosD, 0.0f, 1.0f);
            }

            float bulge = 4.0f * u * (1.0f - u);
            float extraY = 0.0f;
            if (std::fabs(archFactor) > 0.0005f) {
                if (isBookMode) {
                    float localU = (u < spineX)
                        ? (u / std::max(0.05f, spineX))
                        : ((u - spineX) / std::max(0.05f, 1.0f - spineX));
                    extraY = -std::sin(localU * PI) * archFactor;
                } else {
                    extraY = -std::sin(u * PI) * archFactor;
                }
            }

            float topX = tlX + (trX - tlX) * u;
            float topY = tlY + (trY - tlY) * u + topDelta * bulge + extraY;
            float botX = blX + (brX - blX) * u;
            float botY = blY + (brY - blY) * u + botDelta * bulge + extraY;

            float sx = (topX + (botX - topX) * v) * static_cast<float>(sw - 1);
            float sy = (topY + (botY - topY) * v) * static_cast<float>(sh - 1);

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
            lum[i] = static_cast<uint8_t>(((px & 0xFF) * 77 + ((px >> 8) & 0xFF) * 150 + ((px >> 16) & 0xFF) * 29) >> 8);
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
