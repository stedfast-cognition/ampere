package link.socket.ampere.propel

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import link.socket.ampere.agents.config.AgentActionAutonomy
import link.socket.ampere.agents.domain.cognition.sparks.CognitivePhase
import link.socket.ampere.agents.domain.event.Event
import link.socket.ampere.agents.domain.event.PlanEvent
import link.socket.ampere.agents.domain.event.ProviderCallCompletedEvent
import link.socket.ampere.agents.domain.event.TaskEvent
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.agents.domain.outcome.StepOutcome
import link.socket.ampere.agents.domain.reasoning.Plan
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.agents.execution.request.ExecutionContext
import link.socket.ampere.agents.execution.request.ExecutionRequest
import link.socket.ampere.agents.execution.tools.FunctionTool
import link.socket.ampere.data.DEFAULT_JSON
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.llm.UpstreamRefusal
import link.socket.ampere.llm.UpstreamRefusedException
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.RosterConfig
import link.socket.ampere.roster.SeatTool

/**
 * AMPR-520: a model call the transport refuses for good ends a hosted run on that refusal.
 *
 * Before this, the refusal survived only as text in a step's error, a refused PLAN became a
 * fallback step whose own call was refused as well, and the run planned again after either.
 * Each case counts what reached the transports, because the calls a run stops making are the
 * point as much as the status it ends with.
 */
class HostedRunRefusalTest {

    private lateinit var scope: CoroutineScope
    private lateinit var door: InMemoryEventDoor.Handle

    private val dispatched = CopyOnWriteArrayList<ExecutionRequest<*>>()

