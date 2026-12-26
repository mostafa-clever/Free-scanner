package com.bookscan.local.storage

import android.graphics.BitmapFactory
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream

object StreamingPdfWriter {

    fun writePdf(jpegFiles: List<File>, outStream: OutputStream) {
        val validFiles = jpegFiles.filter { it.exists() && it.length() > 0L }
        require(validFiles.isNotEmpty()) { "No valid pages to export" }

        val out = BufferedOutputStream(outStream, 64 * 1024)
        val offsets = mutableListOf<Long>()
        var bytesWritten = 0L

        fun writeStr(s: String) {
            val b = s.toByteArray(Charsets.ISO_8859_1)
            out.write(b)
            bytesWritten += b.size
        }

        fun startObj(objNum: Int) {
            while (offsets.size <= objNum) offsets.add(0L)
            offsets[objNum] = bytesWritten
            writeStr("$objNum 0 obj\n")
        }

        writeStr("%PDF-1.4\n%\u00FF\u00FF\u00FF\u00FF\n")

        val count = validFiles.size
        val pageObjIds = (0 until count).map { 5 + it * 3 }

        startObj(1)
        writeStr("<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

        startObj(2)
        val kids = pageObjIds.joinToString(" ") { "$it 0 R" }
        writeStr("<< /Type /Pages /Count $count /Kids [$kids] >>\nendobj\n")

        val copyBuf = ByteArray(32 * 1024)
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }

        validFiles.forEachIndexed { idx, file ->
            BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
            val w = boundsOpts.outWidth.coerceAtLeast(1)
            val h = boundsOpts.outHeight.coerceAtLeast(1)
            val fileLen = file.length()

            val imgId = 3 + idx * 3
            val contentId = 4 + idx * 3
            val pageId = 5 + idx * 3

            val ptW = 595.28
            val ptH = String.format(java.util.Locale.US, "%.2f", ptW * (h.toDouble() / w.toDouble()))

            startObj(imgId)
            writeStr("<< /Type /XObject /Subtype /Image /Width $w /Height $h /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length $fileLen >>\nstream\n")
            FileInputStream(file).use { fis ->
                var read: Int
                while (fis.read(copyBuf).also { read = it } > 0) {
                    out.write(copyBuf, 0, read)
                    bytesWritten += read
                }
            }
            writeStr("\nendstream\nendobj\n")

            val drawCmd = "q\n$ptW 0 0 $ptH 0 0 cm\n/Im0 Do\nQ\n"
            startObj(contentId)
            writeStr("<< /Length ${drawCmd.length} >>\nstream\n${drawCmd}endstream\nendobj\n")

            startObj(pageId)
            writeStr("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $ptW $ptH] /Resources << /XObject << /Im0 $imgId 0 R >> >> /Contents $contentId 0 R >>\nendobj\n")
        }

        val xrefStart = bytesWritten
        val totalObjs = 3 + count * 3
        writeStr("xref\n0 $totalObjs\n0000000000 65535 f \n")
        for (i in 1 until totalObjs) {
            writeStr(String.format(java.util.Locale.US, "%010d 00000 n \n", offsets[i]))
        }
        writeStr("trailer\n<< /Size $totalObjs /Root 1 0 R >>\nstartxref\n$xrefStart\n%%EOF")
        out.flush()
    }
}
