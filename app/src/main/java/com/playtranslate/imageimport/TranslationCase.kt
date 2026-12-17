package com.playtranslate.imageimport

import java.util.Locale

/**
 * The import tool's lower-case rule: every translated string it shows or
 * saves is lower case, whatever the capitalisation of the source text.
 *
 * Applied at the two seams of the import flow only — where
 * [ImageImportSession] receives translations, and where
 * [TranslatedDocumentExporter] builds the boxes it paints into the saved
 * PDF / CBZ — so the shared translator (camera, Process Text, live overlay)
 * keeps its behaviour.
 *
 * Lower-casing uses the TARGET language's locale, so languages with special
 * rules come out right (Turkish `I` → `ı`, `İ` → `i`). Idempotent.
 *
 * Pure — JVM-tested, no Android types.
 */
object TranslationCase {

    fun localeFor(targetLang: String): Locale {
        val locale = Locale.forLanguageTag(targetLang.replace('_', '-'))
        return if (locale.language.isEmpty()) Locale.ROOT else locale
    }

    fun lower(text: String, targetLang: String): String = text.lowercase(localeFor(targetLang))
}
