# BookScan Local (Native Android — Kotlin + Jetpack Compose + C++17 NDK)

Ultra-lightweight, **100% offline** Android book & document scanner built specifically to stay smooth on budget/low-RAM ("potato") phones even across 200+ page books.

## Key Engineering Highlights
- **Zero Cloud, Zero Internet Permission, Zero OpenCV Bloat (~5 MB APK):** All image processing runs in a custom C++17 JNI engine (`app/src/main/cpp/bookscan_engine.cpp`).
- **Normal Document + Book Mode (`1 → 2` LTR / `2 ← 1` RTL):** Single-page Document mode and double-page Book mode with automatic spine-gutter splitting.
- **64-Point Curved Contour Flattening:** Traces the actual curved top & bottom paper contours across 64 columns (ignoring skin-tone fingers on edges), applies median + Gaussian smoothing, and uses arc-length horizontal remapping so curved book pages and waves flatten cleanly.
- **True Shadow & Wave Removal + Magic Digital Filters:** Uses an O(N) 2D Summed-Area Table (Integral Image) for local background illumination division, turning shadowed/wavy paper into pure `#FFFFFF` digital pages while preserving colored ink & yellow highlighters (**Magic Color**), or razor-sharp laser-printed **Magic B&W**.
- **Auto Edge-Finger Removal + Manual Eraser:** YCbCr margin skin detection with shadow-rim dilation and local paper inpainting, plus a touch-drag Magic Eraser brush with Undo.
- **Auto-Flip & Capture Detector:** Live CameraX spine guide + zero-allocation `48×36` Y-plane motion/stability detector (`AutoFlipAnalyzer.kt`).
- **Potato-Phone RAM Architecture & Streaming PDF Export:** Every page is immediately compressed to JPEG on disk + 260px thumbnail (`BookRepository.kt`). `StreamingPdfWriter.kt` streams JPEG bytes directly into a PDF 1.4 file (`/Filter /DCTDecode`) with zero re-encoding and <5 MB RAM usage.

## Build APK Automatically via GitHub Actions
Open the **Actions** tab → **Build BookScanLocal APK** runs automatically on push and uploads `BookScanLocal-debug-apk`.
