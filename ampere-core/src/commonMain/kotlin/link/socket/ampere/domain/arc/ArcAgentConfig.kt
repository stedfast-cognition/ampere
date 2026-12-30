package link.socket.ampere.domain.arc

import kotlinx.serialization.Serializable
import link.socket.ampere.agents.domain.routing.capability.CapabilityRung
import link.socket.ampere.agents.domain.task.ExecutionAssignment
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.model.AIModel_Gemini
import link.socket.ampere.domain.ai.model.AIModel_OnDevice
import link.socket.ampere.domain.ai.model.AIModel_OpenAI
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.domain.ai.provider.AIProvider_Google
import link.socket.ampere.domain.ai.provider.AIProvider_OnDevice
import link.socket.ampere.domain.ai.provider.AIProvider_OpenAI

@Serializable
data class ArcAgentConfig(
    val role: String,
    val sparks: List<String> = emptyList(),
    /**
     * Per-step capability-rung floor (AMPR-232).
     *
     * Declares the minimum rung the model backing this Arc step must clear.
     * Propagated by the Arc agent spawner (`ChargePhase`) into the spawned
     * agent's `AgentDefinition.minimumRung`, where
     * [AgentLLMService][link.socket.ampere.agents.domain.reasoning.AgentLLMService]
     * merges it into the `RoutingContext` and the relay refuses to route below it.
     *
     * Composes with [ArcConfig.minimumRung] as the *stricter* of the two — see
     * [minimumRungFor]. Floors only ever raise: null declares no floor and leaves
     * the step on its configured model.
     *
     * A floor below [CapabilityRung.ONE] is refused at construction, so a manifest
     * that declares one fails where it is decoded rather than when the step runs
     * (AMPR-459): the step runs the PROPEL loop, and rung ZERO serves display text
     * only (AMPR-372). See [requireArcFloor].
     */
    val minimumRung: CapabilityRung? = null,
    /**
     * The model this role runs on and the effort its calls ask for (AMPR-557). Null, or a
     * null half, leaves that half to the run's own default.
     *
     * [ExecutionAssignment.model] is a bundled model's wire name
     * ([AIModel.name][link.socket.ampere.domain.ai.model.AIModel.name], `claude-opus-5-6`).
     * Charge resolves it once, before it builds any agent, and fails naming this role when
     * the name is unknown or the model is unrated or below the floor in force
     * ([minimumRungFor]). A role that names a model runs on that model, so the floor is a
     * check here and never routes the role to another one.
     */
    val execution: ExecutionAssignment? = null,
    /**
     * What this role is told, in words (AMPR-559): the text that tells apart two roles that
     * share a role spark, as `code` and `qa` do. Null, the default, says nothing.
     *
     * Read only when the Arc runs as a hosted run, where it is the first thing on the role's
     * seat ([rolePrompts]). An [AmpereRuntime] run does not read it.
     */
    val instructions: String? = null,
) {
    init {
        requireArcFloor(minimumRung) { "Arc step '$role'" }
    }
}

/**
 * The configuration that reaches the bundled model whose wire name is [name], directly at its
 * maker, or null when no bundled model has that name (AMPR-557). The match is exact, and a
 * model its maker has shut down is not in the lists this reads.
 */
internal fun bundledModelConfiguration(name: String): AIConfiguration? =
    listOf(
        AIProvider_Anthropic to AIModel_Claude.ALL_MODELS,
        AIProvider_Google to AIModel_Gemini.ALL_MODELS,
        AIProvider_OpenAI to AIModel_OpenAI.ALL_MODELS,
        AIProvider_OnDevice to AIModel_OnDevice.ALL_MODELS,
    ).firstNotNullOfOrNull { (provider, models) ->
        models.firstOrNull { it.name == name }?.let { AIConfiguration_Default(provider, it) }
    }
