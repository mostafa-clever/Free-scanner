package com.bookscan.local.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import java.io.File
import java.io.FileOutputStream

data class ScanDocument(
    val id: String,
    val title: String,
    val pageCount: Int,
    val totalBytes: Long,
    val coverThumb: File?
)

data class ScannedPage(
    val id: String,
    val file: File,
    val thumbFile: File,
    val sizeBytes: Long
)

/**
 * Multi-Document / Multi-Book disk-backed repository.
 * Every separate PDF/book lives in its own folder under filesDir/books/<docId>/.
 */
class BookRepository(context: Context) {
    private val booksRoot = File(context.filesDir, "books").apply { mkdirs() }

    private fun docDir(docId: String) = File(booksRoot, docId).apply { mkdirs() }
    private fun titleFile(docId: String) = File(docDir(docId), "title.txt")
    private fun orderFile(docId: String) = File(docDir(docId), "order.txt")

    fun ensureDefaultDocument(): String {
        val existing = listDocuments()
        if (existing.isNotEmpty()) return existing.first().id
        return createDocument("My First Scan").id
    }

    fun listDocuments(): List<ScanDocument> {
        val dirs = booksRoot.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.sortedByDescending { it.lastModified() }.map { dir ->
            val id = dir.name
            val tf = File(dir, "title.txt")
            val title = if (tf.exists()) tf.readText().trim().ifEmpty { id } else id
            val pages = loadPages(id)
            ScanDocument(
                id = id,
                title = title,
                pageCount = pages.size,
                totalBytes = pages.sumOf { it.sizeBytes },
                coverThumb = pages.firstOrNull()?.thumbFile?.takeIf { it.exists() }
            )
        }
    }

    fun createDocument(title: String): ScanDocument {
        val id = "doc_${System.currentTimeMillis()}"
        val dir = docDir(id)
        val cleanTitle = title.trim().ifEmpty { "Scan ${System.currentTimeMillis() % 10000}" }
        titleFile(id).writeText(cleanTitle)
        dir.setLastModified(System.currentTimeMillis())
        return ScanDocument(id, cleanTitle, 0, 0L, null)
    }

    fun renameDocument(docId: String, newTitle: String) {
        val clean = newTitle.trim()
        if (clean.isNotEmpty()) {
            titleFile(docId).writeText(clean)
        }
    }

    fun deleteDocument(docId: String) {
        File(booksRoot, docId).deleteRecursively()
    }

    fun loadPages(docId: String): List<ScannedPage> {
        val dir = docDir(docId)
        val of = orderFile(docId)
        val ids = try {
            if (of.exists()) {
                of.readLines().filter { it.isNotBlank() }
            } else {
                dir.listFiles { f -> f.name.startsWith("p_") && f.name.endsWith(".jpg") }
                    ?.sortedBy { it.name }
                    ?.map { it.name.removePrefix("p_").removeSuffix(".jpg") }
                    ?: emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
        return ids.mapNotNull { id ->
            val f = File(dir, "p_$id.jpg")
            val tf = File(dir, "t_$id.jpg")
            if (f.exists() && f.length() > 0L) ScannedPage(id, f, tf, f.length()) else null
        }
    }

    fun saveOrder(docId: String, pages: List<ScannedPage>) {
        try {
            orderFile(docId).writeText(pages.joinToString("\n") { it.id })
        } catch (_: Exception) {}
    }

    fun saveProcessedBitmap(docId: String, bitmap: Bitmap, jpegQuality: Int): ScannedPage {
        val dir = docDir(docId)
        val id = "${System.currentTimeMillis()}_${(100..999).random()}"
        val f = File(dir, "p_$id.jpg")
        val tf = File(dir, "t_$id.jpg")

        FileOutputStream(f).use { bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(35, 95), it) }

        val scale = (260f / bitmap.width.coerceAtLeast(1)).coerceAtMost(1f)
        val thumb = Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true
        )
        FileOutputStream(tf).use { thumb.compress(Bitmap.CompressFormat.JPEG, 70, it) }
        if (thumb !== bitmap) thumb.recycle()

        val current = loadPages(docId).toMutableList()
        val page = ScannedPage(id, f, tf, f.length())
        current.add(page)
        saveOrder(docId, current)
        dir.setLastModified(System.currentTimeMillis())
        return page
    }

    fun deletePage(docId: String, page: ScannedPage) {
        page.file.delete()
        page.thumbFile.delete()
        saveOrder(docId, loadPages(docId).filter { it.id != page.id })
    }

    fun clearPages(docId: String) {
        val dir = docDir(docId)
        dir.listFiles { f -> f.name.startsWith("p_") || f.name.startsWith("t_") || f.name == "order.txt" }
            ?.forEach { it.delete() }
    }

    fun recompressAll(docId: String, maxWidth: Int, jpegQuality: Int) {
        val pages = loadPages(docId)
        for (p in pages) {
            try {
                val bmp = decodeSampled(p.file, maxWidth) ?: continue
                val scaled = if (bmp.width > maxWidth) {
                    val h = (bmp.height * (maxWidth.toFloat() / bmp.width)).toInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(bmp, maxWidth, h, true).also { bmp.recycle() }
                } else bmp
                FileOutputStream(p.file).use { scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality, it) }
                scaled.recycle()
            } catch (_: Exception) {}
        }
    }

    companion object {
        fun decodeSampled(file: File, maxDim: Int, rotationDeg: Int = 0): Bitmap? {
            return try {
                if (!file.exists() || file.length() == 0L) return null
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, opts)
                if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
                var sample = 1
                while (opts.outWidth / sample > maxDim * 2 || opts.outHeight / sample > maxDim * 2) {
                    sample *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val raw = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
                if (rotationDeg == 0) return raw
                val m = Matrix().apply { postRotate(rotationDeg.toFloat()) }
                val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                if (rotated !== raw) raw.recycle()
                rotated
            } catch (_: Exception) {
                null
            }
        }
    }
}
