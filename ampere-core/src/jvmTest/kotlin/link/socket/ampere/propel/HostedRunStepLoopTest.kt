package link.socket.ampere.propel

import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.core.Usage
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import kotlinx.serialization.json.JsonElement
import link.socket.ampere.agents.config.AgentActionAutonomy
import link.socket.ampere.agents.domain.event.PlanEvent
import link.socket.ampere.agents.domain.event.ToolEvent
import link.socket.ampere.agents.domain.outcome.ContentOrigin
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.agents.domain.outcome.StepOutcome
import link.socket.ampere.agents.domain.reasoning.Plan
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.agents.execution.request.ExecutionContext
import link.socket.ampere.agents.execution.request.ExecutionRequest
import link.socket.ampere.agents.execution.tools.FunctionTool
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.plug.PlugId
import link.socket.ampere.plug.PlugManifest
import link.socket.ampere.plug.permission.PlugPermission
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.RosterConfig
import link.socket.ampere.roster.SeatTool

/**
 * AMPR-556: what a hosted run holds a looping step to. Its gate sees every call, its quotas are
 * read again before every later turn and call, a held tool ends the step, and
 * [HostedRun.readExternalContent] is up before the turn that shows an outside result.
 */
class HostedRunStepLoopTest {

    private lateinit var scope: CoroutineScope
    private lateinit var door: InMemoryEventDoor.Handle
    private val dispatched = CopyOnWriteArrayList<ExecutionRequest<*>>()
    private val calling = callTools(WIRE to """{"q":"a"}""")

