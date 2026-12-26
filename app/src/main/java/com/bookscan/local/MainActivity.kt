package com.bookscan.local

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.bookscan.local.camera.AutoFlipAnalyzer
import com.bookscan.local.camera.FlipState
import com.bookscan.local.nativeengine.BookMode
import com.bookscan.local.nativeengine.FilterMode
import com.bookscan.local.nativeengine.NativeScanner
import com.bookscan.local.storage.BookRepository
import com.bookscan.local.storage.ScannedPage
import com.bookscan.local.storage.StreamingPdfWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = Color(0xFF0B0F17),
                    surface = Color(0xFF131926),
                    primary = Color(0xFF3B82F6),
                    secondary = Color(0xFF10B981)
                )
            ) {
                BookScanApp()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookScanApp() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val repo = remember { BookRepository(ctx) }

    var activeTab by remember { mutableIntStateOf(0) }
    var bookMode by remember { mutableStateOf(BookMode.BOOK_LTR) }
    var filterMode by remember { mutableStateOf(FilterMode.MAGIC_COLOR) }
    var shadowRemove by remember { mutableStateOf(true) }
    var fingerRemove by remember { mutableStateOf(true) }
    var curveArch by remember { mutableFloatStateOf(0f) }
    var shadowStrength by remember { mutableFloatStateOf(0.85f) }
    var contrast by remember { mutableFloatStateOf(0.62f) }
    var deskewDeg by remember { mutableFloatStateOf(0f) }
    var spineX by remember { mutableFloatStateOf(0.50f) }
    var autoEdgeDetect by remember { mutableStateOf(true) }
    val flatFallbackMesh = remember {
        FloatArray(132).apply {
            this[0] = 0.03f; this[1] = 0.97f
            for (i in 0 until 64) { this[2 + i] = 0.04f; this[66 + i] = 0.96f }
            this[130] = 0.50f; this[131] = 0f
        }
    }
    var maxWidth by remember { mutableIntStateOf(1400) }
    var jpegQuality by remember { mutableIntStateOf(72) }

    var pages by remember { mutableStateOf(repo.loadPages()) }
    var activeRawFile by remember { mutableStateOf<File?>(null) }
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var isProcessing by remember { mutableStateOf(false) }
    var eraseMode by remember { mutableStateOf(false) }
    var erasePoints by remember { mutableStateOf<List<Offset>>(emptyList()) }
    var rotationDeg by remember { mutableIntStateOf(0) }
    var showOriginal by remember { mutableStateOf(false) }

    var hasCamPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasCamPermission = it
    }

    val pdfExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            withContext(Dispatchers.IO) {
                ctx.contentResolver.openOutputStream(uri)?.use { out ->
                    StreamingPdfWriter.writePdf(pages.map { it.file }, out)
                }
            }
            Toast.makeText(ctx, "Exported ${pages.size}-page PDF!", Toast.LENGTH_SHORT).show()
        }
    }

    fun refreshStudioPreview() {
        val rawFile = activeRawFile ?: return
        scope.launch {
            isProcessing = true
            val result = withContext(Dispatchers.Default) {
                val src = BookRepository.decodeSampled(rawFile, 960, rotationDeg) ?: return@withContext null
                if (showOriginal) return@withContext src
                val dst = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
                val mesh = if (autoEdgeDetect) NativeScanner.detectCurvedMeshNative(src) else flatFallbackMesh
                val effectiveSpine = if (autoEdgeDetect && mesh[131] > 0.5f) mesh[130] else spineX
                NativeScanner.processPageNative(
                    src, dst, mesh, effectiveSpine, bookMode != BookMode.SINGLE,
                    curveArch, deskewDeg, filterMode.code, shadowRemove,
                    shadowStrength, contrast, fingerRemove
                )
                if (erasePoints.isNotEmpty()) {
                    val c = AndroidCanvas(dst)
                    val p = Paint().apply { color = android.graphics.Color.WHITE; isAntiAlias = true }
                    val r = dst.width * 0.035f
                    erasePoints.forEach { pt -> c.drawCircle(pt.x * dst.width, pt.y * dst.height, r, p) }
                }
                src.recycle()
                dst
            }
            previewBitmap?.recycle()
            previewBitmap = result
            isProcessing = false
        }
    }

    fun saveRawFileToBook(rawFile: File, navigateToPages: Boolean) {
        scope.launch {
            isProcessing = true
            withContext(Dispatchers.Default) {
                val isBook = bookMode != BookMode.SINGLE
                val targetW = if (isBook) (maxWidth * 1.8f).toInt() else maxWidth
                val src = BookRepository.decodeSampled(rawFile, targetW, rotationDeg) ?: return@withContext
                val dst = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
                val mesh = if (autoEdgeDetect) NativeScanner.detectCurvedMeshNative(src) else flatFallbackMesh
                val effectiveSpine = if (autoEdgeDetect && mesh[131] > 0.5f) mesh[130] else spineX
                NativeScanner.processPageNative(
                    src, dst, mesh, effectiveSpine, isBook,
                    curveArch, deskewDeg, filterMode.code, shadowRemove,
                    shadowStrength, contrast, fingerRemove
                )
                if (erasePoints.isNotEmpty()) {
                    val c = AndroidCanvas(dst)
                    val p = Paint().apply { color = android.graphics.Color.WHITE; isAntiAlias = true }
                    val r = dst.width * 0.035f
                    erasePoints.forEach { pt -> c.drawCircle(pt.x * dst.width, pt.y * dst.height, r, p) }
                }
                src.recycle()

                if (isBook) {
                    val splitPx = (dst.width * effectiveSpine).toInt().coerceIn(20, dst.width - 20)
                    val leftBmp = Bitmap.createBitmap(dst, 0, 0, splitPx, dst.height)
                    val rightBmp = Bitmap.createBitmap(dst, splitPx, 0, dst.width - splitPx, dst.height)
                    dst.recycle()
                    val ordered = if (bookMode == BookMode.BOOK_RTL) listOf(rightBmp, leftBmp) else listOf(leftBmp, rightBmp)
                    ordered.forEach { half ->
                        repo.saveProcessedBitmap(half, jpegQuality)
                        half.recycle()
                    }
                } else {
                    repo.saveProcessedBitmap(dst, jpegQuality)
                    dst.recycle()
                }
            }
            pages = repo.loadPages()
            isProcessing = false
            if (navigateToPages) {
                Toast.makeText(ctx, "Saved to book (${pages.size} pages)", Toast.LENGTH_SHORT).show()
                activeTab = 2
            }
        }
    }

    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(50)
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            if (uris.size == 1) {
                val tmp = File(ctx.cacheDir, "import_single.jpg")
                withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uris[0])?.use { ins ->
                        FileOutputStream(tmp).use { ins.copyTo(it) }
                    }
                }
                activeRawFile = tmp
                erasePoints = emptyList(); rotationDeg = 0; showOriginal = false
                activeTab = 1
                refreshStudioPreview()
            } else {
                Toast.makeText(ctx, "Batch processing ${uris.size} photos...", Toast.LENGTH_SHORT).show()
                uris.forEachIndexed { idx, uri ->
                    val tmp = File(ctx.cacheDir, "batch_$idx.jpg")
                    withContext(Dispatchers.IO) {
                        ctx.contentResolver.openInputStream(uri)?.use { ins ->
                            FileOutputStream(tmp).use { ins.copyTo(it) }
                        }
                    }
                    saveRawFileToBook(tmp, false)
                }
                activeTab = 2
            }
        }
    }

    LaunchedEffect(activeTab, filterMode, shadowRemove, fingerRemove, autoEdgeDetect, curveArch, shadowStrength, contrast, deskewDeg, bookMode, spineX, rotationDeg, showOriginal, erasePoints.size) {
        if (activeTab == 1 && activeRawFile != null) {
            refreshStudioPreview()
        }
    }

    val totalKb = remember(pages) { pages.sumOf { it.sizeBytes } / 1024 }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("BookScan Local", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Text("${pages.size} pages · ${totalKb} KB · 100% Offline", fontSize = 11.sp, color = Color(0xFF34D399))
                    }
                },
                actions = {
                    Button(
                        onClick = {
                            if (pages.isEmpty()) Toast.makeText(ctx, "Scan at least 1 page first", Toast.LENGTH_SHORT).show()
                            else pdfExportLauncher.launch("BookScan_${System.currentTimeMillis()}.pdf")
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text("PDF", color = Color(0xFF052E16), fontWeight = FontWeight.Bold)
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = activeTab == 0,
                    onClick = { activeTab = 0 },
                    icon = { Icon(Icons.Default.CameraAlt, null) },
                    label = { Text("Capture") }
                )
                NavigationBarItem(
                    selected = activeTab == 1,
                    onClick = { activeTab = 1 },
                    icon = { Icon(Icons.Default.AutoFixHigh, null) },
                    label = { Text("Dewarp & Filter") }
                )
                NavigationBarItem(
                    selected = activeTab == 2,
                    onClick = { activeTab = 2 },
                    icon = { Icon(Icons.Default.MenuBook, null) },
                    label = { Text("Pages (${pages.size})") }
                )
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize().background(Color(0xFF0B0F17))) {
            when (activeTab) {
                0 -> CaptureScreen(
                    hasPermission = hasCamPermission,
                    onRequestPermission = { permLauncher.launch(Manifest.permission.CAMERA) },
                    bookMode = bookMode,
                    onBookModeChange = { bookMode = it },
                    onImportClick = {
                        photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    onPhotoCaptured = { file, autoDirect ->
                        if (autoDirect) {
                            saveRawFileToBook(file, false)
                        } else {
                            activeRawFile = file
                            erasePoints = emptyList(); rotationDeg = 0; showOriginal = false
                            activeTab = 1
                            refreshStudioPreview()
                        }
                    }
                )

                1 -> StudioScreen(
                    previewBitmap = previewBitmap,
                    isProcessing = isProcessing,
                    bookMode = bookMode,
                    onBookModeChange = { bookMode = it },
                    filterMode = filterMode,
                    onFilterChange = { filterMode = it },
                    shadowRemove = shadowRemove,
                    onShadowRemoveChange = { shadowRemove = it },
                    fingerRemove = fingerRemove,
                    onFingerRemoveChange = { fingerRemove = it },
                    autoEdgeDetect = autoEdgeDetect,
                    onAutoEdgeDetectChange = { autoEdgeDetect = it },
                    curveArch = curveArch,
                    onCurveArchChange = { curveArch = it },
                    shadowStrength = shadowStrength,
                    onShadowStrengthChange = { shadowStrength = it },
                    contrast = contrast,
                    onContrastChange = { contrast = it },
                    deskewDeg = deskewDeg,
                    onDeskewChange = { deskewDeg = it },
                    spineX = spineX,
                    onSpineXChange = { spineX = it },
                    eraseMode = eraseMode,
                    onEraseModeToggle = { eraseMode = !eraseMode },
                    canUndoErase = erasePoints.isNotEmpty(),
                    onUndoErase = { if (erasePoints.isNotEmpty()) erasePoints = erasePoints.dropLast(1) },
                    showOriginal = showOriginal,
                    onToggleOriginal = { showOriginal = !showOriginal },
                    onRotate90 = { rotationDeg = (rotationDeg + 90) % 360 },
                    onManualErase = { normX, normY ->
                        erasePoints = erasePoints + Offset(normX, normY)
                        previewBitmap?.let { bmp ->
                            val c = AndroidCanvas(bmp)
                            val p = Paint().apply { color = android.graphics.Color.WHITE; isAntiAlias = true }
                            c.drawCircle(normX * bmp.width, normY * bmp.height, bmp.width * 0.035f, p)
                        }
                    },
                    onSaveClick = {
                        activeRawFile?.let { saveRawFileToBook(it, true) }
                    }
                )

                2 -> PagesScreen(
                    pages = pages,
                    maxWidth = maxWidth,
                    onMaxWidthChange = { maxWidth = it },
                    jpegQuality = jpegQuality,
                    onJpegQualityChange = { jpegQuality = it },
                    onMovePage = { from, to ->
                        val list = pages.toMutableList()
                        val item = list.removeAt(from)
                        list.add(to, item)
                        repo.saveOrder(list)
                        pages = list
                    },
                    onEditPage = { page ->
                        activeRawFile = page.file
                        bookMode = BookMode.SINGLE
                        erasePoints = emptyList()
                        rotationDeg = 0
                        showOriginal = false
                        activeTab = 1
                        refreshStudioPreview()
                    },
                    onDeletePage = { page ->
                        repo.deletePage(page)
                        pages = repo.loadPages()
                    },
                    onRecompressAll = {
                        scope.launch {
                            withContext(Dispatchers.Default) { repo.recompressAll(maxWidth, jpegQuality) }
                            pages = repo.loadPages()
                            Toast.makeText(ctx, "All pages recompressed!", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onClearAll = {
                        repo.clearAll()
                        pages = emptyList()
                    },
                    onExportPdf = {
                        if (pages.isNotEmpty()) pdfExportLauncher.launch("BookScan_${System.currentTimeMillis()}.pdf")
                    }
                )
            }
        }
    }
}

@Composable
fun CaptureScreen(
    hasPermission: Boolean,
    onRequestPermission: () -> Unit,
    bookMode: BookMode,
    onBookModeChange: (BookMode) -> Unit,
    onImportClick: () -> Unit,
    onPhotoCaptured: (File, Boolean) -> Unit
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var autoFlipOn by remember { mutableStateOf(false) }
    var torchOn by remember { mutableStateOf(false) }
    var flipState by remember { mutableStateOf(FlipState.ARMED) }
    var cameraRef by remember { mutableStateOf<Camera?>(null) }
    var imageCaptureRef by remember { mutableStateOf<ImageCapture?>(null) }
    val analyzerExec = remember { Executors.newSingleThreadExecutor() }

    fun takePhoto(autoDirect: Boolean) {
        val ic = imageCaptureRef ?: return
        try {
            ToneGenerator(AudioManager.STREAM_SYSTEM, 70).startTone(ToneGenerator.TONE_PROP_BEEP, 80)
        } catch (_: Exception) {}
        val outFile = File(ctx.cacheDir, "cap_${System.currentTimeMillis()}.jpg")
        val opts = ImageCapture.OutputFileOptions.Builder(outFile).build()
        ic.takePicture(opts, ContextCompat.getMainExecutor(ctx), object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(res: ImageCapture.OutputFileResults) {
                onPhotoCaptured(outFile, autoDirect)
            }
            override fun onError(exc: ImageCaptureException) {
                Toast.makeText(ctx, "Capture failed: ${exc.message}", Toast.LENGTH_SHORT).show()
            }
        })
    }

    Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            if (!hasPermission) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Camera permission needed for live scanning", color = Color.LightGray)
                    Button(onClick = onRequestPermission) { Text("Grant Camera Permission") }
                    OutlinedButton(onClick = onImportClick) { Text("Or Import Photos from Gallery") }
                }
            } else {
                AndroidView(
                    factory = { context ->
                        val previewView = PreviewView(context)
                        val future = ProcessCameraProvider.getInstance(context)
                        future.addListener({
                            val provider = future.get()
                            val preview = Preview.Builder().build().also {
                                it.setSurfaceProvider(previewView.surfaceProvider)
                            }
                            val capture = ImageCapture.Builder()
                                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                                .build()
                            val analysis = ImageAnalysis.Builder()
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()
                            analysis.setAnalyzer(
                                analyzerExec,
                                AutoFlipAnalyzer(
                                    isEnabled = { autoFlipOn },
                                    onStateChanged = { st, _ ->
                                        ContextCompat.getMainExecutor(context).execute { flipState = st }
                                    },
                                    onTriggerCapture = {
                                        ContextCompat.getMainExecutor(context).execute { takePhoto(true) }
                                    }
                                )
                            )
                            provider.unbindAll()
                            cameraRef = provider.bindToLifecycle(
                                lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture, analysis
                            )
                            imageCaptureRef = capture
                        }, ContextCompat.getMainExecutor(context))
                        previewView
                    },
                    modifier = Modifier.fillMaxSize()
                )

                if (bookMode != BookMode.SINGLE) {
                    Canvas(Modifier.fillMaxSize()) {
                        drawLine(
                            color = Color(0xFF3B82F6),
                            start = Offset(size.width / 2f, size.height * 0.05f),
                            end = Offset(size.width / 2f, size.height * 0.95f),
                            strokeWidth = 4f,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(16f, 12f))
                        )
                    }
                    Row(
                        Modifier.align(Alignment.TopCenter).padding(top = 12.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        val leftTxt = if (bookMode == BookMode.BOOK_LTR) "PAGE 1" else "PAGE 2"
                        val rightTxt = if (bookMode == BookMode.BOOK_LTR) "PAGE 2" else "PAGE 1"
                        BadgeLabel(leftTxt)
                        BadgeLabel(rightTxt)
                    }
                }

                if (autoFlipOn) {
                    Surface(
                        color = Color(0xCC0B0F17),
                        shape = RoundedCornerShape(99.dp),
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp)
                    ) {
                        Text(
                            flipState.label,
                            color = Color(0xFF34D399),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            BookMode.entries.forEach { mode ->
                val selected = bookMode == mode
                FilterChip(
                    selected = selected,
                    onClick = { onBookModeChange(mode) },
                    label = { Text(mode.label, fontSize = 12.sp) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            OutlinedButton(onClick = onImportClick) { Text("Gallery", fontSize = 12.sp) }

            Box(
                Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF3B82F6))
                    .border(4.dp, Color.White, CircleShape)
                    .clickable(enabled = hasPermission) { takePhoto(false) }
            )

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = autoFlipOn,
                    onClick = { autoFlipOn = !autoFlipOn },
                    label = { Text("AutoFlip", fontSize = 11.sp) }
                )
                IconButton(onClick = {
                    torchOn = !torchOn
                    cameraRef?.cameraControl?.enableTorch(torchOn)
                }) {
                    Icon(if (torchOn) Icons.Default.FlashOn else Icons.Default.FlashOff, null)
                }
            }
        }
    }
}

