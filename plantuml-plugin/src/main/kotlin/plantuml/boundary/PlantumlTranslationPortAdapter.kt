package plantuml.boundary

import contracts.i18n.TranslationRequest
import contracts.i18n.TranslationResult
import contracts.i18n.TranslationService
import contracts.plantuml.PlantUmlClassifier
import contracts.plantuml.PlantUmlStrategy
import contracts.plantuml.PlantUmlSyntaxValidator
import contracts.plantuml.PlantUmlTranslationOutcome
import contracts.plantuml.PlantUmlTranslationPort
import contracts.plantuml.PlantUmlTranslationRequest
import contracts.plantuml.SyntaxValidationResult
import plantuml.repair.PlantumlLabelIntegrity
import plantuml.repair.PlantumlNoteExtractor

/**
 * Implementation of the N0 [PlantUmlTranslationPort] (EPIC PLT-DIAGRAM-OWNERSHIP
 * US-2/D3).
 *
 * The port is **provider-agnostic**: label text is translated through an N0
 * [TranslationService]. Two providers plug into the same port:
 *
 * - generated diagrams → [PlantumlTranslationServiceAdapter] (the rich
 *   boundary `TranslationResolver` + idiomatic glossary)
 * - article blocks → the article's LLM `TranslationService`
 *   (e.g. `PooledOllamaTranslationAdapter`), because article labels are
 *   arbitrary prose, not the fixed glossary vocabulary.
 *
 * A block classified [PlantUmlStrategy.PRESERVE] is returned verbatim; otherwise
 * its labels are translated and re-escaped (D5): a real newline returned by the
 * provider becomes `\n` — PlantUML requires the escape, not a raw line break
 * (this is the CHE-DIAGRAM `Syntax Error?` root cause).
 *
 * @param translator the N0 translation provider for label text
 * @param classifier the shared N0 block classifier
 * @param validator optional N0 syntax validator — when present, a translated
 *   block that no longer parses is **rejected** (the source block is preserved,
 *   D5/US-3): a translation must never produce an unrenderable diagram
 * @param maxTranslationAttempts bounded provider attempts per surface (PLT-OUT-3):
 *   a residue in the source language triggers one retry, then the source is
 *   preserved — never an unbounded loop, never a false `TRANSLATED`
 */
