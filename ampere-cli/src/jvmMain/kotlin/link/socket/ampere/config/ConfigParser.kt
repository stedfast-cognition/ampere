package link.socket.ampere.config

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * Parser for Ampere YAML configuration files.
 *
 * A key either means something or fails the load by name (AMPR-558): an unknown key, an
 * `apiKey`, a `model-overrides:` section that cannot be applied, and a `team` role's `model`
 * or `effort` that names nothing (AMPR-557) are all refused.
 *
 * Example usage:
 * ```kotlin
 * val config = ConfigParser.parse(File("ampere.yaml"))
 * val team = config.toTeamConfig()
 * ```
 */
object ConfigParser {

    private val yaml = Yaml(
        configuration = YamlConfiguration(
            strictMode = true,  // A misspelt key must not read as applied
        )
    )

    /**
     * Parse an Ampere configuration from a YAML file.
     *
     * @param file The YAML configuration file
     * @return Parsed configuration
     * @throws IllegalArgumentException if file doesn't exist or is invalid
     */
    fun parse(file: File): AmpereConfig {
        require(file.exists()) { "Configuration file not found: ${file.absolutePath}" }
        require(file.canRead()) { "Cannot read configuration file: ${file.absolutePath}" }

        val content = file.readText()
        val config = parse(content).copy(sourceFile = file)

        // An AgentFactory falls back to the bundled catalogue when its source fails to load, so
        // an override naming an unknown model or rung has to be refused here or not at all.
        runBlocking { modelDescriptorSource(config)?.load()?.getOrThrow() }

        return config
    }

    /**
     * Parse an Ampere configuration from a YAML string.
     *
     * @param content YAML content
     * @return Parsed configuration
     */
    fun parse(content: String): AmpereConfig {
        val config = yaml.decodeFromString(AmpereConfig.serializer(), content)
        require(!config.ai.hasApiKey()) { API_KEY_REFUSED }
        config.team.forEach { agent -> requireRoleModel(config.ai, agent) }
        return config
    }

    /** Converts the role's model the way the CLI will, so what passes here can be honoured. */
    private fun requireRoleModel(ai: AIProviderConfig, agent: AgentConfig) {
        try {
            ConfigConverter.toRoleConfiguration(ai, agent)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException(
                "Role '${agent.role}' cannot run on model '${agent.model}': ${e.message}",
                e,
            )
        }
    }

    private fun AIProviderConfig.hasApiKey(): Boolean = apiKey != null || backups.any { it.hasApiKey() }

    /**
     * Validate a configuration without fully parsing it.
     * Returns a list of validation errors, or empty list if valid.
     */
    fun validate(file: File): List<String> {
        val errors = mutableListOf<String>()

        if (!file.exists()) {
            errors.add("Configuration file not found: ${file.absolutePath}")
            return errors
        }

        try {
            val config = parse(file)
            errors.addAll(validateConfig(config))
        } catch (e: Exception) {
            errors.add("Failed to parse configuration: ${e.message}")
        }

        return errors
    }

