package plantuml.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PlantumlDiagramRepairTest {
    private val service = PlantumlService()

    private val validVariant =
        """
        @startuml
        Alice -> Bob : Hello
        @enduml
        """.trimIndent()

    @Test
    fun `a valid variant is kept as-is`() {
        val outcome = PlantumlDiagramRepair.repair(service, validVariant, validVariant)

        assertTrue(outcome is PlantumlDiagramRepair.Outcome.Valid, "expected Valid, got $outcome")
        assertEquals(validVariant, outcome.code)
    }

    @Test
    fun `an unterminated sequence divider is closed and the translation is kept`() {
        val reference =
            """
            @startuml
            participant A
            == Job Quotidien : 2h00 ==
            A -> B : hi
            @enduml
            """.trimIndent()
        val variant =
            """
            @startuml
            participant A
            == Job Quotidien : 2h00
            A -> B : hi
            @enduml
            """.trimIndent()

        val outcome = PlantumlDiagramRepair.repair(service, reference, variant)

        assertTrue(outcome is PlantumlDiagramRepair.Outcome.Repaired, "expected Repaired, got $outcome")
        assertEquals("closed-unterminated-divider", (outcome as PlantumlDiagramRepair.Outcome.Repaired).strategy)
        assertTrue(outcome.code.contains("== Job Quotidien : 2h00 =="), outcome.code)
        assertTrue(service.evaluateSyntax(outcome.code) is contracts.plantuml.SyntaxValidationResult.Valid)
    }

    @Test
    fun `an empty translated label is restored from the reference and the translation is kept`() {
        val reference =
            """
            @startuml
            actor "Utilisateur" as user
            user -> System : use
            @enduml
            """.trimIndent()
        val variant =
            """
            @startuml
            actor "" as user
            user -> System : use
            @enduml
            """.trimIndent()

        val outcome = PlantumlDiagramRepair.repair(service, reference, variant)

        assertTrue(outcome is PlantumlDiagramRepair.Outcome.Repaired, "expected Repaired, got $outcome")
        val repaired = outcome as PlantumlDiagramRepair.Outcome.Repaired
        assertEquals("restored-empty-label", repaired.strategy)
        assertTrue(repaired.code.contains("actor \"Utilisateur\" as user"), repaired.code)
        assertTrue(service.evaluateSyntax(repaired.code) is contracts.plantuml.SyntaxValidationResult.Valid)
    }

    @Test
    fun `a block the repair cannot target falls back to the reference`() {
        val reference =
            """
            @startuml
            actor "Utilisateur" as user
            @enduml
            """.trimIndent()
        // The alias differs from the reference, so the empty label cannot be
        // recovered by keyword; the whole reference block is the safe fallback.
        val variant =
            """
            @startuml
            actor "" as ghost
            @enduml
            """.trimIndent()

        val outcome = PlantumlDiagramRepair.repair(service, reference, variant)

        assertTrue(outcome is PlantumlDiagramRepair.Outcome.FallbackToReference, "expected Fallback, got $outcome")
    }

    @Test
    fun `a block broken in both the reference and the variant is reported unrepairable`() {
        val broken = "@startuml\nAlice -> Bob : hi\n"

        val outcome = PlantumlDiagramRepair.repair(service, broken, broken)

        assertTrue(outcome is PlantumlDiagramRepair.Outcome.Unrepairable, "expected Unrepairable, got $outcome")
    }

    @Test
    fun `closing dividers is idempotent and ignores closed dividers`() {
        val closed =
            """
            @startuml
            participant A
            == Title ==
            A -> B : hi
            @enduml
            """.trimIndent()

        assertEquals(closed, PlantumlDiagramRepair.closeUnterminatedSequenceDividers(closed))
        assertEquals(
            closed,
            PlantumlDiagramRepair.closeUnterminatedSequenceDividers(
                PlantumlDiagramRepair.closeUnterminatedSequenceDividers(
                    closed.replace("== Title ==", "== Title"),
                ),
            ),
        )
    }
}
