package link.socket.ampere.domain.agent.bundled

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import link.socket.ampere.domain.ai.configuration.AIConfigurationFactory
import link.socket.ampere.domain.ai.model.AIModel
import link.socket.ampere.domain.ai.provider.AIProvider

/**
 * Holds the built-in agents to the bundled catalog (AMPR-530). A retired model leaves its
 * provider's `ALL_MODELS` but stays callable, so nothing at compile time stops an agent from
 * naming one, and `AIConfiguration_WithBackups` does not move past a call that is refused.
 */
class AgentListModelsTest {

    private val modelsByAgent: Map<String, List<Pair<AIProvider<*, *>, AIModel>>> =
        agentList.associate { agent ->
            agent.name to agent.suggestedAIConfigurationBuilder(AIConfigurationFactory).getAvailableModels()
        }

    @Test
    fun `every model a built-in agent names is still in its provider's catalog`() {
        assertEquals(agentList.size, modelsByAgent.size)
        val missing = modelsByAgent.flatMap { (agent, models) ->
            assertTrue(models.isNotEmpty(), "$agent names no model")
            models
                .filterNot { (provider, model) -> model in provider.availableModels }
                .map { (_, model) -> "$agent: ${model.name}" }
        }
        assertEquals(emptyList(), missing)
    }

    @Test
    fun `no built-in agent names one model twice`() {
        val repeated = modelsByAgent.filterValues { models ->
            models.distinctBy { (_, model) -> model.name }.size != models.size
        }
        assertEquals(emptySet(), repeated.keys)
    }

    @Test
    fun `every built-in agent but Media can fall back across three providers`() {
        val fewer = modelsByAgent.filterValues { models ->
            models.distinctBy { (provider, _) -> provider.id }.size < 3
        }
        // Media lists three Gemini models and no other provider.
        assertEquals(setOf(MediaAgent.name), fewer.keys)
    }
}
