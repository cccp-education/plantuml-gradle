package plantuml.tasks

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import contracts.plantuml.SyntaxValidationResult
import org.gradle.api.DefaultTask
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import plantuml.PlantumlConfig
import plantuml.PlantumlManager
import plantuml.PlantumlMessages
import plantuml.boundary.IdiomaticGlossary
import plantuml.boundary.NonTranslatableTermRegistry
import plantuml.boundary.TextClassifier
import plantuml.boundary.TranslationResolver
import plantuml.incremental.IncrementalProcessor
import plantuml.incremental.ProcessingDecision
import plantuml.runtime.RuntimeEnvironment
import plantuml.service.DiagramOutputProbe
import plantuml.service.DiagramOutputVerdict
import plantuml.service.DiagramProcessor
import plantuml.service.LlmService
import plantuml.service.PlantumlService
import java.io.File

/**
 * Gradle task: `generatePlantumlDiagrams`
 *
 * Processes `.prompt` files to generate PlantUML diagrams through AI-powered LLM interaction.
 *
 * **Workflow**:
 * 1. Scans the prompts directory for `.prompt` files
 * 2. For each prompt:
 *    - Sends to LLM for PlantUML code generation (with iterative refinement)
 *    - Validates syntax using PlantUML parser
 *    - Generates PNG image from valid code
 *    - Requests LLM validation with scoring (1-10)
 *    - Saves diagram and validation for RAG training
 *    - Deletes the processed prompt file
 *
 * **Configuration** (via CLI properties):
 * - `-Pplantuml.prompts.dir=custom/path` — Custom prompts directory
 * - `-Pplantuml.langchain4j.model=gemini` — Override LLM provider
 * - `-Pplantuml.langchain4j.maxIterations=3` — Max correction attempts
 *
 * **Usage**:
 * ```bash
 * ./gradlew generatePlantumlDiagrams
 * ```
 */