public class PlantumlTranslationPortAdapter(
    private val translator: TranslationService,
    private val classifier: PlantUmlClassifier = PlantUmlClassifier(),
    private val validator: PlantUmlSyntaxValidator? = null,
    private val termShield: PlantumlTermShield = PlantumlTermShield(),
    private val maxTranslationAttempts: Int = 2,
) : PlantUmlTranslationPort {
    init {
        require(maxTranslationAttempts >= 1) {
            "maxTranslationAttempts must be at least 1 (got $maxTranslationAttempts)"
        }
    }

    override fun translate(request: PlantUmlTranslationRequest): PlantUmlTranslationOutcome {
        val block = request.block
        val labels = block.labels()
        val notes = PlantumlNoteExtractor.occurrences(block.raw)
        val proseLabels = PlantumlProseLabelExtractor.occurrences(block.raw)
        val strategy = classifier.classify(block)
        // GBL-010 G-3 — notes are translatable prose that the N0 label classifier
        // does not see: a notes-bearing block must not be short-circuited as
        // PRESERVE (semantic identity only). PLT-TERM-PROTECTION adds the unquoted
        // prose labels (sequence messages, activities, state descriptions).
        if (strategy == PlantUmlStrategy.PRESERVE && notes.isEmpty() && proseLabels.isEmpty()) {
            return PlantUmlTranslationOutcome.Preserved("PRESERVE strategy — semantic identity only")
        }
        if (labels.isEmpty() && notes.isEmpty() && proseLabels.isEmpty()) {
            return PlantUmlTranslationOutcome.Preserved("no translatable label")
        }

        // S-073 — one batched provider call for the whole diagram (falls back to
        // per-label when the provider cannot batch). The run bottleneck was the
        // per-label round-trip: a 20-label diagram cost 20 LLM calls.
        val translations = if (labels.isEmpty()) emptyMap() else translateLabels(labels, request)

        var raw = block.raw
        var changed = false

        // PLT-TERM-PROTECTION — translate the unquoted prose labels FIRST, on the
        // pristine block. A sequence/relation line often carries **both** quoted
        // shape names and an unquoted message
        // (`"A\n(/opt)" -right-> "B\n(~/apps)" : **Non, merci**\nJe prends le home`).
        // Replacing the quoted labels first mutates that line, so the later
        // `raw.replace(originalLine, translatedLine)` silently missed the message
        // (S-094: the French arrow label never converged). Prose first.
        //
        // S-244 — several labels may share ONE physical line (`:Actor: --> (Use
        // case)` carries the actor and the use case). Grouping by line and
        // rewriting the line once after every label is essential: replacing the
        // original line after the first label would silently drop the others.
        proseLabels.groupBy { it.line }.forEach { (line, lineLabels) ->
            var translatedLine = line
            var lineChanged = false
            for (label in lineLabels) {
                val resolved = translateProtected(label.text, request) ?: continue
                if (resolved == label.text) continue
                val escaped = PlantumlLabelIntegrity.escapeNewlines(resolved)
                val replaced = translatedLine.replace(label.text, escaped)
                if (replaced != translatedLine) {
                    translatedLine = replaced
                    lineChanged = true
                }
            }
            if (lineChanged) {
                val replaced = raw.replace(line, translatedLine)
                if (replaced != raw) {
                    raw = replaced
                    changed = true
                }
            }
        }

        for (label in labels) {
            val resolved = translations[label] ?: continue
            // PLT-OUT-2 — a blank translation is a provider failure, never an
            // instruction to erase the label/note.
            if (resolved.isBlank() || resolved == label) continue
            val escaped = PlantumlLabelIntegrity.escapeNewlines(resolved)
            // Quoted label (`class "Utilisateur"`, `note "…" as N`) — replace the
            // quoted form only. A quote introduced by the provider is escaped
            // before writing: an unescaped quote would close the literal and
            // break the diagram (PLT-OUT-2).
            val quotedReplaced = raw.replace("\"$label\"", "\"${PlantumlLabelIntegrity.escapeQuotes(escaped)}\"")
            val quotedChanged = quotedReplaced != raw
            raw = quotedReplaced
            // Unquoted directive value (`title Évolution…`) — the label never
            // appears quoted, so the replacement targets it verbatim on its line.
            val directiveReplaced =
                DIRECTIVE_LINE_PATTERN.replace(raw) { match ->
                    val directive = match.groupValues[1]
                    val value = match.groupValues[2]
                    if (value == label) "$directive $escaped" else match.value
                }
            val directiveChanged = directiveReplaced != raw
            raw = directiveReplaced
            changed = changed || quotedChanged || directiveChanged
        }

        // GBL-010 G-3 — translate the note prose in place. The colon form
        // (`note right: text`) is ONE physical line in PlantUML: a real newline
        // returned by the provider breaks the diagram (`Syntax Error?`). Only the
        // block form (`note right … end note`) allows real line breaks. This is
        // the CHE-DIAGRAM variant corruption (S-076).
        for (note in notes) {
            val resolved = translateProtected(note.text, request) ?: continue
            // PLT-OUT-2 — a blank translation is a provider failure, never an
            // instruction to erase the note; the source is preserved.
            if (resolved.isBlank() || resolved == note.text) continue
            val corrected =
                if (note.singleLine) PlantumlLabelIntegrity.escapeNewlines(resolved) else resolved
            // A quoted note rewrites the quoted literal only: the alias (`as N`)
            // and the quotes stay, an introduced quote is escaped before writing.
            val target = if (note.quoted) "\"${note.raw}\"" else note.raw
            val replacement =
                if (note.quoted) "\"${PlantumlLabelIntegrity.escapeQuotes(corrected)}\"" else corrected
            val replaced = raw.replace(target, replacement)
            if (replaced != raw) {
                raw = replaced
                changed = true
            }
        }

        return if (changed) {
            val translated = block.copy(raw = raw)
            when {
                // PLT-OUT-3 — a placeholder is an internal marker, never a diagram
                // token. A provider can invent one for a label the shield did not
                // touch (nothing to restore, so the restore path cannot see it);
                // such a block is preserved as defense in depth.
                PlantumlTermShield.introducesPlaceholder(raw, block.raw) ->
                    PlantUmlTranslationOutcome.Preserved("placeholder leak — source block preserved")
                // PLT-QUOTE-GUARD — a provider can DROP the closing quote of a
                // label (`"83px`). PlantUML then fails and the block degrades to
                // a literal listing. Never write an unbalanced block: preserve
                // the source (a deterministic quote closer handles a finite
                // historical corpus without a metered retry).
                PlantumlLabelIntegrity.hasUnbalancedQuotes(raw) &&
                    !PlantumlLabelIntegrity.hasUnbalancedQuotes(block.raw) ->
                    PlantUmlTranslationOutcome.Preserved("unbalanced quote — source block preserved")
                // US-3 — round-trip gate (D5): a translated block that no longer
                // parses must NOT be published. The source block is preserved.
                validator != null && validator.validate(translated.raw) is SyntaxValidationResult.Invalid ->
                    PlantUmlTranslationOutcome.Preserved("translation breaks PlantUML syntax — source block preserved")
                else -> PlantUmlTranslationOutcome.Translated(translated)
            }
        } else {
            PlantUmlTranslationOutcome.Preserved("no label changed (PRESERVE / provider failure)")
        }
    }

    /**
     * S-073 — translates all [labels] in **one** provider call ([PlantumlLabelBatch]),
     * falling back to the per-label path whenever the provider cannot batch (a
     * single label, a missing sentinel, or a mismatched count). A batching failure
     * is thus never a translation loss.
     */
    private fun translateLabels(
        labels: List<String>,
        request: PlantUmlTranslationRequest,
    ): Map<String, String> {
        val shields = labels.associateWith { termShield.shield(it) }
        val translatable = labels.filter { label -> !shields.getValue(label).isFullyShielded }
        if (translatable.isEmpty()) return emptyMap()

        if (translatable.size == 1) {
            val label = translatable.single()
            return translateProtected(label, request)?.let { mapOf(label to it) } ?: emptyMap()
        }

        val joined = PlantumlLabelBatch.join(translatable.map { shields.getValue(it).text })
        val result = translator.translate(TranslationRequest(joined, request.sourceLanguage, request.targetLanguage))
        if (result is TranslationResult.Success) {
            val parts = PlantumlLabelBatch.split(result.translatedText, translatable.size)
            if (parts != null) {
                val restored =
                    translatable
                        .zip(parts)
                        .mapNotNull { (label, part) ->
                            termShield.restore(part, shields.getValue(label))?.let { label to it }
                        }.toMap()
                // PLT-OUT-3 — a batch that left a label in the source language is
                // not accepted: the per-label path below applies the residue gate
                // and the bounded retry, so a false `TRANSLATED` is impossible.
                // S-094 — the residue is measured on the **provider output**
                // (`parts`, still carrying the shield placeholders), never on the
                // restored text: a deliberately protected term (`HTTP_OK`, a
                // product name) is source-language by design, not a residue.
                val residue =
                    parts.any {
                        SourceLanguageResidue.detect(it, request.sourceLanguage, request.targetLanguage).detected
                    }
                if (restored.size == translatable.size && !residue) return restored
            }
        }
        return translatable
            .mapNotNull { label ->
                translateProtected(label, request)?.let { label to it }
            }.toMap()
    }

    /**
     * Shields the protected tokens of [text], translates the remaining prose, and
     * restores the tokens. A fully shielded text (code only) is returned as-is —
     * no provider call, no metered cost. A lost placeholder returns `null` so the
     * caller preserves the source label (never a corrupted diagram).
     *
     * PLT-OUT-3 — when the provider leaves the text in the source language, the
     * call is retried up to [maxTranslationAttempts] times; after the bound the
     * source is preserved (never a false `TRANSLATED`, never an infinite loop).
     */
    private fun translateProtected(
        text: String,
        request: PlantUmlTranslationRequest,
        depth: Int = 0,
    ): String? {
        if (text.isBlank()) return null
        val shield = termShield.shield(text)
        if (shield.isFullyShielded) return text
        // A French parenthetical can hide inside an otherwise translated label
        // (`Tiền cảnh (occupe le terminal)`): the whole-text ratio is too low to
        // flag it, so force the segment split.
        val parentheticalResidue =
            PARENTHETICAL.findAll(text).any {
                SourceLanguageResidue.detect(it.value, request.sourceLanguage, request.targetLanguage).detected
            }
        var attempt = 0
        while (attempt < maxTranslationAttempts) {
            attempt++
            // A provider failure or a lost placeholder preserves the source right
            // away: only a source-language residue is worth one bounded retry.
            // S-094 — the residue is measured on the **shielded provider output**,
            // before restoring the protected terms: a protected term stays in its
            // source form by design and is not a residue. Measuring the restored
            // text made a shielded `AVANT` reject the whole label and keep French.
            val translated = translateLabel(shield.text, request.sourceLanguage, request.targetLanguage) ?: return null
            if (SourceLanguageResidue.detect(translated, request.sourceLanguage, request.targetLanguage).detected) continue
            if (parentheticalResidue) continue
            val restored = termShield.restore(translated, shield) ?: return null
            return restored
        }
        // A mixed surface (a label with `\n`, a multi-line note, a French
        // parenthetical) is often left partially French by the provider. Split the
        // surface and translate the segments: the provider succeeds on shorter
        // prose (measured on `0104`/`0123`), and the residue gate still applies.
        if (depth >= MAX_SPLIT_DEPTH) return null
        return translateSplit(text, request, depth)
    }

    private fun translateSplit(
        text: String,
        request: PlantUmlTranslationRequest,
        depth: Int,
    ): String? {
        splitLines(text)?.let { (parts, separator) ->
            val translated =
                parts.joinToString(separator) { part ->
                    if (part.isBlank()) part else translateProtected(part, request, depth + 1) ?: part
                }
            if (!SourceLanguageResidue.detect(translated, request.sourceLanguage, request.targetLanguage).detected) {
                return translated
            }
        }
        val parenthetical = PARENTHETICAL.findAll(text).toList()
        if (parenthetical.isEmpty()) return null
        var result = text
        var changed = false
        for (match in parenthetical) {
            val surface = match.value
            // Translate the **inner** text, not the parenthesised surface: the
            // surface itself would re-trigger the parenthetical path (recursion)
            // and never reach the provider.
            val inner = surface.removeSurrounding("(", ")")
            val translated = translateProtected(inner, request, depth + 1) ?: return null
            if (translated != inner) {
                result = result.replace(surface, "($translated)")
                changed = true
            }
        }
        if (!changed) return null
        return result.takeIf {
            !SourceLanguageResidue.detect(it, request.sourceLanguage, request.targetLanguage).detected
        }
    }

    /** Splits a mixed surface on a real newline or the PlantUML escape `\n`. */
    private fun splitLines(text: String): Pair<List<String>, String>? {
        val separator =
            when {
                '\n' in text -> "\n"
                "\\n" in text -> "\\n"
                else -> return null
            }
        val parts = text.split(separator)
        return if (parts.size > 1) parts to separator else null
    }

    private fun translateLabel(
        text: String,
        sourceLanguage: String,
        targetLanguage: String,
    ): String? {
        if (text.isBlank()) return null
        return when (val result = translator.translate(TranslationRequest(text, sourceLanguage, targetLanguage))) {
            is TranslationResult.Success -> result.translatedText
            is TranslationResult.Failure -> null
        }
    }

    private companion object {
        /**
         * Matches an unquoted PlantUML directive line and captures its value,
         * so `title Évolution…` can be rewritten without touching quoted labels.
         */
        val DIRECTIVE_LINE_PATTERN =
            Regex("""(?m)^(\s*(?:title|header|footer|caption))\s+(.+?)\s*$""")

        /** A parenthetical surface inside a label/note (`(occupe le terminal)`). */
        val PARENTHETICAL = Regex("""\([^)\n]*\)""")

        /** Bounded recursive split: a segment that still fails yields `Preserved`. */
        const val MAX_SPLIT_DEPTH = 2
    }
}
