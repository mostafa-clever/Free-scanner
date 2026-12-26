package com.bookscan.local.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import java.io.File
import java.io.FileOutputStream

data class ScannedPage(
    val id: String,
    val file: File,
    val thumbFile: File,
    val sizeBytes: Long
)

class BookRepository(context: Context) {
    private val bookDir = File(context.filesDir, "books/active_book").apply { mkdirs() }
    private val orderFile = File(bookDir, "order.txt")

    fun loadPages(): List<ScannedPage> {
        val ids = if (orderFile.exists()) {
            orderFile.readLines().filter { it.isNotBlank() }
        } else {
            bookDir.listFiles { f -> f.name.startsWith("p_") && f.name.endsWith(".jpg") }
                ?.sortedBy { it.name }
                ?.map { it.name.removePrefix("p_").removeSuffix(".jpg") }
                ?: emptyList()
        }
        return ids.mapNotNull { id ->
            val f = File(bookDir, "p_$id.jpg")
            val tf = File(bookDir, "t_$id.jpg")
            if (f.exists()) ScannedPage(id, f, tf, f.length()) else null
        }
    }

    fun saveOrder(pages: List<ScannedPage>) {
        orderFile.writeText(pages.joinToString("\n") { it.id })
    }

    fun saveProcessedBitmap(bitmap: Bitmap, jpegQuality: Int): ScannedPage {
        val id = "${System.currentTimeMillis()}_${(100..999).random()}"
        val f = File(bookDir, "p_$id.jpg")
        val tf = File(bookDir, "t_$id.jpg")

        FileOutputStream(f).use { bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, it) }

        val scale = (260f / bitmap.width.coerceAtLeast(1)).coerceAtMost(1f)
        val thumb = Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true
        )
        FileOutputStream(tf).use { thumb.compress(Bitmap.CompressFormat.JPEG, 70, it) }
        if (thumb !== bitmap) thumb.recycle()

        val current = loadPages().toMutableList()
        val page = ScannedPage(id, f, tf, f.length())
        current.add(page)
        saveOrder(current)
        return page
    }

    fun deletePage(page: ScannedPage) {
        page.file.delete()
        page.thumbFile.delete()
        saveOrder(loadPages().filter { it.id != page.id })
    }

    fun clearAll() {
        bookDir.listFiles()?.forEach { it.delete() }
    }

    fun recompressAll(maxWidth: Int, jpegQuality: Int) {
        val pages = loadPages()
        for (p in pages) {
            val bmp = decodeSampled(p.file, maxWidth) ?: continue
            val scaled = if (bmp.width > maxWidth) {
                val h = (bmp.height * (maxWidth.toFloat() / bmp.width)).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bmp, maxWidth, h, true).also { bmp.recycle() }
            } else bmp
            FileOutputStream(p.file).use { scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality, it) }
            scaled.recycle()
        }
    }

    companion object {
        fun decodeSampled(file: File, maxDim: Int, rotationDeg: Int = 0): Bitmap? {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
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
            return rotated
        }
    }
}
