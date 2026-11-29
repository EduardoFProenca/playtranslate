package com.playtranslate.imageimport

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.playtranslate.language.TextOrientation
import com.playtranslate.ui.TextBox
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Paints translated text onto a page for the saved PDF / CBZ ("typesetting").
 *
 * The on-screen overlay is built for a live view, not for a page you read
 * later, so the saved file uses its own look:
 *  - bold condensed letters with a contrasting OUTLINE (white around black
 *    text and vice versa), the usual comic lettering: readable on a white
 *    bubble and still readable where it spills onto artwork;
 *  - a patch that covers the ORIGINAL text, coloured like the bubble
 *    (the brighter pixels of the area, not the average that the dark
 *    letters drag to grey);
 *  - text that may grow past the original bubble when the translation is
 *    longer, but within a limit so it never takes over the page;
 *  - low-resolution pages are enlarged so the letters are drawn crisp.
 */
internal object PageTypesetter {

    /** Pages narrower than this are enlarged up to [MAX_UPSCALE]x. */
    private const val TARGET_WIDTH_PX = 1400f
    private const val MAX_UPSCALE = 2f
    private const val MAX_OUTPUT_PIXELS = 40_000_000.0

    /** Largest letter size, relative to the original line height. */
    private const val MAX_SIZE_VS_SOURCE = 1.05f
    /** Letter size bounds, relative to the page width. */
    private const val MIN_SIZE_OF_WIDTH = 0.010f
    private const val FLOOR_SIZE_OF_WIDTH = 0.012f
    private const val CEIL_SIZE_OF_WIDTH = 0.05f
    /** How far a block may spread beyond its bubble. */
    private val WIDTH_STEPS = floatArrayOf(1f, 1.2f, 1.4f, 1.65f)
    /** Phase 1: (nearly) the bubble's own width. */
    private val TIGHT_WIDTH_STEPS = floatArrayOf(1f, 1.1f)
    private const val TIGHT_MIN_SIZE_RATIO = 0.78f
    private const val TIGHT_HEIGHT_VS_BUBBLE = 1.1f
    private const val MAX_BLOCK_WIDTH_OF_PAGE = 0.9f
    private const val MAX_BLOCK_HEIGHT_OF_PAGE = 0.30f
    private const val MAX_HEIGHT_VS_BUBBLE = 1.7f
    private const val SHRINK_STEP = 0.93f
    private const val OUTLINE_OF_SIZE = 0.2f

