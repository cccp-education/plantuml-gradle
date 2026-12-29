package plantuml

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.io.File
import java.util.regex.Pattern.compile

/**
 * Loads and processes PlantUML plugin configuration from YAML files.
 *
 * Supports environment variable substitution using ${VAR_NAME} syntax.
 */
public object ConfigLoader {
    @Suppress("RegExpRedundantEscape")
    private val ENV_VAR_PATTERN = compile("\\$\\{([^}]+)\\}")
    private val MAPPER: ObjectMapper = ObjectMapper(YAMLFactory()).registerKotlinModule()

    /**
     * Loads configuration from a YAML file with environment variable resolution.
     *
     * @param configFile The YAML configuration file
     * @return The loaded PlantumlConfig with resolved environment variables
     */
    public fun load(configFile: File): PlantumlConfig =
        MAPPER.readValue(
            resolveEnvironmentVariables(configFile.readText()),
            PlantumlConfig::class.java,
        )

    /**
     * Resolves environment variables in YAML content.
     *
     * Replaces all occurrences of ${VAR_NAME} with the corresponding
     * environment variable value. If the variable is not found, the
     * original ${VAR_NAME} syntax is preserved.
     *
     * @param yamlContent The raw YAML content
     * @return The YAML content with resolved environment variables
     */
    public fun resolveEnvironmentVariables(yamlContent: String): String {
        val matcher = ENV_VAR_PATTERN.matcher(yamlContent)
        val result = StringBuffer()

        while (matcher.find()) {
            val varName = matcher.group(1)
            val envValue = System.getenv(varName)

            @Suppress("CanConvertToMultiDollarString")
            val replacement = envValue ?: "\${$varName}"
            matcher.appendReplacement(result, Regex.escapeReplacement(replacement))
        }
        matcher.appendTail(result)

        return result.toString()
    }
}
