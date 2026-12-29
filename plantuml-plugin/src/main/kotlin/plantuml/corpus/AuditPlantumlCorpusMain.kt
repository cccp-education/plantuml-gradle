package plantuml.corpus

import contracts.plantuml.SyntaxValidationResult
import plantuml.service.PlantUmlDiagramCatalog
import plantuml.service.PlantumlDiagramRepair
import plantuml.service.PlantumlService
import java.io.File
import java.security.MessageDigest

/**
 * S-107 — corpus audit and deterministic repair of the **real** `[plantuml]`
 * blocks, in the spirit of the Ink Economy Law.
 *
 * The PlantUML source is extracted by [AsciiDocPlantumlCorpusScanner], never by a
 * regex guess. Every block is **rendered** ([PlantumlService.evaluateSyntax]) to
 * recover PlantUML's own error; with `--reference=<dir>` the matching reference
 * block is evaluated too and [PlantumlDiagramRepair] decides the treatment
 * (`REPAIRED` / `FALLBACK` / `UNREPAIRABLE`).
 *
 * **Economy**: rendering thousands of diagrams is the expensive step, so the
 * evaluation is cached by the block's SHA-256 (`--cache=<file>`, gitignored).
 * A re-run only renders the blocks whose content changed (delta-only); an
 * unchanged block reuses its cached valid/error verdict. The repair writes a
 * document only when it actually changed, so a second pass is a byte no-op.
 *
 * Usage:
 * ```
 * auditPlantumlCorpus --dir=jbake/content --reference=jbake/content --cache=build/.. --repair=true
 * ```
 */
public fun main(args: Array<String>) {
    val dir = args.firstOrNull { it.startsWith("--dir=") }?.substringAfter('=') ?: "."
    val reference =
        args
            .firstOrNull { it.startsWith("--reference=") }
            ?.substringAfter('=')
            ?.let(::File)
    val cacheFile =
        args
            .firstOrNull { it.startsWith("--cache=") }
            ?.substringAfter('=')
            ?.let(::File)
    val repair = args.firstOrNull { it.startsWith("--repair=") }?.substringAfter('=').toBoolean()

    val root = File(dir)
    if (!root.isDirectory) {
        println("[auditPlantumlCorpus] not a directory: ${root.absolutePath}")
        return
    }
    val evaluator = CachedEvaluator(PlantumlService(), cacheFile)

    var total = 0
    var invalid = 0
    var repaired = 0
    var fallback = 0
    var unrepairable = 0
    root
        .walkTopDown()
        .filter { it.isFile && it.extension in ADOC_EXTENSIONS }
        .sorted()
        .forEach { file ->
            val relative = file.relativeTo(root).path
            val text = file.readText()
            val blocks = AsciiDocPlantumlCorpusScanner.scan(relative, text)
            val replacements = mutableListOf<Replacement>()
            blocks.forEachIndexed { index, block ->
                total++
                val result = evaluator.evaluate(block.source)
                if (result !is SyntaxValidationResult.Invalid) return@forEachIndexed
                invalid++
                val referenceBlock = referenceBlock(reference, relative, index, block.id)
                val outcome = referenceBlock?.let { PlantumlDiagramRepair.repair(evaluator::evaluate, it.source, block.source) }
                val treatment =
                    when (outcome) {
                        is PlantumlDiagramRepair.Outcome.Repaired -> {
                            repaired++
                            replacements += block.bodyReplacement(text, outcome.code)
                            "REPAIRED(${outcome.strategy})"
                        }
                        is PlantumlDiagramRepair.Outcome.FallbackToReference -> {
                            fallback++
                            replacements += block.bodyReplacement(text, outcome.code)
                            "FALLBACK(reference)"
                        }
                        is PlantumlDiagramRepair.Outcome.Unrepairable -> {
                            unrepairable++
                            "UNREPAIRABLE(initial malformation)"
                        }
                        is PlantumlDiagramRepair.Outcome.Valid, null -> "no-reference"
                    }
                println(
                    "$relative#${block.id} line=${block.line} type=${diagramType(block.source)} " +
                        "invalid=${result.errorMessage.replace('\n', ' ')} treatment=$treatment",
                )
            }
            if (repair && replacements.isNotEmpty()) {
                val repairedText = applyReplacements(text, replacements)
                if (repairedText != text) {
                    file.writeText(repairedText)
                    println("[auditPlantumlCorpus] WROTE $relative (${replacements.size} block(s))")
                }
            }
        }
    evaluator.save()
    println(
        "TOTAL=$total INVALID=$invalid REPAIRED=$repaired FALLBACK=$fallback UNREPAIRABLE=$unrepairable " +
            "EVALUATED=${evaluator.evaluated} CACHED=${evaluator.cached}",
    )
}