    private fun validateConfig(config: AmpereConfig): List<String> {
        val errors = mutableListOf<String>()

        // Validate AI provider
        if (config.ai.provider !in SUPPORTED_PROVIDERS) {
            errors.add("Unknown AI provider '${config.ai.provider}'. Supported: ${SUPPORTED_PROVIDERS.joinToString()}")
        }

        // Validate model for provider
        errors.addAll(validateModel(config.ai))

        // Validate team roles
        config.team.forEach { agent ->
            if (agent.role !in SUPPORTED_ROLES) {
                errors.add("Unknown role '${agent.role}'. Supported: ${SUPPORTED_ROLES.joinToString()}")
            }

            // Validate personality values
            agent.personality?.let { p ->
                if (p.directness !in 0.0..1.0) errors.add("directness must be between 0.0 and 1.0")
                if (p.creativity !in 0.0..1.0) errors.add("creativity must be between 0.0 and 1.0")
                if (p.thoroughness !in 0.0..1.0) errors.add("thoroughness must be between 0.0 and 1.0")
                if (p.formality !in 0.0..1.0) errors.add("formality must be between 0.0 and 1.0")
                if (p.riskTolerance !in 0.0..1.0) errors.add("risk-tolerance must be between 0.0 and 1.0")
            }
        }

        // Validate backup providers recursively
        config.ai.backups.forEachIndexed { index, backup ->
            if (backup.provider !in SUPPORTED_PROVIDERS) {
                errors.add("Unknown provider '${backup.provider}' in backup[$index]")
            }
            if (backup.provider == OPENROUTER) {
                errors.addAll(validateModel(backup).map { error -> "backup[$index]: $error" })
            }
        }

        // Validate MCP server configurations
        config.mcp?.servers?.forEachIndexed { index, server ->
            if (server.id.isBlank()) {
                errors.add("MCP server[$index]: 'id' must not be blank")
            }
            if (server.protocol.lowercase() == REMOVED_SSE_PROTOCOL) {
                // Accepted until AMPR-514, and always behaved as http: say what to write instead.
                errors.add("MCP server '${server.id}': protocol 'sse' was removed; it never had its own transport and always behaved as 'http'. Use 'http'")
            } else if (server.protocol.lowercase() !in SUPPORTED_MCP_PROTOCOLS) {
                errors.add("MCP server '${server.id}': unknown protocol '${server.protocol}'. Supported: ${SUPPORTED_MCP_PROTOCOLS.joinToString()}")
            }
            if (server.endpoint.isBlank()) {
                errors.add("MCP server '${server.id}': 'endpoint' must not be blank")
            }
            if (server.autonomy.lowercase() !in SUPPORTED_AUTONOMY_LEVELS) {
                errors.add("MCP server '${server.id}': unknown autonomy '${server.autonomy}'. Supported: ${SUPPORTED_AUTONOMY_LEVELS.joinToString()}")
            }
            if (server.timeoutMs <= 0) {
                errors.add("MCP server '${server.id}': 'timeout-ms' must be positive")
            }
        }

        return errors
    }

    /**
     * A model is read from its provider's table, or for `openrouter` — a route, not a
     * maker — from the table of the `maker` it names.
     */
    private fun validateModel(config: AIProviderConfig): List<String> {
        val makers = MODELS_BY_PROVIDER.keys.joinToString()
        val table = if (config.provider == OPENROUTER) {
            val maker = config.maker
                ?: return listOf("Provider '$OPENROUTER' requires a 'maker' field. Supported: $makers")
            if (maker !in MODELS_BY_PROVIDER) {
                return listOf("Unknown maker '$maker' for provider '$OPENROUTER'. Supported: $makers")
            }
            maker
        } else {
            config.provider
        }
        val models = MODELS_BY_PROVIDER[table]
        return if (models != null && config.model !in models) {
            listOf(
                "Unknown model '${config.model}' for provider '${config.provider}'. " +
                    "Supported: ${models.joinToString()}",
            )
        } else {
            emptyList()
        }
    }

    private const val API_KEY_REFUSED =
        "'apiKey' is not read by the CLI: remove it. The CLI uses the keys in local.properties at the " +
            "time it was built (anthropic_api_key, openai_api_key, google_api_key, openrouter_api_key)"

    private const val OPENROUTER = "openrouter"

    private val SUPPORTED_PROVIDERS = setOf("anthropic", "openai", "gemini", OPENROUTER)

    private val SUPPORTED_ROLES = setOf(
        "product-manager",
        "engineer",
        "qa-tester",
        "architect",
        "security-reviewer",
        "technical-writer",
    )

    private val SUPPORTED_MCP_PROTOCOLS = setOf("stdio", "http")

    private const val REMOVED_SSE_PROTOCOL = "sse"

    private val SUPPORTED_AUTONOMY_LEVELS = setOf(
        "ask-before-action",
        "act-with-notification",
        "fully-autonomous",
        "self-correcting",
    )

    private val MODELS_BY_PROVIDER = mapOf(
        "anthropic" to setOf(
            "fable-5.1",
            "opus-5.6", "opus-5.5", "opus-5", "opus-4.8", "opus-4.7", "opus-4.6", "opus-4.5",
            "sonnet-5.6", "sonnet-5.5", "sonnet-5", "sonnet-4.6",
            "haiku-5.5", "haiku-4.5",
        ),
        "openai" to setOf(
            "gpt-6-sol", "gpt-6-luna",
            "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna",
            "gpt-5.5", "gpt-5.4", "gpt-5.4-mini",
            "gpt-4.1", "gpt-4.1-mini",
            "gpt-4o", "gpt-4o-mini",
        ),
        "gemini" to setOf(
            "carbon-4", "pro-3.1-preview", "pro-3", "flash-3.8", "flash-3.6", "flash-3.5-lite",
            "flash-2.5-lite",
        ),
    )
}
