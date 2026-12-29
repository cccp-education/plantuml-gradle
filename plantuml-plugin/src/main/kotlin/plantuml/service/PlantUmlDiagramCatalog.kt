package plantuml.service

/**
 * Official PlantUML diagram syntaxes — the `@start<token>` / `@end<token>`
 * families listed by the PlantUML documentation (UML and non-UML diagrams):
 * <https://plantuml.com/> (section “Supported UML Diagrams” and “Supported
 * Non-UML Diagrams”), one documentation URL per family.
 *
 * The deterministic audit matches **any** `@start(\w+)` / `@end(\w+)` pair, so a
 * future PlantUML family is still parsed (coverage is generic); this catalog only
 * labels the block for the report and pins the official reference of each family
 * so the parser never silently narrows the spectrum to `@startuml` only.
 *
 * A `@start<token>` missing here is reported as `unknown` but is **never**
 * rejected by the syntax gate on that ground: it is evaluated by PlantUML like
 * every other block.
 */
public object PlantUmlDiagramCatalog {
    public data class DiagramSyntax(
        val token: String,
        val name: String,
        val documentation: String,
    )

    public val SYNTAXES: List<DiagramSyntax> =
        listOf(
            DiagramSyntax(
                "uml",
                "UML (sequence, use case, class, object, activity, component, deployment, state, timing)",
                "https://plantuml.com/",
            ),
            DiagramSyntax("mindmap", "MindMap", "https://plantuml.com/mindmap-diagram"),
            DiagramSyntax("wbs", "Work Breakdown Structure", "https://plantuml.com/wbs-diagram"),
            DiagramSyntax("gantt", "Gantt", "https://plantuml.com/gantt-diagram"),
            DiagramSyntax("json", "JSON data", "https://plantuml.com/json"),
            DiagramSyntax("yaml", "YAML data", "https://plantuml.com/yaml"),
            DiagramSyntax("salt", "Salt wireframe / UI mockup", "https://plantuml.com/salt"),
            DiagramSyntax("ditaa", "Ditaa", "https://plantuml.com/ditaa"),
            DiagramSyntax("math", "AsciiMath", "https://plantuml.com/ascii-math"),
            DiagramSyntax("latex", "JLaTeXMath", "https://plantuml.com/ascii-math"),
            DiagramSyntax("files", "Files tree", "https://plantuml.com/files-diagram"),
            DiagramSyntax("chen", "Entity Relationship (Chen notation)", "https://plantuml.com/er-diagram"),
            DiagramSyntax("ie", "Information Engineering", "https://plantuml.com/ie-diagram"),
            DiagramSyntax("chronology", "Chronology", "https://plantuml.com/chronology-diagram"),
            DiagramSyntax("nwdiag", "Network (nwdiag)", "https://plantuml.com/nwdiag"),
            DiagramSyntax("regex", "Regex", "https://plantuml.com/regex"),
            DiagramSyntax("ebnf", "EBNF", "https://plantuml.com/ebnf"),
            DiagramSyntax("archimate", "Archimate", "https://plantuml.com/archimate-diagram"),
            DiagramSyntax("git", "Git graph", "https://plantuml.com/git-diagram"),
            DiagramSyntax("chart", "Chart", "https://plantuml.com/chart-diagram"),
            DiagramSyntax("dot", "Graphviz DOT", "https://plantuml.com/graphviz-dot"),
        )

    private val BY_TOKEN: Map<String, DiagramSyntax> = SYNTAXES.associateBy { it.token.lowercase() }

    private val START = Regex("""(?m)^\s*@start(\w+)\b""")

    /** The documented family for [token], or `null` for a family not yet listed here. */
    public fun of(token: String?): DiagramSyntax? = token?.lowercase()?.let(BY_TOKEN::get)

    /** The first `@start<token>` token of [plantumlCode], or `null`. */
    public fun firstToken(plantumlCode: String): String? = START.find(plantumlCode)?.groupValues?.get(1)

    /** Human label of [plantumlCode]'s family (documented name, else `@start<token>`). */
    public fun label(plantumlCode: String): String {
        val token = firstToken(plantumlCode) ?: return "PlantUML"
        return of(token)?.name ?: "@start$token (undocumented in the catalog)"
    }
}
