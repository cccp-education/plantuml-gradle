package plantuml.service

import contracts.plantuml.PlantUmlSyntaxValidator
import contracts.plantuml.SyntaxValidationResult
import net.sourceforge.plantuml.FileFormat
import net.sourceforge.plantuml.FileFormatOption
import net.sourceforge.plantuml.SourceStringReader
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import plantuml.PlantumlMessages
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Service for PlantUML diagram processing and syntax validation.
 *
 * Public API consumable by other boroughs (document-gradle, codex, slider, bakery)
 * via `education.cccp:plantuml-plugin` on Maven Central.
 *
 * @see contracts.plantuml.SyntaxValidationResult
 */
public class PlantumlService {
    private val logger: Logger = LoggerFactory.getLogger(PlantumlService::class.java)

    /**
     * Validates PlantUML syntax using the native PlantUML parser.
     *
     * Performs two checks:
     * 1. A **matching** `@start<type>` / `@end<type>` delimiter pair — every
     *    PlantUML diagram type, not only sequence/class diagrams (`@startuml`):
     *    `@startmindmap`/`@endmindmap`, `@startwbs`, `@startgantt`,
     *    `@startjson`, `@startsalt`, `@startditaa`… (CHE-I18N-COMPLETION S-084 —
     *    the previous `contains("@startuml")` gate rejected every translated
     *    mindmap, so the diagram translation was silently discarded)
     * 2. Parsing via `net.sourceforge.plantuml.SourceStringReader`
     *
     * @param plantumlCode The PlantUML source code to validate
     * @return [SyntaxValidationResult.Valid] if syntax is correct,
     *         [SyntaxValidationResult.Invalid] with error details otherwise
     */
    public fun validateSyntax(plantumlCode: String): SyntaxValidationResult {
        return try {
            SourceStringReader(plantumlCode)

            if (!hasMatchingDiagramDelimiters(plantumlCode)) {
                return SyntaxValidationResult.Invalid(
                    "Missing or mismatched diagram delimiters",
                    "PlantUML code must be wrapped in a matching @start<type> and @end<type> pair " +
                        "(e.g. @startuml/@enduml, @startmindmap/@endmindmap)",
                )
            }

            SyntaxValidationResult.Valid
        } catch (e: Exception) {
            SyntaxValidationResult.Invalid(
                "PlantUML parsing failed: ${e.message}",
                e.stackTraceToString(),
            )
        }
    }

    /**
     * True when every `@start<type>` is closed by the matching `@end<type>` in
     * **nesting order** (a stack).
     *
     * A simple `zip(starts, ends)` is wrong for a valid nested block such as
     * `@startuml … @startsalt … @endsalt … @enduml` (cheroliv `0095`): the
     * document-order pairing mismatches `uml` with `endsalt` and rejected a
     * diagram PlantUML actually renders. The stack accepts nesting and still
     * rejects an unclosed or crossed pair for every documented family
     * ([PlantUmlDiagramCatalog]).
     */
    private fun hasMatchingDiagramDelimiters(code: String): Boolean {
        val stack = ArrayDeque<String>()
        var starts = 0
        DELIMITER_TOKEN.findAll(code).forEach { match ->
            val kind = match.groupValues[1].lowercase()
            val token = match.groupValues[2].lowercase()
            if (kind == "start") {
                stack.addLast(token)
                starts++
            } else {
                if (stack.isEmpty() || stack.removeLast() != token) return false
            }
        }
        return starts > 0 && stack.isEmpty()
    }

    /**
     * **Real evaluation** of a PlantUML block (not only a structural check):
     * renders the diagram to SVG and, when PlantUML reports a syntax error,
     * recovers the *official* error text it draws in the diagram — the
     * `[From string (line N)]` header and the offending source line just before
     * `Syntax Error? (Assumed diagram type: …)`.
     *
     * Why render: `SourceStringReader(plantUmlCode)` does not throw on most
     * semantic/syntax errors, so [validateSyntax] alone marks a broken diagram
     * `Valid` and the bake later ships a red error image. This method is the
     * diagnostic gate (audit) and covers the whole documented syntax spectrum
     * through [PlantUmlDiagramCatalog] and a generic `@start…/@end…` match.
     */
    public fun evaluateSyntax(plantumlCode: String): SyntaxValidationResult {
        if (!hasMatchingDiagramDelimiters(plantumlCode)) {
            return SyntaxValidationResult.Invalid(
                "Missing or mismatched diagram delimiters",
                "PlantUML code must be wrapped in a matching @start<type> and @end<type> pair",
            )
        }
        return try {
            val reader = SourceStringReader(plantumlCode)
            val sink = ByteArrayOutputStream()
            reader.outputImage(sink, FileFormatOption(FileFormat.SVG))
            val error = extractRenderError(sink.toString(Charsets.UTF_8)) ?: return SyntaxValidationResult.Valid
            val location = error.line?.let { " at source line $it" }.orEmpty()
            val offending =
                error.offending
                    .takeIf { it.isNotBlank() }
                    ?.let { " — offending line: $it" }
                    .orEmpty()
            SyntaxValidationResult.Invalid(
                "PlantUML ${error.message}$location$offending",
                "diagram family: ${PlantUmlDiagramCatalog.label(plantumlCode)}\n${error.details}",
            )
        } catch (e: Exception) {
            SyntaxValidationResult.Invalid(
                "PlantUML evaluation failed: ${e.message}",
                e.stackTraceToString(),
            )
        }
    }

