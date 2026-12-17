package com.playtranslate.imageimport

import com.playtranslate.imageimport.ExportFileName.Container
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The exported file keeps the original name, gains `_<target language>`,
 * and carries an extension that matches what is really written.
 */
class ExportFileNameTest {

    private fun name(original: String?, lang: String, c: Container) =
        ExportFileName.build(original, lang, c, fallbackStem = "PlayTranslate-20261215-1845")

    // ── The three required examples ─────────────────────────────────────

    @Test fun cbzKeepsItsName() {
        assertEquals("naruto_pt.cbz", name("naruto.cbz", "pt", Container.ARCHIVE))
    }

    @Test fun pdfKeepsItsName() {
        assertEquals("one-piece_en.pdf", name("one-piece.pdf", "en", Container.PDF))
    }

    @Test fun zipStaysZipWhenExportedAsArchive() {
        // A CBZ is a ZIP: .zip is an honest extension for it.
        assertEquals("bleach_es.zip", name("bleach.zip", "es", Container.ARCHIVE))
    }

    // ── The name is kept INTEGRALLY ─────────────────────────────────────

    @Test fun dotsSpacesAccentsAndCaseSurvive() {
        assertEquals("One.Piece v2 (Cap. 1)_pt.cbz", name("One.Piece v2 (Cap. 1).cbz", "pt", Container.ARCHIVE))
        assertEquals("Atenção Mangá_en.pdf", name("Atenção Mangá.pdf", "en", Container.PDF))
    }

    @Test fun extensionCaseIsPreserved() {
        assertEquals("SCAN_pt.PDF", name("SCAN.PDF", "pt", Container.PDF))
        assertEquals("vol1_pt.CBZ", name("vol1.CBZ", "pt", Container.ARCHIVE))
    }

    @Test fun anExistingLanguageSuffixIsNotSecondGuessed() {
        assertEquals("naruto_pt_pt.cbz", name("naruto_pt.cbz", "pt", Container.ARCHIVE))
    }

    // ── Extension follows the REAL output format ────────────────────────

    @Test fun incompatibleExtensionTakesTheOutputFormats() {
        // A pdf exported as CBZ must not stay ".pdf" (it would be a ZIP).
        assertEquals("one-piece_pt.cbz", name("one-piece.pdf", "pt", Container.ARCHIVE))
        // A cbz/zip exported as PDF must not stay ".cbz".
        assertEquals("naruto_pt.pdf", name("naruto.cbz", "pt", Container.PDF))
        assertEquals("bleach_pt.pdf", name("bleach.zip", "pt", Container.PDF))
        // An image page exported as either.
        assertEquals("foto_pt.pdf", name("foto.jpg", "pt", Container.PDF))
        assertEquals("foto_pt.cbz", name("foto.png", "pt", Container.ARCHIVE))
    }

    @Test fun noExtensionGetsTheFormatsOwn() {
        assertEquals("scan_pt.pdf", name("scan", "pt", Container.PDF))
        assertEquals("scan_pt.cbz", name("scan", "pt", Container.ARCHIVE))
        // A trailing dot is not an extension; the name is kept as typed.
        assertEquals("name._pt.cbz", name("name.", "pt", Container.ARCHIVE))
    }

    // ── Language suffix ─────────────────────────────────────────────────

    @Test fun suffixIsLowerCaseLettersOnly() {
        assertEquals("a_pt.pdf", name("a.pdf", "PT", Container.PDF))
        assertEquals("a_zh.pdf", name("a.pdf", "zh", Container.PDF))
        assertEquals("a_ptbr.pdf", name("a.pdf", "pt-BR", Container.PDF))
        assertEquals("a_und.pdf", name("a.pdf", "", Container.PDF))
    }

    // ── No original name → the dated fallback, still suffixed ───────────

    @Test fun fallbackStemWhenThereIsNoName() {
        assertEquals("PlayTranslate-20261215-1845_pt.pdf", name(null, "pt", Container.PDF))
        assertEquals("PlayTranslate-20261215-1845_en.cbz", name("   ", "en", Container.ARCHIVE))
    }

    @Test fun pathPartsAreDropped() {
        assertEquals("naruto_pt.cbz", name("a/b/naruto.cbz", "pt", Container.ARCHIVE))
        assertEquals("naruto_pt.cbz", name("C:\\x\\naruto.cbz", "pt", Container.ARCHIVE))
    }

    // ── Compatibility: the saved file reads back as the same kind ───────

    @Test fun exportedNamesReRouteToTheirFormatInTheImporter() {
        assertEquals(SourceKind.PDF, classifySource(null, name("one-piece.pdf", "en", Container.PDF)))
        assertEquals(SourceKind.ARCHIVE, classifySource(null, name("naruto.cbz", "pt", Container.ARCHIVE)))
        assertEquals(SourceKind.ARCHIVE, classifySource(null, name("bleach.zip", "es", Container.ARCHIVE)))
        assertEquals(SourceKind.ARCHIVE, classifySource(null, name("one-piece.pdf", "pt", Container.ARCHIVE)))
        assertEquals(SourceKind.PDF, classifySource(null, name("naruto.cbz", "pt", Container.PDF)))
    }
}
