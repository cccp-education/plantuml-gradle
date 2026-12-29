package plantuml.service

/**
 * S-107 — deterministic repair of the malformed PlantUML formatting the audit
 * identifies, plus a safe reference fallback for everything the repair cannot
 * fix.
 *
 * The corpus audit ([PlantumlService.evaluateSyntax]) names the offending line;
 * this repair treats it **without a metered LLM call** (Ink Economy Law):
 *
 * 1. a valid variant is kept as-is;
 * 2. an unterminated sequence divider (`== Title`, the closing `==` lost by the
 *    translation) is closed deterministically and keeps the translated text;
 * 3. otherwise, when the **reference** block renders, the reference is restored
 *    (a valid source-language diagram beats a broken translated one) — the block
 *    stays measurable by the diagram-residue gate;
 * 4. when neither renders, the block is reported unrepairable: an **initial**
 *    malformation (formatting wrong from the start), not a translation defect.
 *
 * The repair is block-local and reference-aligned: it never rewrites another
 * block and never invents a label.
 */
public object PlantumlDiagramRepair {
    public sealed interface Outcome {
        public val code: String

        /** The variant already renders. */
        public data class Valid(
            override val code: String,
        ) : Outcome

        /** A deterministic textual repair made the variant render. */
        public data class Repaired(
            override val code: String,
            val strategy: String,
        ) : Outcome

        /** The variant cannot be repaired; the valid reference block is restored. */
        public data class FallbackToReference(
            override val code: String,
            val reason: String,
        ) : Outcome

        /** Neither the variant nor the reference renders (initial malformation). */
        public data class Unrepairable(
            val reason: String,
            val referenceReason: String,
        ) : Outcome {
            override val code: String = ""
        }
    }

    public fun repair(
        service: PlantumlService,
        reference: String,
        variant: String,
    ): Outcome = repair(service::evaluateSyntax, reference, variant)

    /**
     * Same repair against an injected evaluator (the audit passes a SHA-256
     * memoised one so an unchanged block is never re-rendered — Ink Economy).
     */
    public fun repair(
        evaluate: (String) -> contracts.plantuml.SyntaxValidationResult,
        reference: String,
        variant: String,
    ): Outcome {
        val variantResult = evaluate(variant)
        if (variantResult is contracts.plantuml.SyntaxValidationResult.Valid) return Outcome.Valid(variant)

        val closed = closeUnterminatedSequenceDividers(variant)
        if (closed != variant && evaluate(closed) is contracts.plantuml.SyntaxValidationResult.Valid) {
            return Outcome.Repaired(closed, strategy = "closed-unterminated-divider")
        }

        val restored = restoreEmptyLabels(reference, closed)
        if (restored != closed && evaluate(restored) is contracts.plantuml.SyntaxValidationResult.Valid) {
            return Outcome.Repaired(restored, strategy = "restored-empty-label")
        }

        val referenceResult = evaluate(reference)
        return if (referenceResult is contracts.plantuml.SyntaxValidationResult.Valid) {
            Outcome.FallbackToReference(reference, reason = errorOf(variantResult))
        } else {
            Outcome.Unrepairable(
                reason = errorOf(variantResult),
                referenceReason = errorOf(referenceResult),
            )
        }
    }

    /**
     * Closes a PlantUML **sequence divider** whose trailing `==` was dropped:
     * `== Job Quotidien : 2h00` → `== Job Quotidien : 2h00 ==`. Only a sequence
     * diagram (an arrow `->` is present) is touched, so an article section
     * heading or another diagram family is never rewritten. A divider already
     * closed (`== … ==`) is left untouched, making the repair idempotent.
     */
    public fun closeUnterminatedSequenceDividers(code: String): String {
        if (!SEQUENCE_ARROW.containsMatchIn(code)) return code
        return code
            .lines()
            .joinToString("\n") { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("== ") && !trimmed.endsWith("==") && trimmed != "==") {
                    "$line =="
                } else {
                    line
                }
            }
    }

    /**
     * Restores only the **empty** quoted label (`actor "" as user`,
     * `package "" {`) and the **empty message** (`A -> B :`) from the reference,
     * keeping every other translated line.
     *
     * The empty label is matched by its **keyword** (and its `as` alias when
     * present), not by line position: a translation may drop a blank line
     * (`de/0118` `package ""`), and a strict line alignment would refuse to fix
     * a defect that is trivially recoverable. A structurally divergent block is
     * still never guessed — the caller falls back to the whole reference.
     */
    public fun restoreEmptyLabels(
        reference: String,
        variant: String,
    ): String {
        val referenceLines = reference.lines()
        val variantLines = variant.lines()
        var changed = false
        val restored =
            variantLines.mapIndexed { index, line ->
                var out = line
                if (out.contains("\"\"")) {
                    val label = referenceLabelFor(out, referenceLines)
                    if (!label.isNullOrBlank()) out = out.replaceFirst("\"\"", "\"$label\"")
                }
                // Empty message: `A -> B :` with the label lost. Line-aligned only
                // when the block kept its shape (a blank-line drift is harmless
                // for a bare `""`, not for a `:` whose suffix is position-bound).
                val referenceLine = referenceLines.getOrNull(index)
                if (referenceLine != null &&
                    out.trimEnd().endsWith(":") &&
                    referenceLine.contains(":")
                ) {
                    val referenceLabel = referenceLine.substring(referenceLine.lastIndexOf(':') + 1)
                    if (referenceLabel.isNotBlank()) {
                        out = out.substring(0, out.lastIndexOf(':') + 1) + referenceLabel
                    }
                }
                if (out != line) changed = true
                out
            }
        return if (changed) restored.joinToString("\n") else variant
    }

    private fun referenceLabelFor(
        variantLine: String,
        referenceLines: List<String>,
    ): String? {
        val keyword = variantLine.trim().substringBefore(' ').trim()
        if (keyword.isEmpty()) return null
        val alias = AS_ALIAS.find(variantLine)?.groupValues?.get(1)
        return referenceLines
            .asSequence()
            .filter { it.trim().startsWith("$keyword ") }
            .filter { alias == null || AS_ALIAS.find(it)?.groupValues?.get(1) == alias }
            .mapNotNull { QUOTED.find(it)?.groupValues?.get(1) }
            .firstOrNull { it.isNotBlank() }
    }

    private fun errorOf(result: contracts.plantuml.SyntaxValidationResult): String =
        when (result) {
            is contracts.plantuml.SyntaxValidationResult.Invalid -> result.errorMessage
            contracts.plantuml.SyntaxValidationResult.Valid -> "valid"
        }

    private val SEQUENCE_ARROW = Regex("""(?:-{1,2}>|<-{1,2}|\.{1,2}>)""")

    private val QUOTED = Regex("\"([^\"]+)\"")

    private val AS_ALIAS = Regex("""\bas\s+(\w+)""")
}
