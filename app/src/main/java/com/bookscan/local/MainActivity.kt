package com.bookscan.local

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.bookscan.local.camera.AutoFlipAnalyzer
import com.bookscan.local.camera.FlipState
import com.bookscan.local.nativeengine.BookMode
import com.bookscan.local.nativeengine.FilterMode
import com.bookscan.local.nativeengine.NativeScanner
import com.bookscan.local.storage.BookRepository
import com.bookscan.local.storage.ScanDocument
import com.bookscan.local.storage.ScannedPage
import com.bookscan.local.storage.StreamingPdfWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import kotlin.math.hypot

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

    // Multi-Document State
    var documents by remember { mutableStateOf(repo.listDocuments()) }
    var activeDocId by remember { mutableStateOf(repo.ensureDefaultDocument()) }
    var pages by remember { mutableStateOf(repo.loadPages(activeDocId)) }

    fun refreshLibrary() {
        documents = repo.listDocuments()
        pages = repo.loadPages(activeDocId)
    }

    val activeDocTitle = remember(documents, activeDocId) {
        documents.find { it.id == activeDocId }?.title ?: "Scan Document"
    }

    // 0=Files, 1=Camera (Batch+Live), 2=Editor (Crop/Curve+Filters), 3=Pages & PDF
    var activeTab by remember { mutableIntStateOf(1) }
    var bookMode by remember { mutableStateOf(BookMode.SINGLE) }
    var batchMode by remember { mutableStateOf(true) }
    var filterMode by remember { mutableStateOf(FilterMode.MAGIC_COLOR) }
    var shadowRemove by remember { mutableStateOf(true) }
    var fingerRemove by remember { mutableStateOf(true) }
    var curveArch by remember { mutableFloatStateOf(0f) }
    var shadowStrength by remember { mutableFloatStateOf(0.85f) }
    var contrast by remember { mutableFloatStateOf(0.62f) }
    var deskewDeg by remember { mutableFloatStateOf(0f) }
    var spineX by remember { mutableFloatStateOf(0.50f) }
    var maxWidth by remember { mutableIntStateOf(1400) }
    var jpegQuality by remember { mutableIntStateOf(72) }

    // Studio state (NEVER manually recycle Compose-displayed bitmaps!)
    var activeRawFile by remember { mutableStateOf<File?>(null) }
    var rawBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var quad10 by remember { mutableStateOf(floatArrayOf(0.05f, 0.05f, 0.95f, 0.05f, 0.95f, 0.95f, 0.05f, 0.95f, 0f, 0f)) }
    var adjustEdgesMode by remember { mutableStateOf(false) }
    var eraseMode by remember { mutableStateOf(false) }
    var erasePoints by remember { mutableStateOf<List<Offset>>(emptyList()) }
    var rotationDeg by remember { mutableIntStateOf(0) }
    var showOriginal by remember { mutableStateOf(false) }
    var isProcessing by remember { mutableStateOf(false) }
    var batchQueueCount by remember { mutableIntStateOf(0) }

    var hasCamPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasCamPermission = it
    }

    // Safe PDF Save (SAF)
    val pdfExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                try {
                    val fileList = repo.loadPages(activeDocId).map { it.file }
                    val out = ctx.contentResolver.openOutputStream(uri)
                        ?: return@withContext "Could not open output file"
                    out.use { StreamingPdfWriter.writePdf(fileList, it) }
                    null
                } catch (e: Exception) {
                    e.message ?: "PDF export failed"
                }
            }
            if (err == null) {
                Toast.makeText(ctx, "Saved $activeDocTitle.pdf!", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(ctx, "Error: $err", Toast.LENGTH_LONG).show()
            }
        }
    }

    // Direct Share PDF via FileProvider (100% reliable fallback on every Android device!)
    fun shareDocumentPdf(docId: String, title: String) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val docPages = repo.loadPages(docId).map { it.file }
                    if (docPages.isEmpty()) return@withContext Result.failure<File>(Exception("No pages in document"))
                    val exportDir = File(ctx.cacheDir, "exports").apply { mkdirs() }
                    val safeName = title.replace(Regex("[^a-zA-Z0-9_\\-\\u0600-\\u06FF ]"), "").ifEmpty { "BookScan" }
                    val pdfFile = File(exportDir, "$safeName.pdf")
                    FileOutputStream(pdfFile).use { StreamingPdfWriter.writePdf(docPages, it) }
                    Result.success(pdfFile)
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            result.onSuccess { pdfFile ->
                try {
                    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", pdfFile)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/pdf"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    ctx.startActivity(Intent.createChooser(intent, "Share or Save PDF"))
                } catch (e: Exception) {
                    Toast.makeText(ctx, "Share error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }.onFailure {
                Toast.makeText(ctx, it.message ?: "Export failed", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun loadIntoEditor(file: File, initialQuad: FloatArray? = null) {
        activeRawFile = file
        erasePoints = emptyList()
        rotationDeg = 0
        showOriginal = false
        adjustEdgesMode = false
        activeTab = 2
        scope.launch {
            isProcessing = true
            val loaded = withContext(Dispatchers.Default) {
                val src = BookRepository.decodeSampled(file, 960, 0) ?: return@withContext null
                val detected = initialQuad ?: NativeScanner.detectSmartQuadBitmap(src)
                Pair(src, detected)
            }
            if (loaded != null) {
                rawBitmap = loaded.first
                quad10 = loaded.second
            }
            isProcessing = false
        }
    }

    fun refreshStudioPreview() {
        val rawFile = activeRawFile ?: return
        scope.launch {
            isProcessing = true
            val res = withContext(Dispatchers.Default) {
                val src = BookRepository.decodeSampled(rawFile, 960, rotationDeg) ?: return@withContext null
                val dst = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
                NativeScanner.processPageNative(
                    src, dst, quad10, spineX, bookMode != BookMode.SINGLE,
                    curveArch, deskewDeg, filterMode.code, shadowRemove,
                    shadowStrength, contrast, fingerRemove
                )
                if (erasePoints.isNotEmpty()) {
                    val c = AndroidCanvas(dst)
                    val p = Paint().apply { color = android.graphics.Color.WHITE; isAntiAlias = true }
                    val r = dst.width * 0.035f
                    erasePoints.forEach { pt -> c.drawCircle(pt.x * dst.width, pt.y * dst.height, r, p) }
                }
                Pair(src, dst)
            }
            if (res != null) {
                rawBitmap = res.first
                previewBitmap = res.second
            }
            isProcessing = false
        }
    }

    fun saveFileToActiveDoc(rawFile: File, useQuad: FloatArray?, navigateToPages: Boolean) {
        scope.launch {
            batchQueueCount++
            withContext(Dispatchers.Default) {
                try {
                    val isBook = bookMode != BookMode.SINGLE
                    val targetW = if (isBook) (maxWidth * 1.8f).toInt() else maxWidth
                    val src = BookRepository.decodeSampled(rawFile, targetW, rotationDeg) ?: return@withContext
                    val q = useQuad ?: NativeScanner.detectSmartQuadBitmap(src)
                    val dst = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
                    NativeScanner.processPageNative(
                        src, dst, q, spineX, isBook,
                        curveArch, deskewDeg, filterMode.code, shadowRemove,
                        shadowStrength, contrast, fingerRemove
                    )
                    if (erasePoints.isNotEmpty() && useQuad != null) {
                        val c = AndroidCanvas(dst)
                        val p = Paint().apply { color = android.graphics.Color.WHITE; isAntiAlias = true }
                        val r = dst.width * 0.035f
                        erasePoints.forEach { pt -> c.drawCircle(pt.x * dst.width, pt.y * dst.height, r, p) }
                    }
                    src.recycle()

                    if (isBook) {
                        val splitPx = (dst.width * spineX).toInt().coerceIn(20, dst.width - 20)
                        val leftBmp = Bitmap.createBitmap(dst, 0, 0, splitPx, dst.height)
                        val rightBmp = Bitmap.createBitmap(dst, splitPx, 0, dst.width - splitPx, dst.height)
                        dst.recycle()
                        val ordered = if (bookMode == BookMode.BOOK_RTL) listOf(rightBmp, leftBmp) else listOf(leftBmp, rightBmp)
                        ordered.forEach { half ->
                            repo.saveProcessedBitmap(activeDocId, half, jpegQuality)
                            half.recycle()
                        }
                    } else {
                        repo.saveProcessedBitmap(activeDocId, dst, jpegQuality)
                        dst.recycle()
                    }
                } catch (_: Exception) {}
            }
            batchQueueCount = (batchQueueCount - 1).coerceAtLeast(0)
            refreshLibrary()
            if (navigateToPages) {
                Toast.makeText(ctx, "Saved to $activeDocTitle", Toast.LENGTH_SHORT).show()
                activeTab = 3
            }
        }
    }

    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(60)
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            if (uris.size == 1 && !batchMode) {
                val tmp = File(ctx.cacheDir, "import_${System.currentTimeMillis()}.jpg")
                withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uris[0])?.use { ins ->
                        FileOutputStream(tmp).use { ins.copyTo(it) }
                    }
                }
                loadIntoEditor(tmp, null)
            } else {
                Toast.makeText(ctx, "Batch scanning ${uris.size} photos...", Toast.LENGTH_SHORT).show()
                uris.forEachIndexed { idx, uri ->
                    val tmp = File(ctx.cacheDir, "batch_${System.currentTimeMillis()}_$idx.jpg")
                    withContext(Dispatchers.IO) {
                        ctx.contentResolver.openInputStream(uri)?.use { ins ->
                            FileOutputStream(tmp).use { ins.copyTo(it) }
                        }
                    }
                    saveFileToActiveDoc(tmp, null, false)
                }
            }
        }
    }

    LaunchedEffect(activeTab, activeRawFile, quad10, filterMode, shadowRemove, fingerRemove, curveArch, shadowStrength, contrast, deskewDeg, bookMode, spineX, rotationDeg, erasePoints.size) {
        if (activeTab == 2 && activeRawFile != null) {
            refreshStudioPreview()
        }
    }

    val totalKb = remember(pages) { pages.sumOf { it.sizeBytes } / 1024 }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(activeDocTitle, fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1)
                        Text(
                            "${pages.size} pages · ${totalKb} KB" + if (batchQueueCount > 0) " · Processing $batchQueueCount..." else " · Offline",
                            fontSize = 11.sp,
                            color = Color(0xFF34D399)
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { shareDocumentPdf(activeDocId, activeDocTitle) }) {
                        Icon(Icons.Default.Share, "Share PDF", tint = Color(0xFF93C5FD))
                    }
                    Button(
                        onClick = {
                            if (pages.isEmpty()) Toast.makeText(ctx, "Scan at least 1 page first", Toast.LENGTH_SHORT).show()
                            else pdfExportLauncher.launch("${activeDocTitle.replace(" ", "_")}.pdf")
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("Save PDF", color = Color(0xFF052E16), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = activeTab == 0,
                    onClick = { refreshLibrary(); activeTab = 0 },
                    icon = { Icon(Icons.Default.Folder, null) },
                    label = { Text("Files (${documents.size})", fontSize = 11.sp) }
                )
                NavigationBarItem(
                    selected = activeTab == 1,
                    onClick = { activeTab = 1 },
                    icon = { Icon(Icons.Default.CameraAlt, null) },
                    label = { Text("Scan", fontSize = 11.sp) }
                )
                NavigationBarItem(
                    selected = activeTab == 2,
                    onClick = { activeTab = 2 },
                    icon = { Icon(Icons.Default.Crop, null) },
                    label = { Text("Edit", fontSize = 11.sp) }
                )
                NavigationBarItem(
                    selected = activeTab == 3,
                    onClick = { refreshLibrary(); activeTab = 3 },
                    icon = { Icon(Icons.Default.MenuBook, null) },
                    label = { Text("Pages (${pages.size})", fontSize = 11.sp) }
                )
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize().background(Color(0xFF0B0F17))) {
            when (activeTab) {
                0 -> FilesLibraryScreen(
                    documents = documents,
                    activeDocId = activeDocId,
                    onSelectDoc = { id ->
                        activeDocId = id
                        refreshLibrary()
                        activeTab = 3
                    },
                    onCreateDoc = { title ->
                        val created = repo.createDocument(title)
                        activeDocId = created.id
                        refreshLibrary()
                        activeTab = 1
                    },
                    onRenameDoc = { id, newTitle ->
                        repo.renameDocument(id, newTitle)
                        refreshLibrary()
                    },
                    onShareDoc = { doc -> shareDocumentPdf(doc.id, doc.title) },
                    onDeleteDoc = { id ->
                        repo.deleteDocument(id)
                        activeDocId = repo.ensureDefaultDocument()
                        refreshLibrary()
                    }
                )

                1 -> CaptureScreen(
                    hasPermission = hasCamPermission,
                    onRequestPermission = { permLauncher.launch(Manifest.permission.CAMERA) },
                    bookMode = bookMode,
                    onBookModeChange = { bookMode = it },
                    batchMode = batchMode,
                    onBatchModeToggle = { batchMode = !batchMode },
                    pageCount = pages.size,
                    processingCount = batchQueueCount,
                    onOpenPages = { refreshLibrary(); activeTab = 3 },
                    onImportClick = {
                        photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    onPhotoCaptured = { file, liveQuad, forceBatch ->
                        if (batchMode || forceBatch) {
                            saveFileToActiveDoc(file, liveQuad, false)
                        } else {
                            loadIntoEditor(file, liveQuad)
                        }
                    }
                )

                2 -> StudioScreen(
                    rawBitmap = rawBitmap,
                    previewBitmap = previewBitmap,
                    isProcessing = isProcessing,
                    quad10 = quad10,
                    onQuadChange = { quad10 = it },
                    adjustEdgesMode = adjustEdgesMode,
                    onToggleAdjustEdges = { adjustEdgesMode = !adjustEdgesMode; if (adjustEdgesMode) eraseMode = false },
                    bookMode = bookMode,
                    onBookModeChange = { bookMode = it },
                    filterMode = filterMode,
                    onFilterChange = { filterMode = it },
                    shadowRemove = shadowRemove,
                    onShadowRemoveChange = { shadowRemove = it },
                    fingerRemove = fingerRemove,
                    onFingerRemoveChange = { fingerRemove = it },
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
                    onEraseModeToggle = { eraseMode = !eraseMode; if (eraseMode) adjustEdgesMode = false },
                    canUndoErase = erasePoints.isNotEmpty(),
                    onUndoErase = { if (erasePoints.isNotEmpty()) erasePoints = erasePoints.dropLast(1) },
                    showOriginal = showOriginal,
                    onToggleOriginal = { showOriginal = !showOriginal },
                    onRotate90 = { rotationDeg = (rotationDeg + 90) % 360 },
                    onAutoDetect = {
                        rawBitmap?.let { bmp ->
                            quad10 = NativeScanner.detectSmartQuadBitmap(bmp)
                        }
                    },
                    onManualErase = { nx, ny ->
                        erasePoints = erasePoints + Offset(nx, ny)
                    },
                    onSaveClick = {
                        activeRawFile?.let { saveFileToActiveDoc(it, quad10, true) }
                    }
                )

                3 -> PagesScreen(
                    docTitle = activeDocTitle,
                    pages = pages,
                    maxWidth = maxWidth,
                    onMaxWidthChange = { maxWidth = it },
                    jpegQuality = jpegQuality,
                    onJpegQualityChange = { jpegQuality = it },
                    onMovePage = { from, to ->
                        val list = pages.toMutableList()
                        val item = list.removeAt(from)
                        list.add(to, item)
                        repo.saveOrder(activeDocId, list)
                        pages = list
                    },
                    onEditPage = { page ->
                        bookMode = BookMode.SINGLE
                        loadIntoEditor(page.file, floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f, 0f, 0f))
                    },
                    onDeletePage = { page ->
                        repo.deletePage(activeDocId, page)
                        refreshLibrary()
                    },
                    onRecompressAll = {
                        scope.launch {
                            withContext(Dispatchers.Default) { repo.recompressAll(activeDocId, maxWidth, jpegQuality) }
                            refreshLibrary()
                            Toast.makeText(ctx, "All pages recompressed!", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onClearAll = {
                        repo.clearPages(activeDocId)
                        refreshLibrary()
                    },
                    onExportPdf = {
                        if (pages.isNotEmpty()) pdfExportLauncher.launch("${activeDocTitle.replace(" ", "_")}.pdf")
                    },
                    onSharePdf = { shareDocumentPdf(activeDocId, activeDocTitle) }
                )
            }
        }
    }
}

@Composable
fun FilesLibraryScreen(
    documents: List<ScanDocument>,
    activeDocId: String,
    onSelectDoc: (String) -> Unit,
    onCreateDoc: (String) -> Unit,
    onRenameDoc: (String, String) -> Unit,
    onShareDoc: (ScanDocument) -> Unit,
    onDeleteDoc: (String) -> Unit
) {
    var showNewDialog by remember { mutableStateOf(false) }
    var newTitle by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<ScanDocument?>(null) }
    var renameText by remember { mutableStateOf("") }

    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Button(
            onClick = { newTitle = ""; showNewDialog = true },
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3B82F6)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.Add, null)
            Spacer(Modifier.width(6.dp))
            Text("New Separate Document / Book", fontWeight = FontWeight.Bold)
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            items(documents, key = { it.id }) { doc ->
                val isSelected = doc.id == activeDocId
                val coverBmp = remember(doc.id, doc.pageCount, doc.totalBytes) {
                    doc.coverThumb?.let { BookRepository.decodeSampled(it, 180) }
                }
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (isSelected) Color(0xFF1A2942) else Color(0xFF131926)
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, if (isSelected) Color(0xFF3B82F6) else Color(0xFF28334A), RoundedCornerShape(12.dp))
                        .clickable { onSelectDoc(doc.id) }
                ) {
                    Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.size(54.dp, 68.dp).clip(RoundedCornerShape(6.dp)).background(Color.Black), contentAlignment = Alignment.Center) {
                            if (coverBmp != null) {
                                Image(coverBmp.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                            } else {
                                Icon(Icons.Default.Description, null, tint = Color.Gray)
                            }
                        }
                        Column(Modifier.weight(1f)) {
                            Text(doc.title, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color.White)
                            Text("${doc.pageCount} pages · ${doc.totalBytes / 1024} KB", fontSize = 12.sp, color = Color(0xFF94A3B8))
                        }
                        IconButton(onClick = { renameTarget = doc; renameText = doc.title }) {
                            Icon(Icons.Default.Edit, "Rename", tint = Color(0xFF93C5FD))
                        }
                        IconButton(onClick = { onShareDoc(doc) }) {
                            Icon(Icons.Default.Share, "Share PDF", tint = Color(0xFF34D399))
                        }
                        IconButton(onClick = { onDeleteDoc(doc.id) }) {
                            Icon(Icons.Default.Delete, "Delete", tint = Color(0xFFFCA5A5))
                        }
                    }
                }
            }
        }
    }

    if (showNewDialog) {
        AlertDialog(
            onDismissRequest = { showNewDialog = false },
            title = { Text("New Document / Book") },
            text = {
                OutlinedTextField(
                    value = newTitle,
                    onValueChange = { newTitle = it },
                    label = { Text("Name (e.g. Physics Ch.4)") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = { showNewDialog = false; onCreateDoc(newTitle) }) { Text("Create & Scan") }
            },
            dismissButton = {
                TextButton(onClick = { showNewDialog = false }) { Text("Cancel") }
            }
        )
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename Document") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = { onRenameDoc(target.id, renameText); renameTarget = null }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
fun CaptureScreen(
    hasPermission: Boolean,
    onRequestPermission: () -> Unit,
    bookMode: BookMode,
    onBookModeChange: (BookMode) -> Unit,
    batchMode: Boolean,
    onBatchModeToggle: () -> Unit,
    pageCount: Int,
    processingCount: Int,
    onOpenPages: () -> Unit,
    onImportClick: () -> Unit,
    onPhotoCaptured: (File, FloatArray, Boolean) -> Unit
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var autoFlipOn by remember { mutableStateOf(false) }
    var torchOn by remember { mutableStateOf(false) }
    var flipState by remember { mutableStateOf(FlipState.ARMED) }
    var liveQuad by remember { mutableStateOf(floatArrayOf(0.06f, 0.06f, 0.94f, 0.06f, 0.94f, 0.94f, 0.06f, 0.94f, 0f, 0f)) }
    var cameraRef by remember { mutableStateOf<Camera?>(null) }
    var imageCaptureRef by remember { mutableStateOf<ImageCapture?>(null) }
    val analyzerExec = remember { Executors.newSingleThreadExecutor() }

    fun takePhoto(forceBatch: Boolean) {
        val ic = imageCaptureRef ?: return
        val capturedQuad = liveQuad.copyOf()
        try {
            ToneGenerator(AudioManager.STREAM_SYSTEM, 70).startTone(ToneGenerator.TONE_PROP_BEEP, 70)
        } catch (_: Exception) {}
        val outFile = File(ctx.cacheDir, "cap_${System.currentTimeMillis()}.jpg")
        val opts = ImageCapture.OutputFileOptions.Builder(outFile).build()
        ic.takePicture(opts, ContextCompat.getMainExecutor(ctx), object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(res: ImageCapture.OutputFileResults) {
                onPhotoCaptured(outFile, capturedQuad, forceBatch)
            }
            override fun onError(exc: ImageCaptureException) {
                Toast.makeText(ctx, "Capture failed: ${exc.message}", Toast.LENGTH_SHORT).show()
            }
        })
    }

    Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                            try {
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
                                        isAutoFlipEnabled = { autoFlipOn },
                                        onLiveQuad = { q ->
                                            ContextCompat.getMainExecutor(context).execute { liveQuad = q }
                                        },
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
                            } catch (_: Exception) {}
                        }, ContextCompat.getMainExecutor(context))
                        previewView
                    },
                    modifier = Modifier.fillMaxSize()
                )

                // LIVE DETECTED CURVED BOUNDARY OVERLAY!
                Canvas(Modifier.fillMaxSize()) {
                    val w = size.width
                    val h = size.height
                    val tl = Offset(liveQuad[0] * w, liveQuad[1] * h)
                    val tr = Offset(liveQuad[2] * w, liveQuad[3] * h)
                    val br = Offset(liveQuad[4] * w, liveQuad[5] * h)
                    val bl = Offset(liveQuad[6] * w, liveQuad[7] * h)
                    val topCtrl = Offset((tl.x + tr.x) / 2f, (tl.y + tr.y) / 2f + liveQuad[8] * h * 2f)
                    val botCtrl = Offset((bl.x + br.x) / 2f, (bl.y + br.y) / 2f + liveQuad[9] * h * 2f)

                    val path = Path().apply {
                        moveTo(tl.x, tl.y)
                        quadraticBezierTo(topCtrl.x, topCtrl.y, tr.x, tr.y)
                        lineTo(br.x, br.y)
                        quadraticBezierTo(botCtrl.x, botCtrl.y, bl.x, bl.y)
                        close()
                    }
                    drawPath(path, color = Color(0x2810B981))
                    drawPath(path, color = Color(0xFF10B981), style = Stroke(width = 5f))

                    listOf(tl, tr, br, bl).forEach { pt ->
                        drawCircle(Color(0xFF10B981), radius = 10f, center = pt)
                    }

                    if (bookMode != BookMode.SINGLE) {
                        val midTopX = (tl.x + tr.x) / 2f
                        val midBotX = (bl.x + br.x) / 2f
                        drawLine(
                            color = Color(0xFF3B82F6),
                            start = Offset(midTopX, (tl.y + tr.y) / 2f),
                            end = Offset(midBotX, (bl.y + br.y) / 2f),
                            strokeWidth = 4f,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f))
                        )
                    }
                }

                if (bookMode != BookMode.SINGLE) {
                    Row(
                        Modifier.align(Alignment.TopCenter).padding(top = 10.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        BadgeLabel(if (bookMode == BookMode.BOOK_LTR) "PAGE 1" else "PAGE 2")
                        BadgeLabel(if (bookMode == BookMode.BOOK_LTR) "PAGE 2" else "PAGE 1")
                    }
                }

                // Batch & Auto-Flip HUD
                Surface(
                    color = Color(0xCC0B0F17),
                    shape = RoundedCornerShape(99.dp),
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)
                ) {
                    val statusText = when {
                        autoFlipOn -> flipState.label
                        processingCount > 0 -> "Batch saving ($processingCount queued)..."
                        batchMode -> "Batch Mode ON — keep shooting"
                        else -> "Single Shot — opens Editor"
                    }
                    Text(
                        statusText,
                        color = Color(0xFF34D399),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                    )
                }
            }
        }

        // Mode Bar: Document | Book 1->2 | Book 2<-1
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            BookMode.entries.forEach { mode ->
                FilterChip(
                    selected = bookMode == mode,
                    onClick = { onBookModeChange(mode) },
                    label = { Text(mode.label, fontSize = 11.sp) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Camera Controls Row
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                OutlinedButton(
                    onClick = onImportClick,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) { Text("Gallery", fontSize = 11.sp) }
                FilterChip(
                    selected = batchMode,
                    onClick = onBatchModeToggle,
                    label = { Text(if (batchMode) "Batch ON" else "Batch OFF", fontSize = 10.sp) }
                )
            }

            Box(
                Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF3B82F6))
                    .border(4.dp, Color.White, CircleShape)
                    .clickable(enabled = hasPermission) { takePhoto(false) }
            )

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(
                        selected = autoFlipOn,
                        onClick = { autoFlipOn = !autoFlipOn },
                        label = { Text("AutoFlip", fontSize = 10.sp) }
                    )
                    IconButton(onClick = {
                        torchOn = !torchOn
                        cameraRef?.cameraControl?.enableTorch(torchOn)
                    }, modifier = Modifier.size(34.dp)) {
                        Icon(if (torchOn) Icons.Default.FlashOn else Icons.Default.FlashOff, null)
                    }
                }
                Button(
                    onClick = onOpenPages,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    modifier = Modifier.height(30.dp)
                ) {
                    Text("Done ($pageCount)", color = Color(0xFF052E16), fontSize = 11.sp, fontWeight = FontWeight.Bold)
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
    rawBitmap: Bitmap?,
    previewBitmap: Bitmap?,
    isProcessing: Boolean,
    quad10: FloatArray,
    onQuadChange: (FloatArray) -> Unit,
    adjustEdgesMode: Boolean,
    onToggleAdjustEdges: () -> Unit,
    bookMode: BookMode,
    onBookModeChange: (BookMode) -> Unit,
    filterMode: FilterMode,
    onFilterChange: (FilterMode) -> Unit,
    shadowRemove: Boolean,
    onShadowRemoveChange: (Boolean) -> Unit,
    fingerRemove: Boolean,
    onFingerRemoveChange: (Boolean) -> Unit,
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
    onAutoDetect: () -> Unit,
    onManualErase: (Float, Float) -> Unit,
    onSaveClick: () -> Unit
) {
    var activeHandle by remember { mutableIntStateOf(-1) } // 0=TL,1=TR,2=BR,3=BL,4=TopMid,5=BotMid
    val displayBmp = if (adjustEdgesMode || showOriginal) rawBitmap else previewBitmap

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier.fillMaxWidth().height(340.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xFF05080F)),
            contentAlignment = Alignment.Center
        ) {
            if (displayBmp != null) {
                Image(
                    bitmap = displayBmp.asImageBitmap(),
                    contentDescription = "Scan Preview",
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxSize().pointerInput(adjustEdgesMode, eraseMode, quad10) {
                        if (adjustEdgesMode) {
                            detectDragGestures(
                                onDragStart = { pos ->
                                    val w = size.width.toFloat().coerceAtLeast(1f)
                                    val h = size.height.toFloat().coerceAtLeast(1f)
                                    val nx = pos.x / w
                                    val ny = pos.y / h
                                    val pts = listOf(
                                        Offset(quad10[0], quad10[1]),
                                        Offset(quad10[2], quad10[3]),
                                        Offset(quad10[4], quad10[5]),
                                        Offset(quad10[6], quad10[7]),
                                        Offset((quad10[0] + quad10[2]) / 2f, (quad10[1] + quad10[3]) / 2f + quad10[8]),
                                        Offset((quad10[6] + quad10[4]) / 2f, (quad10[7] + quad10[5]) / 2f + quad10[9])
                                    )
                                    var best = -1
                                    var bestD = 0.14f
                                    pts.forEachIndexed { idx, p ->
                                        val d = hypot(nx - p.x, ny - p.y)
                                        if (d < bestD) { bestD = d; best = idx }
                                    }
                                    activeHandle = best
                                },
                                onDragEnd = { activeHandle = -1 },
                                onDrag = { change, _ ->
                                    if (activeHandle < 0) return@detectDragGestures
                                    val nx = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0.01f, 0.99f)
                                    val ny = (change.position.y / size.height.coerceAtLeast(1)).coerceIn(0.01f, 0.99f)
                                    val next = quad10.copyOf()
                                    when (activeHandle) {
                                        0 -> { next[0] = nx; next[1] = ny }
                                        1 -> { next[2] = nx; next[3] = ny }
                                        2 -> { next[4] = nx; next[5] = ny }
                                        3 -> { next[6] = nx; next[7] = ny }
                                        4 -> { next[8] = (ny - (next[1] + next[3]) / 2f).coerceIn(-0.22f, 0.22f) }
                                        5 -> { next[9] = (ny - (next[7] + next[5]) / 2f).coerceIn(-0.22f, 0.22f) }
                                    }
                                    onQuadChange(next)
                                }
                            )
                        } else if (eraseMode) {
                            detectDragGestures { change, _ ->
                                val nx = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                val ny = (change.position.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                onManualErase(nx, ny)
                            }
                        }
                    }
                )

                // Draw Interactive 6-Handle Crop + Curve Mesh when in Adjust Edges Mode
                if (adjustEdgesMode) {
                    Canvas(Modifier.fillMaxSize()) {
                        val w = size.width
                        val h = size.height
                        val tl = Offset(quad10[0] * w, quad10[1] * h)
                        val tr = Offset(quad10[2] * w, quad10[3] * h)
                        val br = Offset(quad10[4] * w, quad10[5] * h)
                        val bl = Offset(quad10[6] * w, quad10[7] * h)
                        val topMid = Offset((tl.x + tr.x) / 2f, (tl.y + tr.y) / 2f + quad10[8] * h)
                        val botMid = Offset((bl.x + br.x) / 2f, (bl.y + br.y) / 2f + quad10[9] * h)
                        val topCtrl = Offset((tl.x + tr.x) / 2f, (tl.y + tr.y) / 2f + quad10[8] * h * 2f)
                        val botCtrl = Offset((bl.x + br.x) / 2f, (bl.y + br.y) / 2f + quad10[9] * h * 2f)

                        val path = Path().apply {
                            moveTo(tl.x, tl.y)
                            quadraticBezierTo(topCtrl.x, topCtrl.y, tr.x, tr.y)
                            lineTo(br.x, br.y)
                            quadraticBezierTo(botCtrl.x, botCtrl.y, bl.x, bl.y)
                            close()
                        }
                        drawPath(path, color = Color(0xFF10B981), style = Stroke(width = 4f))
                        listOf(tl, tr, br, bl).forEach { pt ->
                            drawCircle(Color(0xFF10B981), radius = 18f, center = pt)
                            drawCircle(Color.White, radius = 18f, center = pt, style = Stroke(3f))
                        }
                        listOf(topMid, botMid).forEach { pt ->
                            drawCircle(Color(0xFFF59E0B), radius = 16f, center = pt)
                            drawCircle(Color.White, radius = 16f, center = pt, style = Stroke(3f))
                        }
                    }
                }
            } else {
                Text("Capture or import a page first", color = Color.Gray)
            }
            if (isProcessing) CircularProgressIndicator(Modifier.size(34.dp))
        }

        // Primary Action Row
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(
                onClick = onSaveClick,
                enabled = previewBitmap != null && !isProcessing,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                modifier = Modifier.weight(1f)
            ) {
                Text(if (bookMode == BookMode.SINGLE) "Save Page" else "Split & Save (+2)", color = Color(0xFF052E16), fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
            FilterChip(selected = adjustEdgesMode, onClick = onToggleAdjustEdges, label = { Text("Crop/Curve", fontSize = 11.sp) })
            FilterChip(selected = eraseMode, onClick = onEraseModeToggle, label = { Text("Eraser", fontSize = 11.sp) })
        }

        // Utility Row
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = onAutoDetect, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("Auto Edge", fontSize = 11.sp) }
            FilterChip(selected = showOriginal, onClick = onToggleOriginal, label = { Text(if (showOriginal) "Original" else "Compare", fontSize = 11.sp) })
            OutlinedButton(onClick = onRotate90, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("↻ 90°", fontSize = 11.sp) }
            OutlinedButton(onClick = onUndoErase, enabled = canUndoErase, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("Undo", fontSize = 11.sp) }
        }

        // Magic Filter Pills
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
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Remove Shadow & Lighting Waves", fontSize = 13.sp)
                    Switch(checked = shadowRemove, onCheckedChange = onShadowRemoveChange)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Auto Edge-Finger Removal", fontSize = 13.sp)
                    Switch(checked = fingerRemove, onCheckedChange = onFingerRemoveChange)
                }
                Text("Book Spine Arch Fine-Tune: ${curveArch.toInt()}", fontSize = 12.sp, color = Color.LightGray)
                Slider(value = curveArch, onValueChange = onCurveArchChange, valueRange = -40f..40f)

                Text("Shadow/Wave Removal: ${(shadowStrength * 100).toInt()}%", fontSize = 12.sp, color = Color.LightGray)
                Slider(value = shadowStrength, onValueChange = onShadowStrengthChange, valueRange = 0f..1f)

                Text("Digital Text Crispness: ${(contrast * 100).toInt()}%", fontSize = 12.sp, color = Color.LightGray)
                Slider(value = contrast, onValueChange = onContrastChange, valueRange = 0.1f..1f)

                Text("Fine Deskew: ${String.format("%.1f", deskewDeg)}°", fontSize = 12.sp, color = Color.LightGray)
                Slider(value = deskewDeg, onValueChange = onDeskewChange, valueRange = -15f..15f)

                if (bookMode != BookMode.SINGLE) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Spine Split: ${(spineX * 100).toInt()}%", fontSize = 12.sp, color = Color.LightGray)
                        OutlinedButton(onClick = {
                            onBookModeChange(if (bookMode == BookMode.BOOK_RTL) BookMode.BOOK_LTR else BookMode.BOOK_RTL)
                        }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                            Text(if (bookMode == BookMode.BOOK_RTL) "2 ← 1" else "1 → 2", fontSize = 11.sp)
                        }
                    }
                    Slider(value = spineX, onValueChange = onSpineXChange, valueRange = 0.3f..0.7f)
                }
            }
        }
    }
}

