package plantuml

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.model.ObjectFactory
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import javax.inject.Inject

/**
 * Main entry point for the PlantUML Gradle plugin.
 *
 * This plugin processes PlantUML diagrams using AI assistance with LangChain4j.
 * It watches prompt files, generates diagrams through LLM interaction, validates
 * syntax, and produces images from valid diagrams.
 */
public class PlantumlPlugin : Plugin<Project> {
    /** Applies the plugin by registering tasks and configuring extensions. */
    override fun apply(project: Project) {
        with(project) {
            extensions.create("plantuml", PlantumlExtension::class.java)

            PlantumlManager.Tasks.registerTasks(this)

            project.tasks.register("docs") {
                val lang = PlantumlManager.resolveLanguage(project)
                it.group = PlantumlMessages.get("task.docs.group", lang)
                it.description = PlantumlMessages.get("task.docs.description", lang)
                it.dependsOn("generateKnowledgeGraphDiagram")
                it.dependsOn("generateDiagramDocs")
                it.dependsOn("generatePlantumlDiagrams")
                it.finalizedBy("validatePlantumlSyntax")
            }
        }
    }

    /**
     * DSL extension for the plantuml plugin.
     *
     * Usage in build.gradle.kts:
     * ```
     * plantuml {
     *     configPath = file("plantuml-context.yml").absolutePath
     * }
     * ```
     */
    public open class PlantumlExtension
        @Inject
        constructor(
            objects: ObjectFactory,
        ) {
            public val configPath: Property<String> = objects.property(String::class.java)
            public val language: Property<String> = objects.property(String::class.java)
            public val supportedLanguages: ListProperty<String> = objects.listProperty(String::class.java)
        }
}
