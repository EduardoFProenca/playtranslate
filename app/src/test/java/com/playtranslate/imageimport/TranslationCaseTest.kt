package com.playtranslate.imageimport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Translated text is lower case whatever the source's capitalisation —
 * the rule the import review and the PDF / CBZ export both apply.
 */
class TranslationCaseTest {

    private val samples = listOf(
        "HELLO WORLD",
        "Hello World",
        "hello world",
        "hElLo WoRlD",
        "OLÁ, MUNDO! AÇÃO",
        "Straße ÀÉÎÕÜ",
        "ǅ ǈ ǋ", // title-case digraphs are neither upper nor lower
        "ÇA VA? NON-ÉCRIT 123 ABC",
        "ΟΔΥΣΣΕΥΣ", // Greek: final sigma
        "ПРИВЕТ МИР",
    )

    @Test fun noUppercaseSurvivesForAnyTarget() {
        for (lang in listOf("pt", "en", "es", "fr", "de", "tr", "el", "ru", "zh", "ja", "")) {
            for (s in samples) {
                val out = TranslationCase.lower(s, lang)
                assertTrue("[$lang] '$s' -> '$out'", out.none { it.isUpperCase() || it.isTitleCase() })
            }
        }
    }

    @Test fun independentOfTheSourceCapitalisation() {
        val expected = "olá, mundo!"
        for (s in listOf("OLÁ, MUNDO!", "Olá, Mundo!", "olá, mundo!", "oLÁ, mUNDO!")) {
            assertEquals(expected, TranslationCase.lower(s, "pt"))
        }
    }

    @Test fun idempotent() {
        for (s in samples) {
            val once = TranslationCase.lower(s, "pt")
            assertEquals(once, TranslationCase.lower(once, "pt"))
        }
    }

    @Test fun targetLanguageLocaleIsHonoured() {
        // Turkish dotted/dotless i: a root-locale lower-case would be wrong.
        assertEquals("ısı", TranslationCase.lower("ISI", "tr"))
        assertEquals("isi", TranslationCase.lower("ISI", "en"))
        assertEquals("i", TranslationCase.lower("İ", "tr"))
    }

    @Test fun regionalTagsAndGarbageDoNotThrow() {
        assertEquals("abc", TranslationCase.lower("ABC", "pt-BR"))
        assertEquals("abc", TranslationCase.lower("ABC", "pt_BR"))
        assertEquals("abc", TranslationCase.lower("ABC", "not a language"))
        assertEquals("abc", TranslationCase.lower("ABC", ""))
    }

    @Test fun emptyAndNonLetterTextAreUntouched() {
        assertEquals("", TranslationCase.lower("", "pt"))
        assertEquals("123 !?…", TranslationCase.lower("123 !?…", "pt"))
        assertEquals("a\n\nb", TranslationCase.lower("A\n\nB", "pt")) // panel text joins groups with blank lines
    }
}
