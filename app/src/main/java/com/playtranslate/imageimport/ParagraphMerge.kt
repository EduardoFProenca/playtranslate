package com.playtranslate.imageimport

import android.graphics.Rect
import com.playtranslate.OcrManager
import com.playtranslate.language.TextAlignment
import com.playtranslate.language.TextOrientation
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Joins OCR groups that are really ONE paragraph read as several: the lines
 * of a centred speech bubble, which the recognizer often hands back as one
 * group per line.
 *
 * Why it matters: each group gets its own translation box. A bubble split
 * into N one-line groups is translated N times as sentence FRAGMENTS (poor
 * translations), and the N boxes — each sized for one source line, but
 * holding longer target text — overlap each other, so the translation
 * ends up drawn on top of itself. One merged group means one translation
 * of the whole sentence in one box sized to the bubble.
 *
 * Deliberately conservative: only horizontal, unslanted groups STACKED
 * with their centres aligned (centred bubble text) are merged. Left-aligned
 * lists and menus have different widths/centres and stay separate.
 */
internal object ParagraphMerge {
    private const val MAX_GROUPS_PER_PARAGRAPH = 12
    private const val MAX_SLANT_DEG = 2f
    private const val MAX_LINE_HEIGHT_RATIO = 1.6f
    private const val MAX_GAP_IN_LINE_HEIGHTS = 0.7f
    private const val MAX_OVERLAP_IN_LINE_HEIGHTS = 0.6f
    private const val CENTRE_TOLERANCE_OF_WIDTH = 0.07f
    private const val CENTRE_TOLERANCE_IN_LINE_HEIGHTS = 0.6f
    private const val MIN_HORIZONTAL_OVERLAP = 0.5f

    fun merge(groups: List<OcrManager.OcrGroup>): List<OcrManager.OcrGroup> {
        val n = groups.size
        if (n < 2) return groups

        val parent = IntArray(n) { it }
        val size = IntArray(n) { 1 }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var c = x
            while (parent[c] != r) {
                val next = parent[c]
                parent[c] = r
                c = next
            }
            return r
        }

        var anyMerged = false
        for (i in 0 until n) {
            for (j in i + 1 until n) {
                if (!stacked(groups[i], groups[j])) continue
                val ri = find(i)
                val rj = find(j)
                if (ri == rj) continue
                if (size[ri] + size[rj] > MAX_GROUPS_PER_PARAGRAPH) continue
                parent[rj] = ri
                size[ri] += size[rj]
                anyMerged = true
            }
        }
        if (!anyMerged) return groups

        // Clusters keep the reading order of their first member.
        val clusters = LinkedHashMap<Int, MutableList<Int>>()
        for (i in 0 until n) clusters.getOrPut(find(i)) { mutableListOf() }.add(i)
        return clusters.values.map { members ->
            if (members.size == 1) groups[members[0]]
            else join(members.map { groups[it] })
        }
    }

    /** True when [a] and [b] are consecutive lines of one centred paragraph
     *  (in either order). Symmetric. */
    internal fun stacked(a: OcrManager.OcrGroup, b: OcrManager.OcrGroup): Boolean {
        if (a.orientation != TextOrientation.HORIZONTAL || b.orientation != TextOrientation.HORIZONTAL) return false
        if (abs(a.angleDeg) > MAX_SLANT_DEG || abs(b.angleDeg) > MAX_SLANT_DEG) return false
        if (a.text.isBlank() || b.text.isBlank()) return false

        val upper = if (a.bounds.top <= b.bounds.top) a else b
        val lower = if (upper === a) b else a

        val ha = lineHeight(a).toFloat()
        val hb = lineHeight(b).toFloat()
        if (ha <= 0f || hb <= 0f) return false
        val h = min(ha, hb)
        if (max(ha, hb) / h > MAX_LINE_HEIGHT_RATIO) return false

        // Vertical: consecutive lines, touching or a short gap apart.
        val gap = (lower.bounds.top - upper.bounds.bottom).toFloat()
        if (gap > MAX_GAP_IN_LINE_HEIGHTS * h) return false
        if (gap < -MAX_OVERLAP_IN_LINE_HEIGHTS * h) return false

        // Horizontal: really stacked (not just diagonal neighbours)...
        val wa = a.bounds.width().toFloat()
        val wb = b.bounds.width().toFloat()
        val overlap = (min(a.bounds.right, b.bounds.right) - max(a.bounds.left, b.bounds.left)).toFloat()
        if (overlap < MIN_HORIZONTAL_OVERLAP * min(wa, wb)) return false

        // ...and centred on the same axis (the bubble signature).
        val tolerance = max(CENTRE_TOLERANCE_OF_WIDTH * max(wa, wb), CENTRE_TOLERANCE_IN_LINE_HEIGHTS * h)
        return abs(a.bounds.exactCenterX() - b.bounds.exactCenterX()) <= tolerance
    }

    private fun lineHeight(g: OcrManager.OcrGroup): Int {
        val heights = g.lines.map { it.bounds.height() }.filter { it > 0 }.sorted()
        return if (heights.isEmpty()) g.bounds.height() / max(1, g.lines.size) else heights[heights.size / 2]
    }

    private fun join(parts: List<OcrManager.OcrGroup>): OcrManager.OcrGroup {
        val ordered = parts.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
        val text = StringBuilder()
        for (g in ordered) {
            val t = g.text.trim()
            if (t.isEmpty()) continue
            if (text.isNotEmpty() && needsSpace(text.last(), t.first())) text.append(' ')
            text.append(t)
        }
        val bounds = Rect(ordered[0].bounds)
        val drawBounds = Rect(ordered[0].drawBounds)
        for (g in ordered.drop(1)) {
            bounds.union(g.bounds)
            drawBounds.union(g.drawBounds)
        }
        return OcrManager.OcrGroup(
            text = text.toString(),
            bounds = bounds,
            orientation = TextOrientation.HORIZONTAL,
            alignment = TextAlignment.CENTER,
            lines = ordered.flatMap { it.lines },
            drawBounds = drawBounds,
        )
    }

    /** Space between joined lines, except across scripts written without
     *  spaces (CJK, Thai…), where a space would corrupt the text. */
    private fun needsSpace(prev: Char, next: Char): Boolean = !(noSpaceScript(prev) || noSpaceScript(next))

    private fun noSpaceScript(c: Char): Boolean = when (Character.UnicodeScript.of(c.code)) {
        Character.UnicodeScript.HAN,
        Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.HANGUL,
        Character.UnicodeScript.THAI,
        Character.UnicodeScript.LAO,
        Character.UnicodeScript.KHMER,
        Character.UnicodeScript.MYANMAR,
        -> true
        else -> false
    }
}