    @BeforeTest
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        door = InMemoryEventDoor.open(agentId = "hosted-run-refusal-test-sdk", scope = scope)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        door.close()
    }

    @Test
    fun `a refused argument call is typed on its step and ends the run`() = runBlocking<Unit> {
        val host = host { planJson(SEARCH, SEND, SEARCH) }
        val doer = CountingUpstreamLlmClient { refuse(FINAL) }

        val run = openRun(host, doer)
        val result = run.execute()
        run.close()

        assertEquals(1, host.planCalls(), "no PLAN follows the refusal")
        assertEquals(1, doer.callCount, "and no other step asks the transport")
        assertEquals(1, dispatched.size, "only the first search ran")

        assertIs<StepOutcome.Success>(result.stepOutcomes[0])
        val failed = assertIs<StepOutcome.Failure>(result.stepOutcomes[1])
        assertEquals(FINAL, failed.refusal)
        assertIs<StepOutcome.Skipped>(result.stepOutcomes[2])

        assertEquals(RunStatus.Partial, result.status, "the first step succeeded")
        assertEquals(FINAL, result.refusal)
        assertEquals(FINAL, assertIs<ExecutionOutcome.NoChanges.Failure>(result.outcome).refusal)
        assertEquals(1, result.cyclesUsed)

        val recorded = events(run.runId).filterIsInstance<PlanEvent.PlanStepCompleted>()
            .map { it.outcome }.filterIsInstance<StepOutcome.Failure>().single()
        assertEquals(FINAL, recorded.refusal, "the stored step says so too")
    }

    @Test
    fun `a refused reasoning step with nothing done before it ends the run Failed`() = runBlocking<Unit> {
        val host = host { planJson(planStep("Weigh the options", null, DOER_ROLE.value)) }
        val doer = CountingUpstreamLlmClient { refuse(FINAL) }

        val run = openRun(host, doer)
        val result = run.execute()
        run.close()

        assertEquals(1, host.planCalls())
        assertEquals(1, doer.callCount)
        assertEquals(FINAL, assertIs<StepOutcome.Failure>(result.stepOutcomes.single()).refusal)
        assertEquals(RunStatus.Failed, result.status)
        assertEquals(FINAL, result.refusal)
    }

    @Test
    fun `a refused first PLAN leaves no fallback step and the gate is not asked`() = runBlocking<Unit> {
        val host = host { refuse(FINAL) }
        val doer = CountingUpstreamLlmClient { "never asked" }
        val gate = CountingGate()

        val run = openRun(host, doer, RunPolicy(cycles = 3, planGate = gate))
        assertEquals(FINAL, run.plan.refusal, "a caller can read it before execute")
        val result = run.execute()
        run.close()

        assertEquals(1, host.planCalls())
        assertEquals(0, doer.callCount)
        assertEquals(0, gate.reviews, "there was no plan to approve")
        assertTrue(result.stepOutcomes.isEmpty())
        assertEquals(RunStatus.Failed, result.status)
        assertEquals(FINAL, result.refusal)
        assertEquals(FINAL, assertIs<ExecutionOutcome.NoChanges.Failure>(result.outcome).refusal)

        val events = events(run.runId)
        val planCall = events.filterIsInstance<ProviderCallCompletedEvent>()
            .single { it.cognitivePhase == CognitivePhase.PLAN }
        assertEquals(FINAL, planCall.refusal, "a refused PLAN is typed on the record")
        assertEquals(1, events.filterIsInstance<TaskEvent.TaskFailed>().size, "and the run's task failed")
    }

    @Test
    fun `a refused later PLAN ends the run Partial with the earlier work kept`() = runBlocking<Unit> {
        var plans = 0
        val host = host { if (plans++ == 0) planJson(SEARCH) else refuse(FINAL) }
        val doer = CountingUpstreamLlmClient { "never asked" }

        val run = openRun(host, doer)
        val result = run.execute()
        run.close()

        assertEquals(2, host.planCalls(), "the cap was 3")
        assertEquals(1, result.stepOutcomes.size)
        assertEquals(RunStatus.Partial, result.status)
        assertEquals(FINAL, result.refusal)
        assertEquals(FINAL, assertIs<ExecutionOutcome.NoChanges.Failure>(result.outcome).refusal)
    }

    @Test
    fun `a refusal a retry can help is typed on the step and the run plans again`() = runBlocking<Unit> {
        val host = host { planJson(SEND) }
        val doer = CountingUpstreamLlmClient { refuse(PASSING) }

        val run = openRun(host, doer, RunPolicy(cycles = 2))
        val result = run.execute()
        run.close()

        assertEquals(2, host.planCalls())
        assertEquals(2, result.stepOutcomes.size)
        assertTrue(result.stepOutcomes.all { (it as StepOutcome.Failure).refusal == PASSING })
        assertNull(result.refusal, "it did not end the run")
    }

    @Test
    fun `a call that fails without being refused carries no refusal`() = runBlocking<Unit> {
        val host = host { planJson(SEND) }
        val doer = CountingUpstreamLlmClient { error("connection reset") }

        val run = openRun(host, doer, RunPolicy(cycles = 2))
        val result = run.execute()
        run.close()

        assertEquals(2, host.planCalls(), "an ordinary failure still plans again")
        assertTrue(result.stepOutcomes.all { (it as StepOutcome.Failure).refusal == null })
        assertNull(result.refusal)
    }

    // ========================================================================
    // Fixture
    // ========================================================================

    private class CountingGate : PlanGate {
        var reviews = 0

        override suspend fun review(plan: Plan): PlanDecision {
            reviews++
            return PlanDecision.Approved(plan)
        }
    }

    private fun refuse(refusal: UpstreamRefusal): Nothing =
        throw UpstreamRefusedException(refusal, "the transport refused the call")

    private fun host(planning: () -> String) = CountingUpstreamLlmClient(hostAnswers(planning))

    private fun CountingUpstreamLlmClient.planCalls(): Int = prompts.count { "\"steps\"" in it }

    private suspend fun openRun(
        host: CountingUpstreamLlmClient,
        doer: CountingUpstreamLlmClient,
        policy: RunPolicy = RunPolicy(cycles = 3),
    ): HostedRun = rosterRunHost(createEventApi = door::doorFor, agentScope = scope).open(
        roster = RosterConfig(
            host = HOST_ROLE,
            roles = listOf(
                RoleConfig(id = HOST_ROLE, title = "Host", instructions = PROMPT),
                RoleConfig(
                    id = DOER_ROLE,
                    title = "Doer",
                    instructions = PROMPT,
                    tools = setOf(SEARCH_TOOL, SEND_TOOL),
                ),
            ),
        ),
        seats = mapOf(HOST_ROLE to seat("seat-host", HOST_ROLE, host), DOER_ROLE to seat("seat-doer", DOER_ROLE, doer)),
        goal = goal("Tell ops the deploy is done", id = "goal-ampr-520"),
        tools = setOf(recordingTool(SEARCH_TOOL, "found it", dispatched), sendTool()),
        policy = policy,
    )

    private fun seat(id: String, role: RoleId, transport: CountingUpstreamLlmClient) = HostedAgent(
        id = id,
        role = role,
        charter = "You are the ${role.value} of this run.",
        aiConfiguration = AIConfiguration_Default(
            provider = AIProvider_Anthropic,
            model = AIModel_Claude.Sonnet_5,
        ),
        upstreamLlmClient = transport,
    )

    /** A tool with a schema, so a step that states no arguments needs a model call for them. */
    private fun sendTool(): FunctionTool<ExecutionContext.NoChanges> = FunctionTool(
        id = SEND_TOOL,
        name = "Send a message",
        description = "sends a message",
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
                message = "sent",
            )
        },
        argumentSchema = Json.parseToJsonElement(
            """{"properties": {"body": {"type": "string", "description": "What it says"}}, "required": ["body"]}""",
        ).jsonObject,
    )

    private fun events(runId: String): List<Event> =
        door.database.eventStoreQueries.getEventsByRunId(runId).executeAsList()
            .map { DEFAULT_JSON.decodeFromString(Event.serializer(), it.payload) }

    private companion object {
        const val SEARCH_TOOL = "search"
        const val SEND_TOOL = "send_message"

        val FINAL = UpstreamRefusal(retryCanHelp = false, code = "insufficient_credit", status = 402)
        val PASSING = UpstreamRefusal(retryCanHelp = true, code = "rate_limit_exceeded", status = 429)

        val HOST_ROLE = RoleId("planner")
        val DOER_ROLE = RoleId("scout")
        val PROMPT = PromptRef(id = "test-prompt", version = 1)

        val SEARCH = planStep("Search the archive", SeatTool(DOER_ROLE, SEARCH_TOOL).id, DOER_ROLE.value)
        val SEND = planStep("Send the update", SeatTool(DOER_ROLE, SEND_TOOL).id, DOER_ROLE.value)
    }
}
