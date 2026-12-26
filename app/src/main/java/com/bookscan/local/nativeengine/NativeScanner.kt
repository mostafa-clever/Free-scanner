package com.bookscan.local.nativeengine

import android.graphics.Bitmap

enum class FilterMode(val code: Int, val label: String) {
    MAGIC_COLOR(1, "Magic Color"),
    MAGIC_BW(2, "Magic B&W"),
    CLEAN_GRAY(3, "Clean Gray"),
    ORIGINAL(0, "Original")
}

enum class BookMode(val label: String) {
    SINGLE("Document"),
    BOOK_LTR("Book 1 → 2"),
    BOOK_RTL("Book 2 ← 1")
}

object NativeScanner {
    init {
        System.loadLibrary("bookscan_engine")
    }

    external fun detectLiveQuadYPlane(yBytes: ByteArray, width: Int, height: Int): FloatArray

    external fun detectSmartQuadBitmap(srcBitmap: Bitmap): FloatArray

    external fun processPageNative(
        srcBitmap: Bitmap,
        dstBitmap: Bitmap,
        quad10Arr: FloatArray,
        spineX: Float,
        isBookMode: Boolean,
        extraCurveArch: Float,
        deskewDeg: Float,
        filterMode: Int,
        shadowRemove: Boolean,
        shadowStrength: Float,
        contrast: Float,
        fingerRemove: Boolean
    ): Boolean
}