    private val typeface: Typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)

    /** [boxes] are in the AU space of [auW]×[auH] (the page's own pixels).
     *  Returns a NEW opaque bitmap; [page] is left untouched. */
    fun compose(page: Bitmap, boxes: List<TextBox>, auW: Int, auH: Int): Bitmap {
        val scale = outputScale(page.width, page.height)
        val outW = (page.width * scale).roundToInt()
        val outH = (page.height * scale).roundToInt()
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE) // JPEG has no alpha
        canvas.drawBitmap(page, null, Rect(0, 0, outW, outH), Paint(Paint.FILTER_BITMAP_FLAG))
        if (boxes.isEmpty() || auW <= 0 || auH <= 0) return out

        val kx = outW / auW.toFloat()
        val ky = outH / auH.toFloat()
        for (box in boxes) drawBox(canvas, page, box, auW, auH, kx, ky, outW, outH)
        return out
    }

    private fun outputScale(w: Int, h: Int): Float {
        var s = (TARGET_WIDTH_PX / w.toFloat()).coerceIn(1f, MAX_UPSCALE)
        val px = w.toDouble() * h
        if (px * s * s > MAX_OUTPUT_PIXELS) s = max(1f, sqrt(MAX_OUTPUT_PIXELS / px).toFloat())
        return s
    }

    private fun drawBox(
        canvas: Canvas, page: Bitmap, box: TextBox,
        auW: Int, auH: Int, kx: Float, ky: Float, pageW: Int, pageH: Int,
    ) {
        val text = box.translatedText.trim()
        if (text.isEmpty()) return
        val b = RectF(box.bounds.left * kx, box.bounds.top * ky, box.bounds.right * kx, box.bounds.bottom * ky)
        if (b.width() < 2f || b.height() < 2f) return

        val vertical = box.orientation != TextOrientation.HORIZONTAL
        val lines = max(1, box.lineCount)
        // ≈ the size of the original letters: a line's pitch (a column's
        // width, for vertical text).
        val glyph = if (vertical) b.width() / lines else b.height() / lines

        // 1. Cover the original text.
        val bg = coverColor(page, box.bounds, auW, auH)
        val pad = max(2f, glyph * 0.2f)
        val cover = RectF(b).apply { inset(-pad, -pad) }
        canvas.drawRect(cover, Paint().apply { color = bg })

        // 2. Letters contrast with the patch; the outline is the opposite.
        val dark = luminance(bg) < 0.5f
        val fillColor = if (dark) Color.WHITE else Color.BLACK
        val outlineColor = if (dark) Color.BLACK else Color.WHITE

        // 3. Block size. A vertical (tall, narrow) source gets a wider block
        // of about the same area, since the text is laid out horizontally.
        val area = b.width() * b.height()
        val baseW = if (vertical) max(b.width(), min(sqrt(area * 1.5f), pageW * 0.5f)) else b.width()
        val baseH = if (vertical) max(glyph * 2f, area / baseW) else b.height()
        val fitted = fit(text, baseW, baseH, glyph, pageW, pageH, fillColor, outlineColor)

        // 4. Centre on the original, kept inside the page.
        val cx = b.centerX()
        val cy = b.centerY()
        val left = (cx - fitted.width / 2f).coerceIn(0f, max(0f, pageW - fitted.width.toFloat()))
        val top = (cy - fitted.fill.height / 2f).coerceIn(0f, max(0f, pageH - fitted.fill.height.toFloat()))
        canvas.save()
        canvas.translate(left, top)
        fitted.outline.draw(canvas)
        fitted.fill.draw(canvas)
        canvas.restore()
    }

    private class Fitted(val fill: StaticLayout, val outline: StaticLayout, val width: Int)

    /** Picks letters and block width for [text].
     *  Phase 1 prefers staying inside the bubble: letters may shrink to
     *  [TIGHT_MIN_SIZE_RATIO] of the biggest size before the block is widened.
     *  Phase 2 lets the block spread past the bubble (see [WIDTH_STEPS]),
     *  still capped, with letters shrinking down to the floor.
     *  No word is ever broken across lines. */
    private fun fit(
        text: String, baseW: Float, baseH: Float, glyph: Float,
        pageW: Int, pageH: Int, fillColor: Int, outlineColor: Int,
    ): Fitted {
        val maxSize = (glyph * MAX_SIZE_VS_SOURCE)
            .coerceIn(pageW * FLOOR_SIZE_OF_WIDTH, pageW * CEIL_SIZE_OF_WIDTH)
        val minSize = pageW * MIN_SIZE_OF_WIDTH
        val maxW = pageW * MAX_BLOCK_WIDTH_OF_PAGE
        val heightCap = max(
            min(max(baseH * MAX_HEIGHT_VS_BUBBLE, glyph * 3f), pageH * MAX_BLOCK_HEIGHT_OF_PAGE),
            baseH,
        )
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }

        fun search(from: Float, to: Float, steps: FloatArray, cap: Float): Fitted? {
            var size = from
            while (true) {
                val fillPaint = paintFor(size, fillColor, outlineColor, outline = false)
                val longestWord = words.maxOfOrNull { fillPaint.measureText(it) } ?: 0f
                for (rel in steps) {
                    val w = min(baseW * rel, maxW).toInt().coerceAtLeast(1)
                    if (longestWord > w) continue
                    val layout = layoutOf(text, fillPaint, w)
                    if (layout.height <= cap) {
                        return Fitted(layout, layoutOf(text, paintFor(size, fillColor, outlineColor, true), w), w)
                    }
                }
                if (size <= to) return null
                size = max(to, size * SHRINK_STEP)
            }
        }

        val tightFloor = max(minSize, maxSize * TIGHT_MIN_SIZE_RATIO)
        search(maxSize, tightFloor, TIGHT_WIDTH_STEPS, baseH * TIGHT_HEIGHT_VS_BUBBLE)?.let { return it }
        search(maxSize, minSize, WIDTH_STEPS, heightCap)?.let { return it }

        // Nothing fit the allowed spread: smallest letters, widest block.
        val w = min(baseW * WIDTH_STEPS.last(), maxW).toInt().coerceAtLeast(1)
        return Fitted(
            layoutOf(text, paintFor(minSize, fillColor, outlineColor, false), w),
            layoutOf(text, paintFor(minSize, fillColor, outlineColor, true), w),
            w,
        )
    }

    private fun paintFor(size: Float, fillColor: Int, outlineColor: Int, outline: Boolean) =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = this@PageTypesetter.typeface
            textSize = size
            if (outline) {
                style = Paint.Style.STROKE
                strokeWidth = size * OUTLINE_OF_SIZE
                strokeJoin = Paint.Join.ROUND
                color = outlineColor
            } else {
                style = Paint.Style.FILL
                color = fillColor
            }
        }

    private fun layoutOf(text: String, paint: TextPaint, width: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .build()

    /** The patch colour: sampled across the box, taking the BRIGHT end for a
     *  light bubble (the average is dragged grey by the dark letters) and the
     *  dark end for a dark one. Always opaque. */
    private fun coverColor(page: Bitmap, r: Rect, auW: Int, auH: Int): Int {
        val sx = page.width / auW.toFloat()
        val sy = page.height / auH.toFloat()
        val l = (r.left * sx).toInt().coerceIn(0, page.width - 1)
        val t = (r.top * sy).toInt().coerceIn(0, page.height - 1)
        val rr = (r.right * sx).toInt().coerceIn(l, page.width - 1)
        val bb = (r.bottom * sy).toInt().coerceIn(t, page.height - 1)

        val samples = ArrayList<Int>(GRID * GRID)
        for (iy in 0 until GRID) {
            val y = t + ((bb - t) * (iy + 0.5f) / GRID).toInt()
            for (ix in 0 until GRID) {
                val x = l + ((rr - l) * (ix + 0.5f) / GRID).toInt()
                samples.add(page.getPixel(x.coerceIn(0, page.width - 1), y.coerceIn(0, page.height - 1)))
            }
        }
        val byLuma = samples.sortedBy { luminance(it) }
        val mean = byLuma.map { luminance(it) }.average().toFloat()
        val pick = if (mean >= 0.5f) byLuma[(byLuma.size * 0.8f).toInt().coerceAtMost(byLuma.size - 1)]
        else byLuma[(byLuma.size * 0.2f).toInt()]
        return pick or 0xFF000000.toInt()
    }

    private const val GRID = 20

    private fun luminance(color: Int): Float =
        (0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color)) / 255f
}
