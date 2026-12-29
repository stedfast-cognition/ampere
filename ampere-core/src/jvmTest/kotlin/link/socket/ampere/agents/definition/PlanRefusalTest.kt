package link.socket.ampere.agents.definition

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import link.socket.ampere.agents.config.AgentActionAutonomy
import link.socket.ampere.agents.definition.code.CodeState
import link.socket.ampere.agents.domain.cognition.CognitiveAffinity
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.agents.domain.outcome.StepOutcome
import link.socket.ampere.agents.domain.reasoning.Plan
import link.socket.ampere.agents.domain.status.TaskStatus
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.agents.execution.executor.FunctionExecutor
import link.socket.ampere.agents.execution.request.ExecutionContext
import link.socket.ampere.agents.execution.request.ExecutionRequest
import link.socket.ampere.agents.execution.tools.FunctionTool
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.llm.UpstreamRefusal
import link.socket.ampere.llm.UpstreamRefusedException

/**
 * AMPR-529: [AutonomousAgent.executePlan]'s walk ends at a step whose model call was refused
 * for good, and that refusal is the plan's outcome.
 *
 * The first two steps of each plan nominate no tool, so each is one model call; the third is a
 * tool with no generated parameters, so whether it was dispatched says whether the walk went on.
 *
 * `runBlocking` rather than `runTest`: the agent's phase lambdas hop to the IO dispatcher
 * inside `withTimeout`, which a virtual clock walks straight past.
 */
class PlanRefusalTest {

    private val modelCalls = CopyOnWriteArrayList<String>()
    private val dispatched = CopyOnWriteArrayList<ExecutionRequest<*>>()

    @Test
    fun `a step refused for good ends the walk with the refusal`() {
        val outcome = walk(first = { "decided" }, second = { refuse(FINAL) })

        assertEquals(2, modelCalls.size)
        assertTrue(dispatched.isEmpty(), "the third step is never dispatched")
        assertEquals(FINAL, assertIs<ExecutionOutcome.NoChanges.Failure>(outcome).refusal)
    }

    @Test
    fun `the refusal is the outcome whatever failed before it`() {
        val outcome = walk(first = { error("the connection dropped") }, second = { refuse(FINAL) })

        assertEquals(2, modelCalls.size, "an ordinary failure does not end the walk")
        assertTrue(dispatched.isEmpty())
        assertEquals(FINAL, assertIs<ExecutionOutcome.NoChanges.Failure>(outcome).refusal)
    }

    @Test
    fun `a refusal a retry can help walks every step and reaches the next one typed`() {
        val outcome = walk(first = { "decided" }, second = { refuse(PASSING) })

        val handed = dispatched.single().priorResults
        assertIs<StepOutcome.Success>(handed[0])
        assertEquals(PASSING, assertIs<StepOutcome.Failure>(handed[1]).refusal)
        assertEquals(PASSING, assertIs<ExecutionOutcome.NoChanges.Failure>(outcome).refusal)
        assertNull(outcome.finalRefusal)
    }

    private fun walk(first: () -> String, second: () -> String) = runBlocking {
        agent { prompt -> if ("Step to carry out: $FIRST" in prompt) first() else second() }
            .executePlan(
                Plan.ForTask(
                    task = step("parent", "ship the note"),
                    tasks = listOf(
                        step("step-1", FIRST),
                        step("step-2", SECOND),
                        step("step-3", "record the answer", toolId = RECORD_TOOL),
                    ),
                    estimatedComplexity = 3,
                ),
            )
    }

    private fun refuse(refusal: UpstreamRefusal): Nothing =
        throw UpstreamRefusedException(refusal, "the transport refused the call")

    private fun step(id: String, description: String, toolId: String? = null) = Task.Step(
        id = id,
        status = TaskStatus.Pending,
        description = description,
        toolId = toolId,
    )

    private fun agent(answer: (String) -> String): SparkBasedAgent<CodeState> = SparkBasedAgent(
        agentId = "plan-refusal-agent",
        cognitiveAffinity = CognitiveAffinity.ANALYTICAL,
        initialState = CodeState.blank,
        _additionalTools = setOf(recordTool()),
        _aiConfiguration = AIConfiguration_Default(
            provider = AIProvider_Anthropic,
            model = AIModel_Claude.Sonnet_5,
        ),
        _llmProvider = { prompt ->
            modelCalls += prompt
            answer(prompt)
        },
        _executor = FunctionExecutor.create(),
    )

    private fun recordTool(): FunctionTool<ExecutionContext.NoChanges> = FunctionTool(
        id = RECORD_TOOL,
        name = "Record",
        description = "records its requests",
        requiredAgentAutonomy = AgentActionAutonomy.FULLY_AUTONOMOUS,
        executionFunction = { request ->
            dispatched += request
            val now = Clock.System.now()
            ExecutionOutcome.NoChanges.Success(
                executorId = request.context.executorId,
                ticketId = request.context.ticket.id,
                taskId = request.context.task.id,
                executionStartTimestamp = now,
                executionEndTimestamp = now,
                message = "recorded",
            )
        },
    )

    private companion object {
        const val FIRST = "decide the approach"
        const val SECOND = "draft the note"
        const val RECORD_TOOL = "record"

        val FINAL = UpstreamRefusal(retryCanHelp = false, code = "insufficient_credit", status = 402)
        val PASSING = UpstreamRefusal(retryCanHelp = true, code = "rate_limit_exceeded", status = 429)
    }
}
