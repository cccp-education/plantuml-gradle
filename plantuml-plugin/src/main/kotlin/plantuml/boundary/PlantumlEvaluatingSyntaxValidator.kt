package plantuml.boundary

import contracts.plantuml.PlantUmlSyntaxValidator
import contracts.plantuml.SyntaxValidationResult
import plantuml.service.PlantumlService

/**
 * Diagnostic variant of [PlantumlSyntaxValidatorAdapter]: it **renders** the
 * diagram and recovers PlantUML's own error text (`Syntax Error? (Assumed
 * diagram type: …)`, the offending source line and its number).
 *
 * Used by the corpus audit (`plantuml.corpusEvaluate=true`) so a broken diagram
 * is reported with its cause instead of the opaque `(Error)` marker. The
 * translation-time validator stays structural ([PlantumlSyntaxValidatorAdapter])
 * — rendering every block at translation time would be needlessly expensive.
 */
public class PlantumlEvaluatingSyntaxValidator(
    private val service: PlantumlService = PlantumlService(),
) : PlantUmlSyntaxValidator {
    override fun validate(plantumlCode: String): SyntaxValidationResult = service.evaluateSyntax(plantumlCode)
}
