package link.socket.ampere.config

import java.io.File
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import link.socket.ampere.agents.domain.task.EffortLevel
import link.socket.ampere.agents.execution.executor.HarnessConfig

/**
 * Root configuration for an Ampere environment.
 *
 * [ConfigParser] refuses a key that no type here declares (AMPR-558), so a key the CLI reads
 * must be declared even when something else decodes it, as [modelOverrides] is.
 *
 * Example YAML:
 * ```yaml
 * ai:
 *   provider: anthropic
 *   model: sonnet-5
 *   backups:
 *     - provider: openai
 *       model: gpt-4.1
 *
 * team:
 *   - role: product-manager
 *     personality:
 *       directness: 0.8
 *   - role: engineer
 *     personality:
 *       creativity: 0.7
 *   - role: qa-tester
 *
 * goal: "Build a user authentication system"
 *
 * harnesses:
 *   opencode:
 *     binary: opencode
 * ```
 */
@Serializable
data class AmpereConfig(
    /** AI provider configuration */
    val ai: AIProviderConfig,

    /** Team composition - list of agents with their roles and personalities */
    val team: List<AgentConfig>,

    /** Optional initial goal for the team */
    val goal: String? = null,

    /**
     * Optional directory every agent's file writes are confined to (AMPR-300). Relative paths
     * resolve against the directory the CLI was started in. `--workspace` on the command line
     * overrides it; when neither is given the CLI uses its own working directory.
     */
    val workspace: String? = null,

    /** Optional MCP server configuration for external tool integration */
    val mcp: McpServersConfig? = null,

    /**
     * Coding harnesses bound behind the tools they name, keyed by name (AMPR-497). Each is an
     * ACP agent the CLI routes those tools to, working in [workspace]; see [HarnessConfig]
     * for an entry's fields. Empty, the default, routes nothing.
     */
    val harnesses: Map<String, HarnessConfig> = emptyMap(),

    /**
     * Re-rated models, keyed by model name (AMPR-558). Declared so the section parses and a
     * misspelt field in it is refused; what applies it is [modelDescriptorSource], which reads
     * the section from [sourceFile] itself.
     */
    @SerialName("model-overrides")
    val modelOverrides: Map<String, ModelOverrideConfig> = emptyMap(),

    /** The file this was parsed from; null when it was parsed from a string. Not a key. */
    @Transient
    val sourceFile: File? = null,
)

/**
 * The fields one `model-overrides:` entry may set. Their values are checked and applied by
 * `YamlModelDescriptorSource`, the one decoder of the section.
 */
@Serializable
data class ModelOverrideConfig(
    /** Capability tier: ZERO, ONE, TWO, THREE, or FOUR */
    val rung: String? = null,

    /** USD per normalized Watt (1 Watt = 1000 tokens) */
    @SerialName("cost-per-watt")
    val costPerWatt: Double? = null,

    /** Replaces the model's capability set */
    val capabilities: List<String>? = null,
)

/**
 * AI provider configuration.
 *
 * Supported providers: anthropic, openai, gemini, openrouter
 *
 * `openrouter` is a route rather than a maker: it reaches the same models through one
 * OpenRouter key, so it also takes a `maker` naming whose model table `model` is read from.
 *
 * Models are specified using human-friendly names:
 * - Anthropic: fable-5.1, opus-5.6, opus-5.5, opus-5, opus-4.8, opus-4.7, opus-4.6, opus-4.5, sonnet-5.6,
 *   sonnet-5.5, sonnet-5, sonnet-4.6, haiku-5.5, haiku-4.5
 * - OpenAI: gpt-6-sol, gpt-6-luna, gpt-5.6-sol, gpt-5.6-terra, gpt-5.6-luna, gpt-5.5, gpt-5.4, gpt-5.4-mini,
 *   gpt-4.1, gpt-4.1-mini, gpt-4o, gpt-4o-mini
 * - Gemini: carbon-4, pro-3.1-preview (alias: pro-3), flash-3.8, flash-3.6, flash-3.5-lite, flash-2.5-lite
 */
