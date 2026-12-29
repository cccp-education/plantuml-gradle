package plantuml.repair

/**
 * GBL-010 / G-3 — the PlantUML **label integrity** rule, owned by the plantuml
 * borough.
 *
 * CHE-DIAGRAM proved the D2 break in production: a translation introduced a real
 * line break inside a quoted label. PlantUML requires the escape `\n`, not a raw
 * line break, so the block fails (`Syntax Error?`) and degrades to a literal
 * listing — the variant ships no diagram.
 *
 * This object is the **single source of truth** for that rule:
 *
 *  - [escapeNewlines] — the canonical correction, applied to a translated label
 *    (the N0 translation port delegates here, D5);
 *  - [escapeQuotes] — the correction of a quote introduced inside a quoted
 *    literal (a quoted note or label must not be closed by the translation);
 *  - [hasBrokenQuotedLabel] — the source-level audit that finds a frozen block
 *    before a bake (a quoted label spanning a raw newline);
 *  - [repair] — the in-place correction of a whole block's quoted labels.
 *
 * Pure domain: no I/O, no LLM, no rendering.
 */
public object PlantumlLabelIntegrity {
    /**
     * Converts a raw line break produced by a translator back to the PlantUML
     * escape `\n`. Without this, `rectangle "a\nb"` becomes two lines and PlantUML
     * fails. Windows (`\r\n`) and classic-Mac (`\r`) line endings are normalised
     * first so an already-escaped label is left untouched.
     */
    public fun escapeNewlines(text: String): String = text.replace("\r\n", "\\n").replace("\n", "\\n").replace("\r", "\\n")

    /**
     * Escapes the quotes that a translator may introduce inside a **quoted**
     * PlantUML literal (`note "text" as N`, `class "label"`). An unescaped quote
     * closes the literal and breaks the diagram; an already-escaped quote is left
     * untouched so the correction is idempotent.
     */
    public fun escapeQuotes(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\\' && i + 1 < text.length -> {
                    out.append(c).append(text[i + 1])
                    i += 2
                    continue
                }

                c == '"' -> out.append("\\\"")
                else -> out.append(c)
            }
            i++
        }
        return out.toString()
    }

    /**
     * True when a quoted label spans a raw newline — the exact D2 break. Escaped
     * quotes (`\"`) and escaped backslashes (`\\`) inside the label are honoured.
     */
    public fun hasBrokenQuotedLabel(source: String): Boolean {
        var inQuote = false
        var i = 0
        while (i < source.length) {
            val c = source[i]
            if (c == '\\' && i + 1 < source.length) {
                i += 2
                continue
            }
            when {
                c == '"' -> inQuote = !inQuote
                inQuote && (c == '\n' || c == '\r') -> return true
            }
            i++
        }
        return false
    }

    /**
     * True when a line leaves an **unescaped** double quote open — a closing quote
     * dropped by the provider (`JS -> DOM: x = "83px`). PlantUML cannot render
     * such a label; the translation port must never write it.
     *
     * Escaped quotes (`\"`) are part of the label, not delimiters. A quoted label
     * never spans a raw newline, so a line ending with an open quote is malformed
     * by definition.
     */
    public fun hasUnbalancedQuotes(text: String): Boolean = text.lineSequence().any { lineLeavesQuoteOpen(it) }

    private fun lineLeavesQuoteOpen(line: String): Boolean {
        var open = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (c == '\\' && i + 1 < line.length) {
                i += 2
                continue
            }
            if (c == '"') open = !open
            i++
        }
        return open
    }

    /**
     * Re-escapes every raw newline **inside a quoted label**, leaving the rest of
     * the block byte-identical. Directive values (`title …`) are out of scope: the
     * port handles them separately and PlantUML's directive grammar differs.
     */
    public fun repair(source: String): String {
        val out = StringBuilder(source.length)
        var inQuote = false
        var i = 0
        while (i < source.length) {
            val c = source[i]
            when {
                c == '\\' && i + 1 < source.length -> {
                    out.append(c).append(source[i + 1])
                    i += 2
                    continue
                }

                c == '"' -> {
                    inQuote = !inQuote
                    out.append(c)
                }

                inQuote && c == '\r' -> {
                    out.append("\\n")
                    if (i + 1 < source.length && source[i + 1] == '\n') i++
                }

                inQuote && c == '\n' -> out.append("\\n")

                else -> out.append(c)
            }
            i++
        }
        return out.toString()
    }
}
