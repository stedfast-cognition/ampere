package link.socket.ampere.agents.domain.reasoning

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Instant
import link.socket.ampere.agents.config.AgentConfiguration
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.domain.agent.bundled.WriteCodeAgent
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Gemini
import link.socket.ampere.domain.ai.provider.AIProvider_Google
import link.socket.ampere.llm.UpstreamRefusal
import link.socket.ampere.llm.UpstreamRefusedException

/** AMPR-560: an evaluation that failed learned nothing, and says so. */
class OutcomeEvaluatorFailureTest {

    private val outcome = ExecutionOutcome.NoChanges.Success(
        executorId = "executor-1",
        ticketId = "ticket-1",
        taskId = "task-1",
        executionStartTimestamp = Instant.fromEpochMilliseconds(0),
        executionEndTimestamp = Instant.fromEpochMilliseconds(1),
        message = "done",
    )

    @Test
    fun `a refused model call yields no knowledge and carries the refusal`() = runTest {
        val refusal = UpstreamRefusal(retryCanHelp = false, code = "insufficient_credit", status = 402)

        val result = evaluating { throw UpstreamRefusedException(refusal, "no credit") }

        assertTrue(result.knowledge.isEmpty())
        assertEquals(refusal, assertNotNull(result.failure).refusal)
    }

    @Test
    fun `any other failed call yields no knowledge and says why`() = runTest {
        val result = evaluating { error("connection reset") }

        assertTrue(result.knowledge.isEmpty())
        val failure = assertNotNull(result.failure)
        assertTrue("connection reset" in failure.reason, failure.reason)
        assertNull(failure.refusal)
    }

    @Test
    fun `an answer that cannot be read is a failed evaluation`() = runTest {
        val result = evaluating { "I could not find any patterns." }

        assertTrue(result.knowledge.isEmpty())
        assertNotNull(result.failure)
    }

    @Test
    fun `an evaluation that found nothing to learn is not a failure`() = runTest {
        val result = evaluating { "[]" }

        assertTrue(result.knowledge.isEmpty())
        assertNull(result.failure)
    }

    @Test
    fun `cancellation is rethrown`() = runTest {
        assertFailsWith<CancellationException> {
            evaluating { throw CancellationException("the run was cancelled") }
        }
    }

    private suspend fun evaluating(answer: () -> String): EvaluationResult = OutcomeEvaluator(
        AgentLLMService(
            agentConfiguration = AgentConfiguration(
                agentDefinition = WriteCodeAgent,
                aiConfiguration = AIConfiguration_Default(AIProvider_Google, AIModel_Gemini.Flash_3_6),
                llmProvider = { answer() },
            ),
        ),
    ).evaluate(outcomes = listOf(outcome), agentRole = "Engineer")
}