/** Evaluation of a block source, memoised by SHA-256 (Ink Economy delta-only). */
private class CachedEvaluator(
    private val service: PlantumlService,
    private val cacheFile: File?,
) {
    private val cache = mutableMapOf<String, String>()
    private var dirty = false
    var evaluated = 0
        private set
    var cached = 0
        private set

    init {
        cacheFile
            ?.takeIf { it.isFile }
            ?.readLines()
            ?.forEach { line ->
                val parts = line.split('\t', limit = 2)
                if (parts.size == 2) cache[parts[0]] = parts[1]
            }
    }

    fun evaluate(code: String): SyntaxValidationResult {
        val key = sha256(code)
        val hit = cache[key]
        if (hit != null) {
            cached++
            return decode(hit)
        }
        evaluated++
        val result = service.evaluateSyntax(code)
        val entry = encode(result)
        if (cache[key] != entry) {
            cache[key] = entry
            dirty = true
        }
        return result
    }

    fun save() {
        val target = cacheFile ?: return
        if (!dirty && target.isFile) return
        target.parentFile?.mkdirs()
        target.writeText(cache.entries.sortedBy { it.key }.joinToString("\n") { "${it.key}\t${it.value}" } + "\n")
    }

    private fun encode(result: SyntaxValidationResult): String =
        when (result) {
            is SyntaxValidationResult.Valid -> "VALID"
            is SyntaxValidationResult.Invalid -> "INVALID\t${result.errorMessage.replace('\n', ' ').replace('\t', ' ')}"
        }

    private fun decode(entry: String): SyntaxValidationResult {
        if (entry == "VALID") return SyntaxValidationResult.Valid
        val message = entry.removePrefix("INVALID").removePrefix("\t").ifBlank { "invalid" }
        return SyntaxValidationResult.Invalid(message, "")
    }

    private fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

private data class Replacement(
    val bodyStart: Int,
    val bodyEnd: Int,
    val lines: List<String>,
)

/** The body lines of a scanned block (between its open and close delimiters). */
private fun PlantumlCorpusBlock.bodyReplacement(
    text: String,
    newBody: String,
): Replacement {
    val lines = text.lines()
    val attributeIndex = line - 1
    var cursor = attributeIndex + 1
    while (cursor < lines.size && lines[cursor].trim().let { it.isEmpty() || it.startsWith("//") || ANCHOR.matches(it) }) {
        cursor++
    }
    val delimiter = lines.getOrNull(cursor)?.trim().orEmpty()
    require(DELIMITER.matches(delimiter)) { "no delimiter after block ${this.id}" }
    var close = cursor + 1
    while (close < lines.size && lines[close].trim() != delimiter) close++
    require(close < lines.size) { "unclosed block ${this.id}" }
    return Replacement(bodyStart = cursor + 1, bodyEnd = close, lines = newBody.lines())
}

private fun applyReplacements(
    text: String,
    replacements: List<Replacement>,
): String {
    val lines = text.lines().toMutableList()
    replacements.sortedByDescending { it.bodyStart }.forEach { replacement ->
        repeat(replacement.bodyEnd - replacement.bodyStart) { lines.removeAt(replacement.bodyStart) }
        lines.addAll(replacement.bodyStart, replacement.lines)
    }
    return lines.joinToString("\n")
}

private fun referenceBlock(
    reference: File?,
    relative: String,
    index: Int,
    id: String,
): PlantumlCorpusBlock? {
    if (reference == null) return null
    val file = reference.resolve(relative)
    if (!file.isFile) return null
    val blocks = AsciiDocPlantumlCorpusScanner.scan(relative, file.readText())
    return blocks.firstOrNull { it.id == id } ?: blocks.getOrNull(index)
}

private fun diagramType(plantumlCode: String): String = PlantUmlDiagramCatalog.firstToken(plantumlCode) ?: "?"

private val ADOC_EXTENSIONS = setOf("adoc", "asciidoc", "ad")
private val DELIMITER = Regex("""^[-.]{4,}$""")
private val ANCHOR = Regex("""^\[\[[^\]]+]]$""")
