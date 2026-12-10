package plantuml.boundary

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * PLT-OUT-3 — deterministic source-language residue detector.
 *
 * No LLM, no I/O: the detector only reads the translated text and the language
 * pair. The bias is deliberate (see `.agents/CADRAGE_PLT_OUT_3_SHIELD_LANGUE.adoc`):
 * a false positive preserves the source, a false negative would publish a label
 * silently left in French.
 */
class SourceLanguageResidueTest {
    private fun detected(
        text: String,
        source: String = "fr",
        target: String = "en",
    ): Boolean = SourceLanguageResidue.detect(text, source, target).detected

    @Test
    fun `a French label left untouched is detected`() {
        assertTrue(detected("Utilisateur"))
    }

    @Test
    fun `a short French label with a diacritic is detected`() {
        assertTrue(detected("Rédiger"))
    }

    @Test
    fun `a French sentence with stopwords is detected`() {
        assertTrue(detected("Le fichier est prêt pour vous"))
    }

    @Test
    fun `a French activity left in the target text is detected`() {
        assertTrue(detected("Créer le fichier"))
    }

    @Test
    fun `an English translation is not detected`() {
        assertFalse(detected("The file is ready for you"))
    }

    @Test
    fun `a short English label is not detected`() {
        assertFalse(detected("User"))
    }

    @Test
    fun `a French-only noun without a diacritic is detected`() {
        assertTrue(detected("Connexion"))
    }

    @Test
    fun `an ambiguous shared word is not detected`() {
        assertFalse(detected("Service"))
    }

    @Test
    fun `the English word comment does not trigger the detector`() {
        assertFalse(detected("Add a comment to the file"))
    }

    @Test
    fun `the pour function word is a strong French marker (site alignment)`() {
        // S-094 — cccp.education's DiagramFrenchResidue already treats `pour` as a
        // strong French word; the gate now aligns so a label left with a single
        // `pour` is a residue and the bounded retry cleans it. The English verb is
        // rare in a French-sourced diagram label; bias is to preserve, never a
        // false TRANSLATED.
        assertTrue(detected("Pour the water"))
    }

    @Test
    fun `shield placeholders are ignored by the detector`() {
        assertFalse(detected("The __PLT0__ is used"))
        assertTrue(detected("Le __PLT0__ est utilisé"))
    }

    @Test
    fun `a Vietnamese translation sharing French diacritics is not a residue`() {
        // PLT-OUT-5 — `ô`/`é` are native Vietnamese characters; flagging them
        // rejected every correct translation and preserved the French block
        // (measured on cccp.education vi/0122 block 92).
        assertFalse(
            detected(
                "Tỷ lệ chi phí/hiệu quả — đội xe của tôi so với thị trường (tháng 5 năm 2026)",
                target = "vi",
            ),
        )
    }

    @Test
    fun `Spanish, Italian, Portuguese and German translations are not residues`() {
        assertFalse(detected("Configuración del sistema", target = "es"))
        assertFalse(detected("Configurazione del sistema", target = "it"))
        assertFalse(detected("Configuração do sistema", target = "pt"))
        assertFalse(detected("Datei löschen", target = "de"))
    }

    @Test
    fun `a French-only diacritic remains evidence for a Vietnamese target`() {
        // `ç` is not a Vietnamese character: a French word kept in a Vietnamese
        // translation is still a residue.
        assertTrue(detected("Reçu", target = "vi"))
    }

    @Test
    fun `a French verb stays a residue for a Vietnamese target`() {
        assertTrue(detected("Créer", target = "vi"))
        assertTrue(detected("Le fichier est prêt", target = "vi"))
    }

    @Test
    fun `an English target still flags a French diacritic`() {
        assertTrue(detected("Rédiger", target = "en"))
    }

    @Test
    fun `a source language without a profile is never flagged`() {
        assertFalse(detected("Créer le fichier", source = "en", target = "fr"))
        assertFalse(detected("Créer le fichier", source = "es", target = "en"))
    }

    @Test
    fun `a French target is never flagged`() {
        assertFalse(detected("Créer le fichier", source = "fr", target = "fr"))
    }

    @Test
    fun `regional language tags are normalized`() {
        assertTrue(detected("Utilisateur", source = "fr-FR", target = "en-US"))
        assertFalse(detected("User", source = "fr-FR", target = "en-US"))
    }

    @Test
    fun `the evidence names the matched marker deterministically`() {
        val residue = SourceLanguageResidue.detect("Utilisateur", "fr", "en")
        assertEquals(listOf("word:utilisateur"), residue.evidence)
    }

    @Test
    fun `a non-detected text exposes no evidence`() {
        assertTrue(SourceLanguageResidue.detect("User", "fr", "en").evidence.isEmpty())
    }

    @Test
    fun `blank text is never a residue`() {
        assertFalse(detected("   "))
    }
}