@DisableCachingByDefault(because = "PlantUML generation involves randomness and AI interaction")
public abstract class GeneratePlantumlDiagramsTask : DefaultTask() {
    private val objectMapper: ObjectMapper =
        ObjectMapper()
            .registerModule(JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

    private val lang: String = PlantumlManager.resolveLanguage(project)

    init {
        group = PlantumlMessages.get("task.generate.group", lang)
        description = PlantumlMessages.get("task.generate.description", lang)
    }

    /**
     * Main task action: processes all `.prompt` files in the prompts directory.
     *
     * Loads configuration, initializes services (PlantUML, LLM, DiagramProcessor),
     * and processes each prompt file through the LLM generation pipeline.
     */
    @TaskAction
    public fun processPrompts() {
        // Set project directory for DiagramProcessor to use when archiving history
        System.setProperty("plugin.project.dir", project.projectDir.absolutePath)

        // Set test mode flag if provided as Gradle property
        val testMode = project.findProperty("plantuml.test.mode") as? String
        if (testMode == "true") {
            System.setProperty("plantuml.test.mode", "true")
        }

        // Check for test mode disk space simulation
        val runtime = RuntimeEnvironment.system()
        val simulateDiskFull = runtime.isDiskFullSimulated
        if (simulateDiskFull) {
            val message = PlantumlMessages.get("generate.disk_space", lang)
            logger.error(message)
            cleanupPartialOutputs()
            throw RuntimeException(message)
        }

        // Load configuration
        val config = loadConfiguration()
        logger.lifecycle("Resolved language: ${config.language}")
        val promptsDir =
            project.findProperty("plantuml.prompts.dir") as? String
                ?: config.input.prompts

        logger.debug("DEBUG: promptsDir from config: ${config.input.prompts}")
        logger.debug("DEBUG: promptsDir from property: {}", project.findProperty("plantuml.prompts.dir"))
        logger.debug("DEBUG: final promptsDir: $promptsDir")

        // Resolve prompts directory relative to project directory
        val promptsDirectory = project.file(promptsDir)
        logger.debug("DEBUG: promptsDirectory absolute path: ${promptsDirectory.absolutePath}")
        logger.debug("DEBUG: promptsDirectory exists: ${promptsDirectory.exists()}")

        if (!promptsDirectory.exists()) {
            logger.lifecycle(PlantumlMessages.format("generate.prompts_dir_missing", lang, promptsDirectory.absolutePath))
            return
        }

        val promptFiles =
            promptsDirectory.listFiles { file ->
                file.extension == "prompt"
            } ?: emptyArray()

        if (promptFiles.isEmpty()) {
            logger.lifecycle(PlantumlMessages.format("generate.no_prompt_files", lang, promptsDirectory.absolutePath))
            return
        }

        logger.lifecycle(PlantumlMessages.format("generate.processing", lang, promptFiles.size))

        // Initialize services
        val plantumlService = PlantumlService()
        val llmService = LlmService(config)
        val chatModel = llmService.createChatModel()
        logger.lifecycle(PlantumlMessages.format("generate.debug", lang, chatModel.toString(), config.output.diagrams, runtime.isTestMode))
        // PLT-AGENT DIA-01 — opt-in vision design review (built only when enabled and
        // an LLM is available; the reviewer degrades if the model lacks vision).
        val designReviewer =
            if (config.langchain4j.designValidation && chatModel != null) {
                plantuml.service.VisionDesignReviewer(chatModel)
            } else {
                null
            }
        if (designReviewer != null) {
            logger.lifecycle("Design validation enabled (vision review)")
        }
        val diagramProcessor = DiagramProcessor(plantumlService, chatModel, config, designReviewer, resolveAugmentedContext(), runtime)
        val resolver =
            TranslationResolver(
                classifier = TextClassifier(),
                glossary = IdiomaticGlossary(),
                messageResolver = { key, l -> runCatching { PlantumlMessages.get(key, l) }.getOrNull() },
                nonTranslatableRegistry = NonTranslatableTermRegistry(),
            )

        // Incremental processing: checksum-based skip + orphan cleanup
        val buildRoot =
            project.layout.buildDirectory
                .get()
                .asFile
        val checksumsDir = File(buildRoot, config.incremental.checksumsDir.removePrefix("build/"))
        val incrementalProcessor = IncrementalProcessor(checksumsDir)
        val forceReprocess = project.gradle.startParameter.isRerunTasks

        // Audit log: wire IncrementalAuditLogger as event listener if enabled
        if (config.incremental.auditEnabled) {
            val auditBuildRoot =
                project.layout.buildDirectory
                    .get()
                    .asFile
            val auditLogFile = File(auditBuildRoot, config.incremental.auditLog.removePrefix("build/"))
            val auditLogger = plantuml.incremental.IncrementalAuditLogger(auditLogFile)
            incrementalProcessor.onEvent(auditLogger::log)
        }

        // Cleanup orphaned outputs (prompts that no longer exist)
        val imagesDir = project.file(config.output.images)
        val diagramsDir = project.file(config.output.diagrams)
        incrementalProcessor.cleanupOrphanedOutputs(promptsDirectory, diagramsDir, imagesDir)

        var processedCount = 0
        var skippedCount = 0

        promptFiles.forEach { promptFile ->
            val decision = incrementalProcessor.decideProcessing(promptFile, forceReprocess)
            if (decision == ProcessingDecision.SKIP) {
                logger.lifecycle(PlantumlMessages.format("generate.skipped", lang, promptFile.name))
                skippedCount++
                return@forEach
            }
            incrementalProcessor.markAsProcessed(promptFile)
            processSinglePrompt(promptFile, config, diagramProcessor, resolver, lang)
            processedCount++
        }

        if (skippedCount > 0) {
            logger.lifecycle(PlantumlMessages.format("generate.skipped_summary", lang, skippedCount))
        }
    }

    /**
     * Resolves the augmented context produced by `collectPlantumlAugmentedContext`
     * (EPIC PLT-CONTEXT, CTX-04).
     *
     * Reads the rendered artefact `build/plantuml/augmented-context.txt` when it
     * exists; returns `""` otherwise (offline fallback — the plugin behaves as
     * today and the `DocKnowledgeBase` path stays the degradation, D-3). The
     * generation task depends on the collector, so the artefact is fresh for the
     * current run.
     */
    private fun resolveAugmentedContext(): String {
        val artefact =
            project.layout.buildDirectory
                .file("plantuml/augmented-context.txt")
                .get()
                .asFile
        return if (artefact.exists()) artefact.readText() else ""
    }

    /**
     * Loads PlantUML configuration with support for CLI parameter overrides.
     *
     * Priority order for configuration sources:
     * 1. CLI parameters (`-Pplantuml.langchain4j.*`)
     * 2. YAML configuration file (`plantuml-context.yml`)
     * 3. Default values from [PlantumlConfig]
     *
     * Supports overriding:
     * - `plantuml.langchain4j.model` — LLM provider name
     * - `plantuml.langchain4j.ollama.modelName` — Ollama model name
     *
     * @return Merged [PlantumlConfig] with CLI overrides applied
     */
    private fun loadConfiguration(): PlantumlConfig {
        // Check if an LLM model is specified via command line
        val llmModel = project.findProperty("plantuml.langchain4j.model") as? String
        val ollamaModelName = project.findProperty("plantuml.langchain4j.ollama.modelName") as? String
        val ollamaBaseUrl = project.findProperty("plantuml.langchain4j.ollama.baseUrl") as? String
        val maxIterations = project.findProperty("plantuml.langchain4j.maxIterations") as? Int
        val maxSeconds = (project.findProperty("plantuml.langchain4j.maxSeconds") as? String)?.toLongOrNull()
        val designValidation = (project.findProperty("plantuml.langchain4j.designValidation") as? String)?.toBoolean()
        val cliLanguage = project.findProperty("plantuml.language") as? String

        val cliParams = mutableMapOf<String, Any?>()
        if (llmModel != null) cliParams["langchain4j.model"] = llmModel
        if (ollamaModelName != null) cliParams["langchain4j.ollama.modelName"] = ollamaModelName
        if (ollamaBaseUrl != null) cliParams["langchain4j.ollama.baseUrl"] = ollamaBaseUrl
        if (maxIterations != null) cliParams["langchain4j.maxIterations"] = maxIterations
        if (maxSeconds != null) cliParams["langchain4j.maxSeconds"] = maxSeconds
        if (designValidation != null) cliParams["langchain4j.designValidation"] = designValidation
        if (cliLanguage != null) cliParams["language"] = cliLanguage

        // Load base configuration
        val baseConfig = PlantumlManager.Configuration.load(project, cliParams.toMap())

        // Apply CLI parameter overrides
        var config = baseConfig
        if (llmModel != null) {
            config = config.copy(langchain4j = config.langchain4j.copy(model = llmModel))
        }
        if (ollamaModelName != null) {
            config =
                config.copy(
                    langchain4j =
                        config.langchain4j.copy(
                            ollama =
                                config.langchain4j.ollama.copy(
                                    modelName = ollamaModelName,
                                ),
                        ),
                )
        }
        if (ollamaBaseUrl != null) {
            config =
                config.copy(
                    langchain4j =
                        config.langchain4j.copy(
                            ollama =
                                config.langchain4j.ollama.copy(
                                    baseUrl = ollamaBaseUrl,
                                ),
                        ),
                )
        }
        if (maxIterations != null) {
            config =
                config.copy(
                    langchain4j =
                        config.langchain4j.copy(
                            maxIterations = maxIterations,
                        ),
                )
        }
        if (maxSeconds != null) {
            config =
                config.copy(
                    langchain4j =
                        config.langchain4j.copy(
                            maxSeconds = maxSeconds,
                        ),
                )
        }
        if (designValidation != null) {
            config =
                config.copy(
                    langchain4j =
                        config.langchain4j.copy(
                            designValidation = designValidation,
                        ),
                )
        }

        return config
    }

    /**
     * Processes a single `.prompt` file through the complete generation pipeline.
     *
     * **Steps**:
     * 1. Reads prompt content from file
     * 2. Calls LLM via [DiagramProcessor.processPrompt] (max [maxIterations])
     * 3. Validates PlantUML syntax
     * 4. Generates PNG image
     * 5. Requests LLM validation with scoring (if enabled in config)
     * 6. Saves diagram to RAG training directory
     * 7. Deletes the processed prompt file
     *
     * @param promptFile The `.prompt` file to process
     * @param config PlantUML configuration with output directories and settings
     * @param diagramProcessor Service for LLM-based diagram generation
     */
    private fun processSinglePrompt(
        promptFile: File,
        config: plantuml.PlantumlConfig,
        diagramProcessor: DiagramProcessor,
        resolver: TranslationResolver,
        language: String,
    ) {
        logger.lifecycle(PlantumlMessages.format("generate.processing_prompt", lang, promptFile.name))

        // Read the prompt content
        val promptContent = promptFile.readText()

        // Process through LLM interaction loop (max 5 iterations)
        val maxIterations =
            project.findProperty("plantuml.langchain4j.maxIterations") as? Int
                ?: config.langchain4j.maxIterations

        val diagram =
            try {
                diagramProcessor.processPrompt(promptContent, maxIterations, logger, resolver, language)
            } catch (e: IllegalStateException) {
                logger.lifecycle(PlantumlMessages.format("generate.error", lang, e.message ?: "Unknown error"))
                throw e
            }

        if (diagram != null) {
            // Validate PlantUML syntax
            logger.lifecycle(PlantumlMessages.get("generate.validating", lang))
            val validationResult = diagramProcessor.plantumlService.validateSyntax(diagram.plantuml.code)

            if (validationResult is SyntaxValidationResult.Invalid) {
                logger.lifecycle(PlantumlMessages.get("generate.validation_errors", lang))
                logger.lifecycle(PlantumlMessages.format("generate.validation_error", lang, validationResult.errorMessage))
                logger.lifecycle(PlantumlMessages.format("generate.validation_stack", lang, validationResult.stackTrace))
                // In a real implementation, we would send this back to LLM for correction
                // For now, we'll continue with the processing
            }

            // Generate image from valid diagrams
            logger.lifecycle(PlantumlMessages.get("generate.generating_image", lang))
            val imagesDir = project.file(config.output.images)
            try {
                imagesDir.mkdirs()
                val imageFile = File(imagesDir, "${promptFile.nameWithoutExtension}.${config.output.format}")

                // Generate actual PlantUML image
                diagramProcessor.plantumlService.generateImage(diagram.plantuml.code, imageFile)

                // PLT-CR3-2 — probe the produced artifact: generateImage silently
                // writes its textual fallback into the image on failure (a non-empty
                // file that is not an image = a "white" diagram). Surface it.
                val verdict =
                    DiagramOutputProbe.probe(
                        imageFile.readBytes(),
                        diagram.plantuml.code,
                        diagramProcessor.plantumlService.syntaxValidator(),
                    )
                if (verdict !is DiagramOutputVerdict.Rendered) {
                    val reason =
                        when (verdict) {
                            is DiagramOutputVerdict.EmptyImage -> "empty image"
                            is DiagramOutputVerdict.NotAnImage -> verdict.message
                            is DiagramOutputVerdict.InvalidSyntax -> verdict.message
                            is DiagramOutputVerdict.Rendered -> ""
                        }
                    logger.lifecycle("[plantuml] Diagram output probe failed for ${imageFile.name}: $reason")
                }
            } catch (e: Exception) {
                logger.lifecycle(PlantumlMessages.format("generate.image_warning", lang, e.message ?: "Unknown error"))
            }

            // Request LLM validation with scoring (call once, reuse result)
            var validation: plantuml.ValidationFeedback? = null
            if (config.langchain4j.validation) {
                logger.lifecycle(PlantumlMessages.get("generate.llm_validation", lang))
                validation = diagramProcessor.validateDiagram(diagram)

                // Save validation feedback using Jackson serialization
                val validationsDir = project.file(config.output.validations)
                validationsDir.mkdirs()
                val validationFile = File(validationsDir, "${promptFile.nameWithoutExtension}.json")
                val validationData =
                    mapOf(
                        "prompt" to promptFile.name,
                        "score" to validation.score,
                        "feedback" to validation.feedback,
                        "recommendations" to validation.recommendations,
                    )
                validationFile.writeText(
                    objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(validationData),
                )
            }

            // Save valid diagrams for RAG training
            logger.lifecycle(PlantumlMessages.get("generate.collecting_rag", lang))
            try {
                val ragDir = project.file(config.output.rag)
                ragDir.mkdirs()
                val diagramFile = File(ragDir, "${promptFile.nameWithoutExtension}.puml")
                diagramFile.writeText(diagram.plantuml.code)
            } catch (e: Exception) {
                logger.lifecycle(PlantumlMessages.format("generate.rag_warning", lang, e.message ?: "Unknown error"))
            }

            // Save diagram YAML to diagrams directory for incremental tracking
            try {
                val diagDir = project.file(config.output.diagrams)
                diagDir.mkdirs()
                val sanitized = promptFile.nameWithoutExtension.replace("[^a-zA-Z0-9._-]".toRegex(), "_")
                val diagYamlFile = File(diagDir, "$sanitized.yml")
                val diagData =
                    mapOf(
                        "plantuml" to
                            mapOf(
                                "code" to diagram.plantuml.code,
                                "description" to diagram.plantuml.description,
                            ),
                        "status" to "success",
                    )
                diagYamlFile.writeText(
                    objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(diagData),
                )
            } catch (e: Exception) {
                logger.lifecycle(PlantumlMessages.format("generate.rag_warning", lang, e.message ?: "Unknown error"))
            }
        } else {
            logger.lifecycle(PlantumlMessages.format("generate.max_iterations", lang, maxIterations))
            promptFile.delete()
            throw RuntimeException(PlantumlMessages.format("generate.failed_max_attempts", lang, maxIterations))
        }

        promptFile.delete()

        logger.lifecycle(PlantumlMessages.format("generate.completed", lang, promptFile.name))
    }

    /**
     * Cleans up partial output files when an error occurs.
     */
    private fun cleanupPartialOutputs() {
        try {
            val buildRoot =
                project.layout.buildDirectory
                    .get()
                    .asFile
            val buildDir = File(buildRoot, "plantuml-plugin")
            if (buildDir.exists()) {
                logger.lifecycle(PlantumlMessages.format("generate.cleaning", lang, buildDir.absolutePath))
                buildDir.deleteRecursively()
                logger.lifecycle(PlantumlMessages.get("generate.cleanup_complete", lang))
            }
        } catch (e: Exception) {
            logger.warn(PlantumlMessages.format("generate.cleanup_failed", lang, e.message ?: "Unknown error"))
        }
    }
}