@Composable
private fun BadgeLabel(text: String) {
    Surface(color = Color(0xCC0B0F17), shape = RoundedCornerShape(99.dp)) {
        Text(text, color = Color(0xFF93C5FD), fontSize = 11.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
    }
}

@Composable
fun StudioScreen(
    previewBitmap: Bitmap?,
    isProcessing: Boolean,
    bookMode: BookMode,
    onBookModeChange: (BookMode) -> Unit,
    filterMode: FilterMode,
    onFilterChange: (FilterMode) -> Unit,
    shadowRemove: Boolean,
    onShadowRemoveChange: (Boolean) -> Unit,
    fingerRemove: Boolean,
    onFingerRemoveChange: (Boolean) -> Unit,
    autoEdgeDetect: Boolean,
    onAutoEdgeDetectChange: (Boolean) -> Unit,
    curveArch: Float,
    onCurveArchChange: (Float) -> Unit,
    shadowStrength: Float,
    onShadowStrengthChange: (Float) -> Unit,
    contrast: Float,
    onContrastChange: (Float) -> Unit,
    deskewDeg: Float,
    onDeskewChange: (Float) -> Unit,
    spineX: Float,
    onSpineXChange: (Float) -> Unit,
    eraseMode: Boolean,
    onEraseModeToggle: () -> Unit,
    canUndoErase: Boolean,
    onUndoErase: () -> Unit,
    showOriginal: Boolean,
    onToggleOriginal: () -> Unit,
    onRotate90: () -> Unit,
    onManualErase: (Float, Float) -> Unit,
    onSaveClick: () -> Unit
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            Modifier.fillMaxWidth().height(340.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xFF05080F)),
            contentAlignment = Alignment.Center
        ) {
            if (previewBitmap != null) {
                Image(
                    bitmap = previewBitmap.asImageBitmap(),
                    contentDescription = "Processed Scan",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().pointerInput(eraseMode) {
                        if (eraseMode) {
                            detectDragGestures { change, _ ->
                                val nx = (change.position.x / size.width).coerceIn(0f, 1f)
                                val ny = (change.position.y / size.height).coerceIn(0f, 1f)
                                onManualErase(nx, ny)
                            }
                        }
                    }
                )
            } else {
                Text("Capture or import a page first", color = Color.Gray)
            }
            if (isProcessing) CircularProgressIndicator(Modifier.size(34.dp))
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onSaveClick,
                enabled = previewBitmap != null && !isProcessing,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                modifier = Modifier.weight(1f)
            ) {
                val lbl = if (bookMode == BookMode.SINGLE) "Save Page" else "Split & Save (+2)"
                Text(lbl, color = Color(0xFF052E16), fontWeight = FontWeight.Bold)
            }
            OutlinedButton(onClick = {
                onBookModeChange(if (bookMode == BookMode.BOOK_RTL) BookMode.BOOK_LTR else BookMode.BOOK_RTL)
            }) { Text(if (bookMode == BookMode.BOOK_RTL) "2 ← 1" else "1 → 2") }
            FilterChip(selected = eraseMode, onClick = onEraseModeToggle, label = { Text("Eraser") })
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = showOriginal, onClick = onToggleOriginal, label = { Text(if (showOriginal) "Original" else "Compare", fontSize = 11.sp) })
            OutlinedButton(onClick = onRotate90, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) { Text("↻ 90°", fontSize = 11.sp) }
            OutlinedButton(onClick = onUndoErase, enabled = canUndoErase, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) { Text("Undo Erase", fontSize = 11.sp) }
            OutlinedButton(onClick = {
                onBookModeChange(if (bookMode == BookMode.SINGLE) BookMode.BOOK_LTR else BookMode.SINGLE)
            }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) { Text(if (bookMode == BookMode.SINGLE) "Doc" else "Book", fontSize = 11.sp) }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterMode.entries.forEach { m ->
                FilterChip(
                    selected = filterMode == m,
                    onClick = { onFilterChange(m) },
                    label = { Text(m.label, fontSize = 11.sp) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF131926))) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Remove Shadow & Waves", fontSize = 13.sp)
                    Switch(checked = shadowRemove, onCheckedChange = onShadowRemoveChange)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto 64-Point Curved Contour Flattening", fontSize = 13.sp)
                    Switch(checked = autoEdgeDetect, onCheckedChange = onAutoEdgeDetectChange)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto Edge-Finger Removal", fontSize = 13.sp)
                    Switch(checked = fingerRemove, onCheckedChange = onFingerRemoveChange)
                }
                Text("Extra Manual Curve Fine-Tune: ${curveArch.toInt()}", fontSize = 12.sp, color = Color.LightGray)
                Slider(value = curveArch, onValueChange = onCurveArchChange, valueRange = -45f..45f)

                Text("Shadow/Wave Removal Strength: ${(shadowStrength * 100).toInt()}%", fontSize = 12.sp, color = Color.LightGray)
                Slider(value = shadowStrength, onValueChange = onShadowStrengthChange, valueRange = 0f..1f)

                Text("Digital Text Crispness: ${(contrast * 100).toInt()}%", fontSize = 12.sp, color = Color.LightGray)
                Slider(value = contrast, onValueChange = onContrastChange, valueRange = 0.1f..1f)

                Text("Fine Deskew: ${String.format("%.1f", deskewDeg)}°", fontSize = 12.sp, color = Color.LightGray)
                Slider(value = deskewDeg, onValueChange = onDeskewChange, valueRange = -15f..15f)

                if (bookMode != BookMode.SINGLE) {
                    Text("Book Spine Split Position: ${(spineX * 100).toInt()}%", fontSize = 12.sp, color = Color.LightGray)
                    Slider(value = spineX, onValueChange = onSpineXChange, valueRange = 0.3f..0.7f)
                }
            }
        }
    }
}