@Serializable
data class AIProviderConfig(
    /** Provider name: anthropic, openai, gemini, or openrouter */
    val provider: String,

    /** Model name (provider-specific; for openrouter, specific to [maker]) */
    val model: String,

    /** Required with provider openrouter: anthropic, openai, or gemini. Ignored otherwise. */
    val maker: String? = null,

    /**
     * Declared only to be refused by name: the library's loader reads this key from the same
     * file, and the CLI does not. [ConfigParser] fails the load when it is set.
     */
    val apiKey: String? = null,

    /** Optional fallback providers if primary fails */
    val backups: List<AIProviderConfig> = emptyList(),
)

/**
 * Agent configuration within a team.
 *
 * Supported roles:
 * - product-manager: Coordinates work and makes product decisions
 * - engineer: Writes production-quality code
 * - qa-tester: Tests code and finds bugs
 * - architect: Designs system architecture and APIs
 * - security-reviewer: Reviews code for security issues
 * - technical-writer: Creates documentation
 */
@Serializable
data class AgentConfig(
    /** Agent role identifier */
    val role: String,

    /** Optional personality configuration (uses defaults if not specified) */
    val personality: PersonalityConfig? = null,

    /**
     * The model this role runs on (AMPR-557), named as `ai.model` is and read under the `ai:`
     * provider. Null keeps the role's default. [ConfigParser] fails the load on an unknown name.
     */
    val model: String? = null,

    /** How much effort this role's calls ask for: low, medium, or high (AMPR-557) */
    val effort: EffortLevel? = null,
)

/**
 * Personality traits for an agent.
 * All values range from 0.0 to 1.0.
 *
 * Example:
 * ```yaml
 * personality:
 *   directness: 0.8        # 0=diplomatic, 1=very direct
 *   creativity: 0.7        # 0=conventional, 1=creative
 *   thoroughness: 0.6      # 0=concise, 1=thorough
 *   formality: 0.5         # 0=casual, 1=formal
 *   risk-tolerance: 0.3    # 0=conservative, 1=risk-taking
 * ```
 */
@Serializable
data class PersonalityConfig(
    /** How direct vs diplomatic (0=diplomatic, 1=very direct) */
    val directness: Double = 0.5,

    /** How creative vs conventional (0=conventional, 1=creative) */
    val creativity: Double = 0.5,

    /** How thorough vs concise (0=concise, 1=thorough) */
    val thoroughness: Double = 0.5,

    /** How formal vs casual (0=casual, 1=formal) */
    val formality: Double = 0.5,

    /** How risk-tolerant vs conservative (0=conservative, 1=risk-taking) */
    @SerialName("risk-tolerance")
    val riskTolerance: Double = 0.3,
)

/**
 * MCP servers configuration.
 *
 * Example YAML:
 * ```yaml
 * mcp:
 *   servers:
 *     - id: github
 *       name: GitHub CLI
 *       protocol: stdio
 *       endpoint: /usr/local/bin/github-mcp-server
 *       autonomy: act-with-notification
 *     - id: database
 *       name: Database Query Service
 *       protocol: http
 *       endpoint: https://db-mcp.example.com/api
 *       auth-token: secret-token
 *       autonomy: ask-before-action
 *       timeout-ms: 60000
 * ```
 */
@Serializable
data class McpServersConfig(
    /** List of MCP server configurations */
    val servers: List<McpServerConfigYaml> = emptyList(),
)

/**
 * Configuration for a single MCP server.
 *
 * @property id Unique identifier for this server (used for tool namespacing)
 * @property name Human-readable display name
 * @property protocol Transport protocol: stdio or http (Streamable HTTP)
 * @property endpoint Connection endpoint (path for stdio, URL for http)
 * @property authToken Optional authentication token for http
 * @property autonomy Required agent autonomy level for tools from this server
 * @property timeoutMs Request timeout in milliseconds (default: 30000)
 * @property autoReconnect Whether to auto-reconnect on connection loss
 */
@Serializable
data class McpServerConfigYaml(
    /** Unique identifier for this MCP server */
    val id: String,

    /** Human-readable display name */
    val name: String,

    /** Transport protocol: stdio or http */
    val protocol: String,

    /** Connection endpoint */
    val endpoint: String,

    /** Optional authentication token */
    @SerialName("auth-token")
    val authToken: String? = null,

    /** Required agent autonomy level */
    val autonomy: String = "act-with-notification",

    /** Request timeout in milliseconds */
    @SerialName("timeout-ms")
    val timeoutMs: Long = 30_000,

    /** Whether to auto-reconnect on connection loss */
    @SerialName("auto-reconnect")
    val autoReconnect: Boolean = false,
)
