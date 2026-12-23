package link.socket.ampere.agents.domain.reasoning

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import link.socket.ampere.agents.config.AgentConfiguration
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.agents.domain.status.TaskStatus
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.domain.agent.bundled.WriteCodeAgent
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Gemini
import link.socket.ampere.domain.ai.provider.AIProvider_Google
import link.socket.ampere.llm.UpstreamRefusal
import link.socket.ampere.llm.UpstreamRefusedException

/**
 * AMPR-520: what PLAN answers when the transport refused its call. The fallback plan is one
 * step that is itself a model call, so it is only an answer when another call may be accepted.
 */
class PlanGeneratorRefusalTest {

    private val task = Task.Step(id = "task-1", status = TaskStatus.Pending, description = "Add a retry")

    @Test
    fun `a refusal no retry can help ends planning with no fallback step`() = runTest {
        val refusal = UpstreamRefusal(retryCanHelp = false, code = "insufficient_credit", status = 402)

        val plan = planning { throw UpstreamRefusedException(refusal, "no credit") }

        assertIs<Plan.ForTask>(plan)
        assertTrue(plan.tasks.isEmpty())
        assertEquals(refusal, plan.refusal)
    }

    @Test
    fun `a refusal a retry can help keeps the fallback plan and says why`() = runTest {
        val refusal = UpstreamRefusal(retryCanHelp = true, code = "rate_limit_exceeded", status = 429)

        val plan = planning { throw UpstreamRefusedException(refusal, "slow down") }

        assertEquals(1, plan.tasks.size)
        assertEquals(refusal, plan.refusal)
    }

    @Test
    fun `any other failure keeps the fallback plan and carries no refusal`() = runTest {
        val plan = planning { error("connection reset") }

        assertEquals(1, plan.tasks.size)
        assertNull(plan.refusal)
    }

    @Test
    fun `executing a refused plan is a failure that carries the refusal`() = runTest {
        val refusal = UpstreamRefusal(retryCanHelp = false, code = "insufficient_credit", status = 402)

        val result = PlanExecutor(executorId = "refused-plan-test").execute(
            plan = Plan.ForTask(task = task, refusal = refusal),
            priorResults = emptyList(),
        ) { _, _ -> error("a refused plan has no step to run") }

        val failure = assertIs<ExecutionOutcome.NoChanges.Failure>(result.outcome)
        assertEquals(refusal, failure.refusal)
        assertTrue("insufficient_credit" in failure.message, failure.message)
    }

    private suspend fun planning(answer: () -> String): Plan = PlanGenerator(
        AgentLLMService(
            agentConfiguration = AgentConfiguration(
                agentDefinition = WriteCodeAgent,
                aiConfiguration = AIConfiguration_Default(AIProvider_Google, AIModel_Gemini.Flash_2_5),
                llmProvider = { answer() },
            ),
        ),
    ).generate(task = task, ideas = emptyList(), agentRole = "Engineer")
}