@Composable
fun PagesScreen(
    pages: List<ScannedPage>,
    maxWidth: Int,
    onMaxWidthChange: (Int) -> Unit,
    jpegQuality: Int,
    onJpegQualityChange: (Int) -> Unit,
    onMovePage: (Int, Int) -> Unit,
    onEditPage: (ScannedPage) -> Unit,
    onDeletePage: (ScannedPage) -> Unit,
    onRecompressAll: () -> Unit,
    onClearAll: () -> Unit,
    onExportPdf: () -> Unit
) {
    Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF131926))) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Compression (Potato-Phone Storage)", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { onMaxWidthChange(1100); onJpegQualityChange(56) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("Ultra-Light", fontSize = 11.sp) }
                    OutlinedButton(onClick = { onMaxWidthChange(1400); onJpegQualityChange(72) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("Balanced", fontSize = 11.sp) }
                    OutlinedButton(onClick = { onMaxWidthChange(2000); onJpegQualityChange(86) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("Crisp HD", fontSize = 11.sp) }
                }
                Text("Max Width: ${maxWidth}px · JPEG Quality: $jpegQuality%", fontSize = 12.sp, color = Color.LightGray)
                Slider(value = maxWidth.toFloat(), onValueChange = { onMaxWidthChange(it.toInt()) }, valueRange = 800f..2200f)
                Slider(value = jpegQuality.toFloat(), onValueChange = { onJpegQualityChange(it.toInt()) }, valueRange = 40f..95f)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onRecompressAll, modifier = Modifier.weight(1f)) { Text("Recompress All", fontSize = 12.sp) }
                    Button(
                        onClick = onExportPdf,
                        enabled = pages.isNotEmpty(),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                        modifier = Modifier.weight(1f)
                    ) { Text("Export PDF", color = Color(0xFF052E16), fontWeight = FontWeight.Bold) }
                    IconButton(onClick = onClearAll, enabled = pages.isNotEmpty()) {
                        Icon(Icons.Default.DeleteSweep, null, tint = Color(0xFFFCA5A5))
                    }
                }
            }
        }

        if (pages.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("No scanned pages yet.", color = Color.Gray)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(140.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                itemsIndexed(pages, key = { _, p -> p.id }) { idx, page ->
                    val thumbBmp = remember(page.id, page.sizeBytes) {
                        BitmapFactory.decodeFile(if (page.thumbFile.exists()) page.thumbFile.absolutePath else page.file.absolutePath)
                    }
                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1C2436))) {
                        Column {
                            if (thumbBmp != null) {
                                Image(
                                    bitmap = thumbBmp.asImageBitmap(),
                                    contentDescription = "Page ${idx + 1}",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxWidth().height(160.dp).background(Color.Black).clickable { onEditPage(page) }
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("P.${idx + 1}", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                Text("${page.sizeBytes / 1024} KB", fontSize = 11.sp, color = Color.LightGray)
                            }
                            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                                IconButton(onClick = { onMovePage(idx, idx - 1) }, enabled = idx > 0, modifier = Modifier.size(30.dp)) {
                                    Icon(Icons.Default.ChevronLeft, null)
                                }
                                IconButton(onClick = { onMovePage(idx, idx + 1) }, enabled = idx < pages.lastIndex, modifier = Modifier.size(30.dp)) {
                                    Icon(Icons.Default.ChevronRight, null)
                                }
                                IconButton(onClick = { onDeletePage(page) }, modifier = Modifier.size(30.dp)) {
                                    Icon(Icons.Default.Delete, null, tint = Color(0xFFFCA5A5))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