    @BeforeTest
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        door = InMemoryEventDoor.open(agentId = SDK_ID, scope = scope)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        door.close()
    }

    @Test
    fun `the gate is shown each call and a refused one does not end the step`() = runBlocking<Unit> {
        val gate = LoopGate { arguments ->
            if (arguments.toString().contains("a")) {
                LoopCallDecision.Refuse("not that one")
            } else {
                LoopCallDecision.Proceed
            }
        }
        val client = client(calling, callTools(WIRE to """{"q":"b"}"""), say("Done."))
        val run = open(client, RunPolicy(planGate = gate, stepLoop = LOOP))
        val approved = run.plan

        val result = run.execute()

        assertEquals(RunStatus.Succeeded, result.status)
        assertEquals(listOf("""{"q":"a"}""", """{"q":"b"}"""), gate.shown.map { it.toString() })
        assertEquals(listOf("b"), dispatched.asked())
        assertContains(client.requests[1].toolMessages().single().content.orEmpty(), "not that one")
        assertEquals(approved, run.plan, "the approved plan is not rewritten")
        // The step, then a call, a turn, a call and a turn.
        assertEquals(5, events(run).count { it is PlanEvent.StepAdmitted })
        assertEquals(1, events(run).count { it is ToolEvent.ToolExecutionStarted })
    }

    @Test
    fun `a gate that stops at a call ends the run Stopped`() = runBlocking<Unit> {
        val gate = LoopGate { LoopCallDecision.Stop("enough") }
        val client = client(calling, say("Never asked."), steps = 2)

        val result = open(client, RunPolicy(planGate = gate, cycles = 2, stepLoop = LOOP)).execute()

        assertEquals(RunStatus.Stopped, result.status)
        assertTrue(dispatched.isEmpty())
        assertEquals(1, client.requests.size)
        result.stepOutcomes.forEach { assertIs<StepOutcome.Skipped>(it) }
        assertContains(assertIs<StepOutcome.Skipped>(result.stepOutcomes.first()).reason, "enough")
        assertEquals(1, result.cyclesUsed)
    }

    @Test
    fun `a gate written before loops reviews each call as a one-step plan`() = runBlocking<Unit> {
        val reviewed = CopyOnWriteArrayList<Plan>()
        val gate = object : PlanGate {
            override suspend fun review(plan: Plan): PlanDecision {
                reviewed += plan
                return PlanDecision.Approved(if (reviewed.size == 1) plan else Plan.blank)
            }
        }

        val result = open(client(calling, say("Without it.")), RunPolicy(planGate = gate, stepLoop = LOOP)).execute()

        assertEquals(RunStatus.Succeeded, result.status)
        val asked = assertIs<Task.Step>(reviewed[1].tasks.single())
        assertEquals(TOOL_ID, asked.toolId)
        assertEquals("""{"q":"a"}""", asked.arguments.toString())
        assertTrue(dispatched.isEmpty(), "a plan without the call did not approve it")
    }

    @Test
    fun `a gate that throws does not get the call run`() = runBlocking<Unit> {
        val gate = LoopGate { error("no answer") }
        val client = client(calling, say("Without it."))

        assertEquals(RunStatus.Succeeded, open(client, RunPolicy(planGate = gate, stepLoop = LOOP)).execute().status)

        assertTrue(dispatched.isEmpty())
        assertContains(client.requests[1].toolMessages().single().content.orEmpty(), "[own] Nothing ran")
    }

    @Test
    fun `a quota reached inside the step stops it before the call`() = runBlocking<Unit> {
        val client = client(calling, say("Never asked."), usage = Usage(400, 100, 500), steps = 2)

        val run = open(client, RunPolicy(quotas = RunQuotas(tokens = 500), stepLoop = LOOP))
        val result = run.execute()

        val failed = assertIs<StepOutcome.Failure>(result.stepOutcomes.first())
        assertEquals("Quota.Tokens", failed.tripped?.rule, failed.error)
        assertTrue(dispatched.isEmpty(), "the call was not made")
        assertEquals(1, client.requests.size)
        assertIs<StepOutcome.Skipped>(result.stepOutcomes[1], "a reached quota stops the walk")
    }

    @Test
    fun `a tool the person has not granted fails the step at the call`() = runBlocking<Unit> {
        val manifest = PlugManifest(
            id = PlugId("mail"),
            name = "Mail",
            version = "1.0.0",
            requiredPermissions = listOf(PlugPermission.NetworkDomain("mail.example.com")),
        )
        val client = client(calling, say("Never asked."))

        val result = open(client, RunPolicy(stepLoop = LOOP), search().copy(plugManifest = manifest)).execute()

        val failed = assertIs<StepOutcome.Failure>(result.stepOutcomes.single())
        assertEquals("AccessPolicy:mail", failed.tripped?.rule, failed.error)
        assertTrue(dispatched.isEmpty())
        assertEquals(1, client.requests.size)
    }

    @Test
    fun `a held tool ends the step and the run as held`() = runBlocking<Unit> {
        val client = client(callTools(WIRE to """{"q":"a"}""", WIRE to """{"q":"b"}"""), say("Never asked."))

        val result = open(client, RunPolicy(stepLoop = LOOP), holding()).execute()

        assertEquals(RunStatus.Held, result.status)
        val held = assertIs<StepOutcome.Held>(result.stepOutcomes.single())
        assertEquals("waiting on a yes", held.reason)
        assertEquals("ref-1", held.reference)
        assertEquals(listOf("a"), dispatched.asked(), "the calls after it were not made")
        assertEquals(1, client.requests.size)
    }

    @Test
    fun `outside content is noted before the turn that shows it`() = runBlocking<Unit> {
        listOf(ContentOrigin.External to true, ContentOrigin.Own to false).forEach { (origin, raised) ->
            lateinit var run: HostedRun
            val seen = mutableListOf<Boolean>()
            val client = client(calling, say("Done."), onTurn = { seen += run.readExternalContent })
            run = open(client, RunPolicy(stepLoop = LOOP), search(origin))

            val result = run.execute()

            assertEquals(listOf(false, raised), seen, "$origin")
            assertEquals(origin, result.stepOutcomes.single().origin)
        }
    }

    @Test
    fun `a run that does not loop sends no tools and admits its step once`() = runBlocking<Unit> {
        val client = client(say("Thought."))

        val run = open(client, RunPolicy())
        assertEquals(RunStatus.Succeeded, run.execute().status)

        assertFalse(client.requests.any { it.tools != null })
        assertEquals(1, events(run).count { it is PlanEvent.StepAdmitted })
    }

    @Test
    fun `looping steps run together only when every tool they may call is safe to`() = runBlocking<Unit> {
        listOf(false to 1, true to 2).forEach { (safe, together) ->
            val running = AtomicInteger()
            val most = AtomicInteger()
            val onTurn: suspend (Int) -> Unit = {
                most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                delay(100)
                running.decrementAndGet()
            }
            val host = ScriptedTurnsClient(
                turns = listOf(say("Thought.")),
                onTurn = onTurn,
                otherwise = hostAnswers {
                    planJson(
                        planStep("Look here", toolToUse = null, seat = HOST_ROLE.value),
                        planStep("Look there", toolToUse = null, seat = SCOUT_ROLE.value),
                    )
                },
            )
            val policy = RunPolicy(
                stepResults = StepResults.Dependencies,
                maxConcurrentSteps = 2,
                stepLoop = LOOP,
            )

            val scout = ScriptedTurnsClient(listOf(say("Thought.")), onTurn = onTurn)
            val result = open(host, policy, search().copy(concurrentSafe = safe), scout).execute()

            assertEquals(RunStatus.Succeeded, result.status)
            assertEquals(together, most.get(), "concurrentSafe = $safe")
        }
    }

    /** Approves every plan, and answers each loop call with [decide]. */
    private class LoopGate(private val decide: (JsonElement) -> LoopCallDecision) : PlanGate {
        val shown = CopyOnWriteArrayList<JsonElement>()

        override suspend fun review(plan: Plan): PlanDecision = PlanDecision.Approved(plan)

        override suspend fun reviewLoopCall(
            step: Task.Step,
            toolId: String,
            arguments: JsonElement,
        ): LoopCallDecision {
            shown += arguments
            return decide(arguments)
        }
    }

    private fun client(
        vararg turns: ChatMessage,
        usage: Usage? = null,
        steps: Int = 1,
        onTurn: suspend (Int) -> Unit = {},
    ) = ScriptedTurnsClient(
        turns = turns.toList(),
        usage = usage,
        onTurn = onTurn,
        otherwise = hostAnswers {
            planJson(
                *Array(steps) { planStep("Find out what is open ($it)", toolToUse = null, seat = HOST_ROLE.value) },
            )
        },
    )

    private fun search(origin: ContentOrigin = ContentOrigin.External) =
        recordingTool(TOOL, "found it", dispatched).taking(origin)

    private fun holding(): FunctionTool<ExecutionContext.NoChanges> = search().copy(
        requiredAgentAutonomy = AgentActionAutonomy.FULLY_AUTONOMOUS,
        executionFunction = { request ->
            dispatched += request
            val now = Clock.System.now()
            ExecutionOutcome.Held(
                executorId = request.context.executorId,
                ticketId = request.context.ticket.id,
                taskId = request.context.task.id,
                executionStartTimestamp = now,
                executionEndTimestamp = now,
                reason = "waiting on a yes",
                reference = "ref-1",
            )
        },
    )

    private suspend fun open(
        client: ScriptedTurnsClient,
        policy: RunPolicy,
        tool: FunctionTool<ExecutionContext.NoChanges> = search(),
        scout: ScriptedTurnsClient? = null,
    ): HostedRun = rosterRunHost(createEventApi = door::doorFor, agentScope = scope).open(
        roster = RosterConfig(
            host = HOST_ROLE,
            roles = listOfNotNull(HOST_ROLE, SCOUT_ROLE.takeIf { scout != null }).map { role ->
                RoleConfig(id = role, title = role.value, instructions = PROMPT, tools = setOf(TOOL))
            },
        ),
        seats = buildMap {
            put(HOST_ROLE, seat(HOST_ROLE, client))
            scout?.let { put(SCOUT_ROLE, seat(SCOUT_ROLE, it)) }
        },
        goal = goal("Report what is open"),
        tools = setOf(tool),
        policy = policy,
    )

    private fun seat(role: RoleId, client: ScriptedTurnsClient) = HostedAgent(
        id = "seat-${role.value}",
        role = role,
        charter = "You are the ${role.value} of this run.",
        aiConfiguration = AIConfiguration_Default(AIProvider_Anthropic, AIModel_Claude.Sonnet_5),
        upstreamLlmClient = client,
    )

    private suspend fun events(run: HostedRun) =
        door.repository.getEventsByRunId(run.runId).getOrThrow().map { it.event }

    private companion object {
        const val SDK_ID = "hosted-run-step-loop-test-sdk"
        const val TOOL = "search"
        val LOOP = StepLoop.Bounded()
        val HOST_ROLE = RoleId("planner")
        val SCOUT_ROLE = RoleId("scout")
        val TOOL_ID = SeatTool(HOST_ROLE, TOOL).id
        val WIRE = TOOL_ID.replace('/', '_')
        val PROMPT = PromptRef(id = "test-prompt", version = 1)
    }
}