    /**
     * PlantUML draws a syntax error in the produced SVG: a header
     * `[From string (line N) ]`, the offending source line, then
     * `Syntax Error? (Assumed diagram type: …)`. This extracts those text nodes.
     */
    private fun extractRenderError(svg: String): RenderError? {
        val texts =
            TEXT_ELEMENT
                .findAll(svg)
                .map { decodeXmlEntities(it.groupValues[1]).trim() }
                .filter { it.isNotEmpty() }
                .toList()
        val errorIndex = texts.indexOfFirst { it.contains("Syntax Error", ignoreCase = true) }
        if (errorIndex < 0) return null
        val header = texts.firstOrNull { it.contains("(line ") }
        val line =
            header
                ?.let { LINE_NUMBER.find(it) }
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
        val offending = if (errorIndex > 0) texts[errorIndex - 1] else ""
        return RenderError(
            message = texts[errorIndex],
            line = line,
            offending = offending,
            details = texts.take(errorIndex + 1).joinToString("\n"),
        )
    }

    private fun decodeXmlEntities(value: String): String {
        if ('&' !in value) return value
        return NUMERIC_ENTITY
            .replace(value) { match ->
                val code = match.groupValues[1].toIntOrNull()
                if (code != null) String(Character.toChars(code)) else match.value
            }.replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
    }

    private data class RenderError(
        val message: String,
        val line: Int?,
        val offending: String,
        val details: String,
    )

    public fun generateImage(
        plantumlCode: String,
        outputFile: File,
    ) {
        try {
            val reader = SourceStringReader(plantumlCode)
            val outputStream = ByteArrayOutputStream()
            reader.outputImage(outputStream)
            outputStream.use { output ->
                outputFile.writeBytes(output.toByteArray())
            }
        } catch (e: Exception) {
            try {
                outputFile.writeText("PlantUML diagram:\n\n$plantumlCode\n\nError: ${e.message}")
            } catch (ioException: Exception) {
                logger.warn(PlantumlMessages.format("service.write_failed", "en", outputFile.absolutePath, ioException.message ?: ""))
            }
        }
    }

    /**
     * Renders the PlantUML source to PNG bytes (EPIC PLT-AGENT, DIA-01).
     *
     * Unlike [generateImage], this never writes the textual fallback: on failure it
     * returns `null`, so the design reviewer degrades instead of reviewing a non-image.
     */
    public fun renderPng(plantumlCode: String): ByteArray? =
        try {
            val reader = SourceStringReader(plantumlCode)
            val outputStream = ByteArrayOutputStream()
            reader.outputImage(outputStream)
            outputStream.toByteArray().takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            logger.warn("PlantUML render to PNG failed: ${e.message}")
            null
        }

    /**
     * The native parser exposed through the N0 validation port (PLT-CR3-2), so the
     * output probe can re-parse the produced diagram source.
     */
    public fun syntaxValidator(): PlantUmlSyntaxValidator = PlantUmlSyntaxValidator { code -> validateSyntax(code) }

    private companion object {
        /**
         * A diagram delimiter in document order: `@start<type>` or `@end<type>`
         * (`@startuml`, `@endmindmap`, `@startsalt`…). Matching is done with a
         * stack, so nested families are accepted.
         */
        val DELIMITER_TOKEN = Regex("""(?m)^\s*@(start|end)(\w+)\b""")

        /** A drawn SVG text node (the error is rendered as text). */
        val TEXT_ELEMENT = Regex("""<text[^>]*>([^<]*)</text>""")

        /** The `(line N)` of the PlantUML error header. */
        val LINE_NUMBER = Regex("""\(line (\d+)\)""")

        /** A numeric XML entity (`&#233;`, `&#160;`). */
        val NUMERIC_ENTITY = Regex("""&#(\d+);""")
    }
}
