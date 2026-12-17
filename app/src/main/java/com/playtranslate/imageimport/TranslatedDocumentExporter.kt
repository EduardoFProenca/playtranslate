package com.playtranslate.imageimport

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.playtranslate.OcrManager
import com.playtranslate.OcrTokenScope
import com.playtranslate.Prefs
import com.playtranslate.camera.CameraTranslator
import com.playtranslate.camera.render.SnapshotCore
import com.playtranslate.language.SourceLanguageProfiles
import com.playtranslate.ui.TextBox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val TAG = "TranslatedDocExporter"

/** Boxes (translation filled in) plus the AU size they are expressed in. */
private typealias Boxes = Pair<List<TextBox>, Pair<Int, Int>>

/**
 * Saves the WHOLE document under review as a PDF or CBZ with the translation
 * painted onto every page.
 *
 * Pages are processed one at a time and streamed to the output, so memory
 * stays flat no matter how many pages there are:
 *  1. a page already translated during review reuses its [CachedScene]
 *     (no second OCR / translation call);
 *  2. any other page runs OCR + translation headlessly, mirroring
 *     [ImageImportSession]'s cycle (same gates, same colour sampling);
 *  3. [PageTypesetter] paints the translation onto the page (outlined,
 *     legible lettering over a patch covering the original text) — the
 *     saved page has its own look, tuned for reading rather than for a
 *     live overlay;
 *  4. the page is JPEG-encoded and appended to the PDF / zip.
 *
 * Call from a coroutine; it switches dispatchers internally (the rasterizer
 * needs the main thread). Cancellation-safe: cancel the calling job and the
 * caller deletes the partial file.
 */
class TranslatedDocumentExporter(context: Context) {

    enum class Format { PDF, CBZ }

    /** [untranslated] = pages written WITHOUT a translation (no text found,
     *  or OCR/translation failed); [failed] = pages that could not even be
     *  rendered and were left out. */
    class Result(val written: Int, val untranslated: Int, val failed: Int)

    private val appContext = context.applicationContext
    private val prefs = Prefs(appContext)
    private val translator = CameraTranslator(appContext)

    /**
     * @param cachedScenes scenes already completed during review, by page
     *   index — snapshot them on the main thread before calling (the page
     *   cache is main-thread-only).
     */
    suspend fun export(
        source: PageSource,
        cachedScenes: Map<Int, ImageImportSession.CachedScene>,
        format: Format,
        out: OutputStream,
        onProgress: (done: Int, total: Int) -> Unit,
    ): Result {
        val total = source.pageCount
        val bias = documentLayoutBiasFor(source)
        var written = 0
        var untranslated = 0
        var failed = 0

        val pdf = if (format == Format.PDF) JpegPdfWriter(out.buffered()) else null
        val zip = if (format == Format.CBZ) {
            // JPEGs don't deflate; storing keeps the write fast.
            ZipOutputStream(out.buffered()).apply { setLevel(Deflater.NO_COMPRESSION) }
        } else null

        try {
            for (i in 0 until total) {
                currentCoroutineContext().ensureActive()
                onProgress(i, total)

                val page = withContext(Dispatchers.IO) { source.renderPage(i) }
                if (page == null) {
                    failed++
                    continue
                }

                // Never recycle [page]: ImagePageSource hands out the review's
                // own bitmap. Only the composite below is ours to recycle.
                val composed = try {
                    val boxes = boxesFor(page, cachedScenes[i], bias)
                    if (boxes.first.isEmpty()) untranslated++
                    withContext(Dispatchers.Default) {
                        PageTypesetter.compose(page, boxes.first, boxes.second.first, boxes.second.second)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // One bad page must not sink the document: keep the
                    // original page so numbering stays intact.
                    Log.w(TAG, "page $i left untranslated: ${e.message}", e)
                    untranslated++
                    withContext(Dispatchers.Default) {
                        PageTypesetter.compose(page, emptyList(), page.width, page.height)
                    }
                }

                try {
                    val jpeg = withContext(Dispatchers.Default) {
                        ByteArrayOutputStream(256 * 1024).also {
                            composed.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it)
                        }.toByteArray()
                    }
                    withContext(Dispatchers.IO) {
                        if (pdf != null) {
                            pdf.addPage(jpeg, composed.width, composed.height)
                        } else if (zip != null) {
                            zip.putNextEntry(ZipEntry(String.format(Locale.US, "%04d.jpg", written + 1)))
                            zip.write(jpeg)
                            zip.closeEntry()
                        }
                    }
                    written++
                } finally {
                    composed.recycle()
                }
            }
            onProgress(total, total)
            withContext(Dispatchers.IO) {
                pdf?.finish()
                zip?.finish()
            }
        } finally {
            // The caller's `use {}` closes [out]; flush what we buffered.
            runCatching { zip?.flush() }
        }
        return Result(written, untranslated, failed)
    }

    // ── Boxes ───────────────────────────────────────────────────────────

