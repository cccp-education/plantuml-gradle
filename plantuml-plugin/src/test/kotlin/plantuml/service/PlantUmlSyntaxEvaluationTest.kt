package plantuml.service

import contracts.plantuml.SyntaxValidationResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * S-107 — the real-evaluation gate must recover PlantUML's own error text (the
 * offending source line and its number), and must cover the whole documented
 * syntax spectrum (not only `@startuml`).
 */
class PlantUmlSyntaxEvaluationTest {
    private val service = PlantumlService()

    @Test
    fun `a valid sequence diagram is accepted`() {
        val result =
            service.evaluateSyntax(
                """
                @startuml
                Alice -> Bob : Hello
                @enduml
                """.trimIndent(),
            )

        assertEquals(SyntaxValidationResult.Valid, result)
    }

    @Test
    fun `a non-uml diagram (mindmap) is evaluated through the generic start token`() {
        val result =
            service.evaluateSyntax(
                """
                @startmindmap
                * Root
                ** Child
                @endmindmap
                """.trimIndent(),
            )

        assertEquals(SyntaxValidationResult.Valid, result)
    }

    @Test
    fun `a malformed sequence divider is rejected with its line and offending text`() {
        val result =
            service.evaluateSyntax(
                """
                @startuml
                participant A
                participant B
                == Bad divider
                A -> B : hi
                @enduml
                """.trimIndent(),
            )

        assertTrue(result is SyntaxValidationResult.Invalid, "expected Invalid, got $result")
        val invalid = result as SyntaxValidationResult.Invalid
        assertTrue(invalid.errorMessage.contains("Syntax Error"), invalid.errorMessage)
        assertTrue(invalid.errorMessage.contains("== Bad divider"), invalid.errorMessage)
        assertTrue(invalid.errorMessage.contains("line 4"), invalid.errorMessage)
    }

    @Test
    fun `a nested salt diagram inside uml is accepted (stack delimiters)`() {
        val result =
            service.evaluateSyntax(
                """
                @startuml
                @startsalt
                {
                  + item
                }
                @endsalt
                @enduml
                """.trimIndent(),
            )

        assertEquals(SyntaxValidationResult.Valid, result)
    }

    @Test
    fun `a missing end delimiter is rejected`() {
        val result =
            service.evaluateSyntax(
                """
                @startuml
                Alice -> Bob : Hello
                """.trimIndent(),
            )

        assertTrue(result is SyntaxValidationResult.Invalid, "expected Invalid, got $result")
    }

    @Test
    fun `the catalog labels the documented families and keeps unknown ones generic`() {
        assertEquals("MindMap", PlantUmlDiagramCatalog.label("@startmindmap\n* Root\n@endmindmap"))
        assertEquals(
            "@startfoo (undocumented in the catalog)",
            PlantUmlDiagramCatalog.label("@startfoo\nx\n@endfoo"),
        )
    }
}