@Composable
fun PagesScreen(
    docTitle: String,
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
    onExportPdf: () -> Unit,
    onSharePdf: () -> Unit
) {
    Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF131926))) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("$docTitle — Compression & PDF", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = { onMaxWidthChange(1100); onJpegQualityChange(56) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("Ultra-Light", fontSize = 11.sp) }
                    OutlinedButton(onClick = { onMaxWidthChange(1400); onJpegQualityChange(72) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("Balanced", fontSize = 11.sp) }
                    OutlinedButton(onClick = { onMaxWidthChange(2000); onJpegQualityChange(86) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) { Text("Crisp HD", fontSize = 11.sp) }
                }
                Text("Max Width: ${maxWidth}px · JPEG Quality: $jpegQuality%", fontSize = 12.sp, color = Color.LightGray)
                Slider(value = maxWidth.toFloat(), onValueChange = { onMaxWidthChange(it.toInt()) }, valueRange = 800f..2200f)
                Slider(value = jpegQuality.toFloat(), onValueChange = { onJpegQualityChange(it.toInt()) }, valueRange = 40f..95f)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = onRecompressAll, modifier = Modifier.weight(1f), contentPadding = PaddingValues(6.dp)) { Text("Compress", fontSize = 11.sp) }
                    Button(
                        onClick = onExportPdf,
                        enabled = pages.isNotEmpty(),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(6.dp)
                    ) { Text("Save PDF", color = Color(0xFF052E16), fontWeight = FontWeight.Bold, fontSize = 11.sp) }
                    OutlinedButton(onClick = onSharePdf, enabled = pages.isNotEmpty(), contentPadding = PaddingValues(6.dp)) { Text("Share", fontSize = 11.sp) }
                    IconButton(onClick = onClearAll, enabled = pages.isNotEmpty(), modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Default.DeleteSweep, null, tint = Color(0xFFFCA5A5))
                    }
                }
            }
        }

        if (pages.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("No scanned pages in $docTitle yet.", color = Color.Gray)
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
                        val f = if (page.thumbFile.exists()) page.thumbFile else page.file
                        BookRepository.decodeSampled(f, 260)
                    }
                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1C2436))) {
                        Column {
                            if (thumbBmp != null) {
                                Image(
                                    bitmap = thumbBmp.asImageBitmap(),
                                    contentDescription = "Page ${idx + 1}",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxWidth().height(150.dp).background(Color.Black).clickable { onEditPage(page) }
                                )
                            } else {
                                Box(Modifier.fillMaxWidth().height(150.dp).background(Color.Black), contentAlignment = Alignment.Center) {
                                    Icon(Icons.Default.BrokenImage, null, tint = Color.Gray)
                                }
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
