package link.socket.ampere.propel

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import link.socket.ampere.agents.domain.cognition.sparks.CognitivePhase
import link.socket.ampere.agents.domain.event.CognitivePhaseEvent
import link.socket.ampere.agents.domain.event.Event
import link.socket.ampere.agents.domain.event.MemoryEvent
import link.socket.ampere.agents.domain.event.ProbeEvent
import link.socket.ampere.agents.domain.event.TaskEvent
import link.socket.ampere.agents.domain.knowledge.KnowledgeRepositoryImpl
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.agents.domain.outcome.OutcomeMemoryRepositoryImpl
import link.socket.ampere.agents.domain.reasoning.Plan
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.agents.execution.request.ExecutionRequest
import link.socket.ampere.data.DEFAULT_JSON
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.memory.MemoryStore
import link.socket.ampere.memory.memoryStoreOf
import link.socket.ampere.probe.Probe
import link.socket.ampere.probe.ProbeId
import link.socket.ampere.probe.UndeterminedCause
import link.socket.ampere.probe.Verdict
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.RosterConfig
import link.socket.ampere.roster.SeatTool

/**
 * AMPR-548: under [VerdictPolicy.Correct] a verifier seat's `Violated` verdict corrects the
 * next PLAN and keeps the run from ending [RunStatus.Succeeded]. Under the default nothing
 * reads it.
 *
 * Driven through the production wiring like [HostedRunCycleTest], because the claims are about
 * the prompts a transport received and the rows a store holds.
 *
 * `runBlocking`, not `runTest`: a door's publish hops to the IO dispatcher and a virtual clock
 * walks straight past it.
 */
class HostedRunVerdictTest {

    private lateinit var scope: CoroutineScope
    private lateinit var door: InMemoryEventDoor.Handle
    private lateinit var store: MemoryStore

    private val dispatched = CopyOnWriteArrayList<ExecutionRequest<*>>()

    /** Every observation the scripted probe was handed, in order. */
    private val observed = CopyOnWriteArrayList<RunObservation>()

