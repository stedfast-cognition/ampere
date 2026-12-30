package link.socket.ampere.agents.domain.reasoning

import com.aallam.openai.api.chat.ChatChoice
import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.core.FinishReason
import com.aallam.openai.api.model.ModelId
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.test.runTest
import link.socket.ampere.agents.config.AgentConfiguration
import link.socket.ampere.agents.domain.state.AgentState
import link.socket.ampere.agents.domain.status.TaskStatus
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.domain.agent.bundled.WriteCodeAgent
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Gemini
import link.socket.ampere.domain.ai.provider.AIProvider_Google
import link.socket.ampere.llm.UpstreamLlmClient

/**
 * AMPR-564: a PERCEIVE or PLAN reply that ran into its output cap says so in the fallback,
 * naming the cap the call was made with, and any other unreadable reply keeps its old reason.
 */
class CutOffReplyTest {

    @Test
    fun `a cut-off PERCEIVE reply is named with the cap in force`() = runTest {
        val idea = perceive(TRUNCATED_INSIGHTS, FinishReason.Length, maxTokens = 321)

        assertEquals("Basic perception (fallback)", idea.name)
        assertContains(idea.description, "the reply was cut off at its cap of 321 tokens")
    }

    @Test
    fun `a cut-off PLAN reply is named with the cap in force`() = runTest {
        val step = plan(TRUNCATED_PLAN, FinishReason.Length, maxTokens = 654).tasks.single() as Task.Step

        assertContains(step.description, "the reply was cut off at its cap of 654 tokens")
    }

    @Test
    fun `a reply cut off before any text is named the same way`() = runTest {
        val idea = perceive(text = null, finishReason = FinishReason.Length, maxTokens = 321)
        val step = plan(text = null, finishReason = FinishReason.Length, maxTokens = 654).tasks.single() as Task.Step

        assertContains(idea.description, "cut off at its cap of 321 tokens")
        assertContains(step.description, "cut off at its cap of 654 tokens")
    }

    @Test
    fun `a malformed reply that finished normally keeps its old reason`() = runTest {
        val parserReason = runCatching { LLMResponseParser.parseJsonArray(TRUNCATED_INSIGHTS) }
            .exceptionOrNull()?.message.orEmpty().lineSequence().first()
        val idea = perceive(TRUNCATED_INSIGHTS, FinishReason.Stop, maxTokens = 321)
        val step = plan(TRUNCATED_PLAN, FinishReason.Stop, maxTokens = 654).tasks.single() as Task.Step

        assertContains(idea.description, "Evaluation failed: $parserReason")
        assertContains(step.description, "Plan generation failed: ")
        assertFalse("cut off" in idea.description, idea.description)
        assertFalse("cut off" in step.description, step.description)
    }

    @Test
    fun `a readable reply is used whatever its finish reason`() = runTest {
        val idea = perceive("""[{"observation": "a", "implication": "b"}]""", FinishReason.Length, maxTokens = 321)

        assertEquals("a → b", idea.description)
    }

    private suspend fun perceive(text: String?, finishReason: FinishReason, maxTokens: Int): Idea =
        PerceptionEvaluator(serviceAnswering(text, finishReason), maxTokens).evaluate(
            perception = Perception(currentState = AgentState(), ideas = emptyList()),
            agentRole = "Engineer",
        )

    private suspend fun plan(text: String?, finishReason: FinishReason, maxTokens: Int): Plan =
        PlanGenerator(serviceAnswering(text, finishReason), maxTokens).generate(
            task = Task.Step(id = "task-1", status = TaskStatus.Pending, description = "Add a retry"),
            ideas = emptyList(),
            agentRole = "Engineer",
        )

    private fun serviceAnswering(text: String?, finishReason: FinishReason) = AgentLLMService(
        AgentConfiguration(
            agentDefinition = WriteCodeAgent,
            aiConfiguration = AIConfiguration_Default(AIProvider_Google, AIModel_Gemini.Flash_3_6),
            upstreamLlmClient = object : UpstreamLlmClient {
                override suspend fun call(
                    request: ChatCompletionRequest,
                    configuration: AIConfiguration,
                ): ChatCompletion = ChatCompletion(
                    id = "cut-off-test",
                    created = 0L,
                    model = ModelId(configuration.model.name),
                    choices = listOf(
                        ChatChoice(
                            index = 0,
                            message = ChatMessage(role = ChatRole.Assistant, content = text),
                            finishReason = finishReason,
                        ),
                    ),
                )
            },
        ),
    )

    private companion object {
        const val TRUNCATED_INSIGHTS = """[{"observation": "a", "implication": "b"}, {"observation": "the upl"""
        const val TRUNCATED_PLAN = """{"steps": [{"description": "Read the uploader"}, {"description": "Add a re"""
    }
}
