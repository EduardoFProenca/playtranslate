package com.playtranslate.imageimport

import java.util.Locale

/**
 * Names the file written by "Translate and save": the original file name,
 * untouched, plus `_<target language>` before the extension
 * (`naruto.cbz` → `naruto_pt.cbz`, `one-piece.pdf` → `one-piece_en.pdf`,
 * `bleach.zip` → `bleach_es.zip`).
 *
 * The extension follows the format actually written: an original extension
 * the container can honestly carry is kept exactly as it was (`.zip` stays
 * `.zip`, since a CBZ is a ZIP); any other (a `.jpg` exported as PDF) gets
 * the container's own, so the name never lies about the bytes.
 *
 * Pure — JVM-tested, no Android types.
 */
object ExportFileName {

    /** What is written, as far as the file name is concerned. */
    enum class Container(val defaultExt: String, val keeps: Set<String>) {
        PDF("pdf", setOf("pdf")),
        /** CBZ output is a ZIP of JPEGs: `.cbz` and `.zip` are both honest. */
        ARCHIVE("cbz", setOf("cbz", "zip")),
    }

    /**
     * @param originalName the opened document's display name, or null when
     *   there is none to keep (pasted image, several images, a restore).
     * @param targetLang the translation target code (`pt`, `en`, `es`, …).
     * @param fallbackStem the stem used when [originalName] is null or blank.
     */
    fun build(
        originalName: String?,
        targetLang: String,
        container: Container,
        fallbackStem: String,
    ): String {
        // A display name is a name, not a path; drop any directory part.
        val name = originalName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            .orEmpty()

        val stem: String
        val ext: String?
        val dot = name.lastIndexOf('.')
        if (name.isEmpty()) {
            stem = fallbackStem
            ext = null
        } else if (dot > 0 && dot < name.length - 1) {
            stem = name.substring(0, dot)
            ext = name.substring(dot + 1)
        } else {
            // No extension ("scan", ".hidden", "name.").
            stem = name
            ext = null
        }

        val outExt = if (ext != null && ext.lowercase(Locale.ROOT) in container.keeps) {
            ext // preserved exactly as the original wrote it
        } else {
            container.defaultExt
        }
        return "${stem}_${langSuffix(targetLang)}.$outExt"
    }

    /** The language code as a file-name-safe, lowercase suffix. */
    fun langSuffix(targetLang: String): String =
        targetLang.filter { it.isLetterOrDigit() }.lowercase(Locale.ROOT).ifEmpty { "und" }
}