    @BeforeTest
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        door = InMemoryEventDoor.open(agentId = SDK_ID, scope = scope)
        store = memoryStoreOf(
            knowledge = KnowledgeRepositoryImpl(door.database, door.driver),
            outcomes = OutcomeMemoryRepositoryImpl(door.database),
        )
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        door.close()
    }

    // ========================================================================
    // The next PLAN is told
    // ========================================================================

    @Test
    fun `a probe violated after cycle 1 puts its reason in the second PLAN's prompt`() = runBlocking<Unit> {
        val host = host()
        val run = openRun(host, probe { if (it.cycle == 1) Verdict.Holds() else Verdict.Violated(REASON) }, cycles = 2)
        run.execute()
        run.close()

        val prompts = host.planPrompts()
        assertEquals(2, prompts.size, "a correction adds no PLAN call and no cycle")
        assertFalse(prompts[0].contains(CORRECTIONS_HEADING), "the first check held: ${prompts[0]}")
        assertTrue(prompts[1].contains(CORRECTIONS_HEADING), "the second PLAN is corrected: ${prompts[1]}")
        assertTrue(prompts[1].contains("- [external] ${PROBE_ID.value}: $REASON"), "with the reason, as data")
    }

    @Test
    fun `a probe violated before the first PLAN corrects it and marks the run as shown outside content`() =
        runBlocking<Unit> {
            val host = host()
            val run = openRun(host, probe { Verdict.Violated(REASON) })

            assertTrue(host.planPrompts().single().contains(REASON))
            assertTrue(run.readExternalContent, "a reason can quote what a tool returned")
            run.close()
        }

    @Test
    fun `a long reason is clipped on its way into the prompt`() = runBlocking<Unit> {
        val host = host()
        openRun(host, probe { Verdict.Violated("x".repeat(5_000)) }).close()

        val prompt = host.planPrompts().single()
        assertTrue(prompt.contains("… (truncated)"))
        assertFalse(prompt.contains("x".repeat(1_201)))
    }

    @Test
    fun `the re-plan of a plan over the step cap carries the correction too`() = runBlocking<Unit> {
        val host = host { planJson(searchStep(), searchStep()) }
        openRun(
            host,
            probe { Verdict.Violated(REASON) },
            policy = RunPolicy(maxStepsPerCycle = 1, verdicts = VerdictPolicy.Correct),
        ).close()

        val prompts = host.planPrompts()
        assertEquals(2, prompts.size, "the plan and its one re-plan")
        assertTrue(prompts.all { it.contains(REASON) })
    }

    @Test
    fun `a corrected planner may still answer with no steps, and the run ends there`() = runBlocking<Unit> {
        var calls = 0
        val host = host { if (calls++ == 0) planJson(searchStep()) else planJson() }
        val run = openRun(host, probe { Verdict.Violated(REASON) }, cycles = 3)
        val result = run.execute()
        run.close()

        assertEquals(2, result.cyclesUsed, "the verdict overrides neither the empty plan nor the cap")
        assertEquals(1, dispatched.size)
        assertEquals(listOf(1, 2), observed.map { it.cycle }, "the OBSERVE before that PLAN saw all the work")
        assertEquals(RunStatus.Partial, result.status)
    }

    // ========================================================================
    // How the run ends
    // ========================================================================

    @Test
    fun `one cycle of successful steps under a violated probe ends Partial`() = runBlocking<Unit> {
        val run = openRun(host(), probe { if (it.cycle == 1) Verdict.Holds() else Verdict.Violated(REASON) })
        val result = run.execute()
        run.close()

        assertEquals(RunStatus.Partial, result.status)
        val violation = result.violations.single()
        assertEquals(PROBE_ID, violation.probeId)
        assertEquals(Verdict.Violated(REASON), violation.verdict)

        val outcome = assertIs<ExecutionOutcome.NoChanges.Failure>(result.outcome)
        assertTrue(outcome.message.contains(REASON), "memory is told what was wrong: ${outcome.message}")

        val events = events(run.runId)
        assertTrue(events.none { it is MemoryEvent.KnowledgeStored }, "nothing is learned from a convicted run")
        assertEquals(1, events.count { it is TaskEvent.TaskFailed }, "and its task ends failed")
        assertEquals(2, events.count { it is ProbeEvent.VerdictReached }, "both evaluations are on the record")
    }

    @Test
    fun `the evaluation at the cap is an OBSERVE of the cycle just run, over an observation numbered next`() =
        runBlocking<Unit> {
            val run = openRun(host(), probe { Verdict.Holds() })
            val result = run.execute()
            run.close()

            assertEquals(RunStatus.Succeeded, result.status)
            assertEquals(listOf(1, 2), observed.map { it.cycle })
            assertEquals(listOf(0, 1), observed.map { it.priorResults.size }, "cycle 1 still means nothing has run")
            assertEquals(listOf<Int?>(1, 1), observeBrackets(run.runId))
        }

    @Test
    fun `violated then holds ends Succeeded with no violations`() = runBlocking<Unit> {
        val run = openRun(
            host(),
            probe { if (it.cycle == 2) Verdict.Violated(REASON) else Verdict.Holds() },
            cycles = 2,
        )
        val result = run.execute()
        run.close()

        assertEquals(RunStatus.Succeeded, result.status, "the latest evaluation decides")
        assertTrue(result.violations.isEmpty())
        assertIs<ExecutionOutcome.Success>(result.outcome)
        assertTrue(events(run.runId).any { it is MemoryEvent.KnowledgeStored })
    }

    @Test
    fun `a violated run in which no step succeeded ends Failed`() = runBlocking<Unit> {
        val trimAll = gate { PlanDecision.Approved((it as Plan.ForTask).copy(tasks = emptyList())) }
        val run = openRun(
            host(),
            probe { Verdict.Violated(REASON) },
            policy = RunPolicy(planGate = trimAll, verdicts = VerdictPolicy.Correct),
        )
        val result = run.execute()
        run.close()

        assertEquals(RunStatus.Failed, result.status)
        assertEquals(1, result.violations.size)
        assertEquals(1, observed.size, "a cycle that executed nothing is not evaluated again")
    }

    @Test
    fun `a stopped run stays Stopped and keeps its own reason`() = runBlocking<Unit> {
        val run = openRun(
            host(),
            probe { Verdict.Violated(REASON) },
            policy = RunPolicy(planGate = gate { PlanDecision.Stopped("not today") }, verdicts = VerdictPolicy.Correct),
        )
        val result = run.execute()
        run.close()

        assertEquals(RunStatus.Stopped, result.status)
        assertEquals("not today", assertIs<ExecutionOutcome.NoChanges.Success>(result.outcome).message)
    }

    @Test
    fun `only Violated acts`() = runBlocking<Unit> {
        val host = host()
        val run = openRun(
            host,
            probe { Verdict.Warn("loose") },
            probe { Verdict.Undetermined("no evidence", UndeterminedCause.EVIDENCE_ABSENT) },
            cycles = 2,
        )
        val result = run.execute()
        run.close()

        assertEquals(RunStatus.Succeeded, result.status)
        assertTrue(result.violations.isEmpty())
        assertTrue(host.planPrompts().none { it.contains(CORRECTIONS_HEADING) })
    }

    // ========================================================================
    // The default, and what open refuses
    // ========================================================================

    @Test
    fun `under the default policy a violated probe is published and changes nothing`() = runBlocking<Unit> {
        val host = host()
        val run = openRun(host, probe { Verdict.Violated(REASON) }, policy = RunPolicy(cycles = 2))
        val result = run.execute()
        run.close()

        assertEquals(RunStatus.Succeeded, result.status)
        assertTrue(result.violations.isEmpty())
        assertTrue(host.planPrompts().none { it.contains(REASON) })
        assertEquals(listOf<Int?>(1, 2), observeBrackets(run.runId), "no OBSERVE is added at the cap")
        assertEquals(2, events(run.runId).count { it is ProbeEvent.VerdictReached })
    }

    @Test
    fun `open refuses Correct when no verifier seat declares a probe`() = runBlocking<Unit> {
        val violated = probe { Verdict.Violated(REASON) }
        val refusals = listOf(
            runCatching { openRun(host()) },
            // The doer declares one, and the roster names no verifier to run it.
            runCatching { openRun(host(), violated, verifier = null) },
        )
        refusals.forEach { refused ->
            val failure = assertIs<IllegalArgumentException>(refused.exceptionOrNull())
            assertTrue(failure.message.orEmpty().contains("VerdictPolicy.Correct"), failure.message)
        }
        assertTrue(observed.isEmpty(), "refused before anything ran")
    }

    // ========================================================================
    // Fixture
    // ========================================================================

    private fun probe(verdict: (RunObservation) -> Verdict): Probe<RunObservation> =
        object : Probe<RunObservation> {
            override val id: ProbeId = PROBE_ID

            override suspend fun evaluate(subject: RunObservation): Verdict {
                observed += subject
                return verdict(subject)
            }
        }

    private fun gate(decide: (Plan) -> PlanDecision): PlanGate = object : PlanGate {
        override suspend fun review(plan: Plan): PlanDecision = decide(plan)
    }

    private fun host(plan: () -> String = { planJson(searchStep()) }) = CountingUpstreamLlmClient(hostAnswers(plan))

    private fun CountingUpstreamLlmClient.planPrompts(): List<String> = prompts.filter { it.contains("\"steps\"") }

    private fun searchStep(): String =
        planStep("Search for the retry policy", SeatTool(DOER_ROLE, DOER_TOOL).id, DOER_ROLE.value)

    private suspend fun openRun(
        host: CountingUpstreamLlmClient,
        vararg probes: Probe<RunObservation>,
        cycles: Int = 1,
        policy: RunPolicy = RunPolicy(cycles = cycles, verdicts = VerdictPolicy.Correct),
        verifier: RoleId? = DOER_ROLE,
    ): HostedRun = rosterRunHost(createEventApi = door::doorFor, agentScope = scope).open(
        roster = RosterConfig(
            host = HOST_ROLE,
            verifier = verifier,
            roles = listOf(
                RoleConfig(id = HOST_ROLE, title = "Host", instructions = PROMPT),
                RoleConfig(id = DOER_ROLE, title = "Doer", instructions = PROMPT, tools = setOf(DOER_TOOL)),
            ),
        ),
        seats = mapOf(
            HOST_ROLE to seat("seat-host", HOST_ROLE, host),
            DOER_ROLE to seat("seat-doer", DOER_ROLE, CountingUpstreamLlmClient { "unused" }, probes.toList()),
        ),
        goal = goal("Add a retry to the uploader"),
        tools = setOf(recordingTool(DOER_TOOL, "found the retry policy", dispatched)),
        policy = policy,
    )

    private fun seat(
        id: String,
        role: RoleId,
        transport: CountingUpstreamLlmClient,
        probes: List<Probe<RunObservation>> = emptyList(),
    ) = HostedAgent(
        id = id,
        role = role,
        charter = "You are the ${role.value} of this run.",
        aiConfiguration = AI_CONFIGURATION,
        upstreamLlmClient = transport,
        memory = store,
        probes = probes,
    )

    private fun events(runId: String): List<Event> =
        door.database.eventStoreQueries.getEventsByRunId(runId).executeAsList()
            .map { DEFAULT_JSON.decodeFromString(Event.serializer(), it.payload) }

    /** The cycle each OBSERVE bracket of the run says it belongs to, in order. */
    private fun observeBrackets(runId: String): List<Int?> = events(runId)
        .filterIsInstance<CognitivePhaseEvent.PhaseEntered>()
        .filter { it.newPhase == CognitivePhase.OBSERVE }
        .map { it.cycle }

    private companion object {
        const val SDK_ID = "hosted-run-verdict-test-sdk"
        const val DOER_TOOL = "search"
        const val REASON = "the retry has no upper bound"
        const val CORRECTIONS_HEADING = "Checks that failed:"

        val PROBE_ID = ProbeId("retry-is-bounded")
        val HOST_ROLE = RoleId("planner")
        val DOER_ROLE = RoleId("scout")
        val PROMPT = PromptRef(id = "test-prompt", version = 1)
        val AI_CONFIGURATION = AIConfiguration_Default(
            provider = AIProvider_Anthropic,
            model = AIModel_Claude.Sonnet_5,
        )
    }
}
