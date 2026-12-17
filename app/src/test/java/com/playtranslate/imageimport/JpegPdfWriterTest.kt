package com.playtranslate.imageimport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Structural checks of the two containers the export writes, so a renamed
 * `*_pt.pdf` / `*_pt.cbz` is still a file a reader (and this importer) opens.
 */
class JpegPdfWriterTest {

    // Not a decodable image: the writer only wraps the bytes.
    private val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())

    private fun pdf(pages: Int): String {
        val out = ByteArrayOutputStream()
        val w = JpegPdfWriter(out)
        repeat(pages) { w.addPage(fakeJpeg, 1500, 2100) }
        w.finish()
        return out.toByteArray().toString(Charsets.ISO_8859_1)
    }

    @Test fun pdfHasHeaderTrailerAndOnePagePerAdd() {
        val s = pdf(3)
        assertTrue(s.startsWith("%PDF-1.4"))
        assertTrue(s.trimEnd().endsWith("%%EOF"))
        assertTrue("/Count 3" in s)
        assertEquals(3, Regex("/Type /Page /Parent").findAll(s).count())
        // 1500 px at 150 dpi = 720 pt; 2100 px = 1008 pt.
        assertTrue("/MediaBox [0 0 720.00 1008.00]" in s)
    }

    @Test fun pdfXrefOffsetsPointAtTheirObjects() {
        val s = pdf(2)
        val xrefAt = s.substringAfterLast("startxref\n").trim().substringBefore("\n").toInt()
        assertTrue(s.startsWith("xref", xrefAt))
        val entries = s.substring(xrefAt).lines().drop(2) // "xref", "0 N"
        // entry 0 is the free head; the rest must land on "<n> 0 obj".
        var n = 1
        for (line in entries.drop(1)) {
            if (!line.endsWith(" n ")) break
            val off = line.substring(0, 10).toInt()
            assertTrue("object $n at $off", s.startsWith("$n 0 obj", off))
            n++
        }
        assertEquals(1 + 2 * 3 + 2, n) // catalog + pages tree + 3 objects per page
    }

    @Test fun cbzIsAZipOfOrderedJpegs() {
        // Same recipe the exporter uses for CBZ.
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).apply { setLevel(Deflater.NO_COMPRESSION) }.use { zip ->
            for (i in 1..12) {
                zip.putNextEntry(ZipEntry(String.format(java.util.Locale.US, "%04d.jpg", i)))
                zip.write(fakeJpeg)
                zip.closeEntry()
            }
        }
        val names = ArrayList<String>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zin ->
            while (true) names += (zin.nextEntry ?: break).name
        }
        assertEquals(12, names.size)
        assertEquals("0001.jpg", names.first())
        assertEquals("0012.jpg", names.last())
        assertEquals(names.sortedWith(NaturalOrder), names) // reads back in page order
    }
}