    private suspend fun boxesFor(
        page: Bitmap,
        cached: ImageImportSession.CachedScene?,
        documentLayoutBias: Boolean,
    ): Boxes {
        // The saved document is lower case regardless of where the text came
        // from (a review-cached scene or a fresh translation below).
        val targetLang = prefs.targetLang
        if (cached != null) {
            // Same recipe as ImageImportSession.showTranslationBoxes.
            val groups = cached.gatedOcr.groups.filter { it.text.isNotBlank() }
            val boxes = SnapshotCore.buildPlaceholderBoxes(groups, cached.groupColors)
                .mapIndexed { idx, ph ->
                    ph.copy(
                        translatedText = TranslationCase.lower(
                            cached.perGroup.getOrNull(idx)?.text.orEmpty(), targetLang,
                        ),
                    )
                }
                .filter { it.translatedText.isNotBlank() }
            return Pair(boxes, Pair(cached.auW, cached.auH))
        }

        val srcId = prefs.sourceLangId
        val w = page.width
        val h = page.height
        val ocr = OcrManager.instance.recognise(
            page,
            srcId,
            screenshotWidth = w,
            regionPreFilter = SnapshotCore.regionPreFilter(
                dropEdgeClipped = false, clipTo = null,
                clipFrameW = w, clipFrameH = h, tag = TAG,
            ),
            scope = OcrTokenScope.IMPORT,
            documentLayoutBias = documentLayoutBias,
        ) ?: return Pair(emptyList(), Pair(w, h))

        val translating = SourceLanguageProfiles[srcId].translationCode != prefs.targetLang
        // Same bubble-line merge as the review ([ParagraphMerge]), so the
        // saved pages match what the screen shows and boxes don't overlap.
        val groups = ParagraphMerge.merge(
            SnapshotCore
                .usableGroups(ocr, w, h, translating, skipEdgeGate = true, tag = TAG)
                .filter { it.text.isNotBlank() },
        )
        if (groups.isEmpty()) return Pair(emptyList(), Pair(w, h))

        val colors = SnapshotCore.sampleGroupColors(page, groups.map { it.bounds })
        val perGroup = translator.translateDetailed(groups.map { it.text })
        val boxes = SnapshotCore.buildPlaceholderBoxes(groups, colors)
            .mapIndexed { idx, ph ->
                ph.copy(
                    translatedText = TranslationCase.lower(
                        perGroup.getOrNull(idx)?.text.orEmpty(), targetLang,
                    ),
                )
            }
            .filter { it.translatedText.isNotBlank() }
        return Pair(boxes, Pair(w, h))
    }

    private companion object {
        const val JPEG_QUALITY = 90
    }
}

/**
 * Minimal streaming PDF writer: one JPEG per page, no PDF library and no
 * page held in memory (android.graphics.pdf.PdfDocument keeps every page's
 * recorded canvas — and so every bitmap — alive until the very end, which
 * runs out of memory on long documents).
 *
 * Pages are sized at 150 dpi (pixels → points), so a typical manga page
 * opens at a sensible physical size.
 */
internal class JpegPdfWriter(private val out: OutputStream) {
    private var pos = 0L
    private val offsets = HashMap<Int, Long>()
    private val pageObjects = ArrayList<Int>()
    private var nextObj = 3 // 1 = catalog, 2 = page tree (both written in finish())

    init {
        // The binary comment marks the file as binary for transfer tools.
        put("%PDF-1.4\n".toByteArray(Charsets.ISO_8859_1))
        put(byteArrayOf('%'.code.toByte(), 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), '\n'.code.toByte()))
    }

    fun addPage(jpeg: ByteArray, widthPx: Int, heightPx: Int) {
        val wPt = widthPx * 72f / DPI
        val hPt = heightPx * 72f / DPI
        val image = nextObj++
        val content = nextObj++
        val page = nextObj++

        beginObject(image)
        putText(
            "<< /Type /XObject /Subtype /Image /Width $widthPx /Height $heightPx " +
                "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode " +
                "/Length ${jpeg.size} >>\nstream\n",
        )
        put(jpeg)
        putText("\nendstream\nendobj\n")

        val draw = String.format(Locale.US, "q %.2f 0 0 %.2f 0 0 cm /Im0 Do Q", wPt, hPt)
        beginObject(content)
        putText("<< /Length ${draw.length} >>\nstream\n$draw\nendstream\nendobj\n")

        beginObject(page)
        putText(
            String.format(
                Locale.US,
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 %.2f %.2f] " +
                    "/Resources << /XObject << /Im0 %d 0 R >> >> /Contents %d 0 R >>\nendobj\n",
                wPt, hPt, image, content,
            ),
        )
        pageObjects.add(page)
    }

    fun finish() {
        beginObject(1)
        putText("<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
        beginObject(2)
        putText(
            "<< /Type /Pages /Count ${pageObjects.size} /Kids [" +
                pageObjects.joinToString(" ") { "$it 0 R" } + "] >>\nendobj\n",
        )
        val xref = pos
        putText("xref\n0 $nextObj\n")
        putText("0000000000 65535 f \n")
        for (n in 1 until nextObj) {
            putText(String.format(Locale.US, "%010d 00000 n \n", offsets.getValue(n)))
        }
        putText("trailer\n<< /Size $nextObj /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        out.flush()
    }

    private fun beginObject(n: Int) {
        offsets[n] = pos
        putText("$n 0 obj\n")
    }

    private fun putText(s: String) = put(s.toByteArray(Charsets.ISO_8859_1))

    private fun put(b: ByteArray) {
        out.write(b)
        pos += b.size
    }

    private companion object {
        const val DPI = 150f
    }
}
