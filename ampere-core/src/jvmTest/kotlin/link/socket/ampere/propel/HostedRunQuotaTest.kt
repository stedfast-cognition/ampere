package link.socket.ampere.propel

import com.aallam.openai.api.chat.ChatChoice
import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.core.Usage
import com.aallam.openai.api.model.ModelId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Instant
import link.socket.ampere.agents.domain.event.DelegationEvent
import link.socket.ampere.agents.domain.event.PlanEvent
import link.socket.ampere.agents.domain.event.ProviderCallCompletedEvent
import link.socket.ampere.agents.domain.outcome.StepOutcome
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.agents.events.StoredEvent
import link.socket.ampere.agents.events.utils.generateUUID
import link.socket.ampere.agents.execution.tools.Tool
import link.socket.ampere.api.model.TokenUsage
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.llm.ServedBy
import link.socket.ampere.llm.UpstreamCompletion
import link.socket.ampere.llm.UpstreamLlmClient
import link.socket.ampere.llm.decide.DecisionRequest
import link.socket.ampere.llm.decide.DecisionResponse
import link.socket.ampere.llm.decide.DeterministicDecisionClient
import link.socket.ampere.llm.decide.UpstreamDecisionClient
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.RosterConfig
import link.socket.ampere.roster.SeatTool
import link.socket.ampere.time.MutableClock

/**
 * AMPR-445 (F14): a hosted run's `RunPolicy.quotas` are Hard rules the Breaker admits each
 * step against, read from the run's persisted events.
 *
 * Drives the production wiring — `rosterRunHost` over an in-memory door — with one seat
 * whose transport reports usage only for reasoning steps, so the run's token spend after
 * step 1 is exactly what step 1 spent. Every door shares one [MutableClock], which stamps
 * `recorded_at` and is the Breaker's "now", so elapsed time moves only when a step moves it.
 *
 * `runBlocking`, not `runTest`: a door's publish hops to the IO dispatcher and a virtual
 * clock walks straight past it.
 */
class HostedRunQuotaTest {

    private lateinit var scope: CoroutineScope
    private lateinit var clock: MutableClock
    private lateinit var door: InMemoryEventDoor.Handle

    @BeforeTest
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        clock = MutableClock(START)
        door = InMemoryEventDoor.open(agentId = SDK_ID, scope = scope, clock = clock)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        door.close()
    }

    @Test
    fun `step 2 trips on a token quota set to the spend after step 1 and step 3 never runs`() = runBlocking<Unit> {
        val transport = MeteredUpstreamLlmClient()

        val run = openRun(transport, RunPolicy(quotas = RunQuotas(tokens = STEP_TOKENS)))
        val result = run.execute()
        run.close()

        assertEquals(1, transport.stepCalls, "only step 1's model call was made")
        // Step 1 succeeded beside the trip, so the run did part of its work (AMPR-450).
        assertEquals(RunStatus.Partial, result.status)
        assertEquals(3, result.stepOutcomes.size)
        assertIs<StepOutcome.Success>(result.stepOutcomes[0])
        val tripped = assertIs<StepOutcome.Failure>(result.stepOutcomes[1])
        assertTrue(tripped.error.contains("token quota"), tripped.error)
        assertTrue(tripped.error.contains("spent $STEP_TOKENS tokens"), tripped.error)
        assertTrue(tripped.error.contains("limit of $STEP_TOKENS"), tripped.error)
        assertIs<StepOutcome.Skipped>(result.stepOutcomes[2])

        // The record: the limit is the spend the run's events show after step 1, step 2's
        // completion says why it stopped, and step 3 was never started.
        val record = record(result.runId)
        val spent = record.mapNotNull { (it.event as? ProviderCallCompletedEvent)?.usage }
            .sumOf { (it.inputTokens ?: 0) + (it.outputTokens ?: 0) }
        assertEquals(STEP_TOKENS, spent.toLong(), "the quota was set to what the record shows step 1 spent")

        val completed = record.mapNotNull { it.event as? PlanEvent.PlanStepCompleted }
        assertEquals(listOf(0, 1), completed.map { it.stepIndex })
        val why = assertIs<StepOutcome.Failure>(completed[1].outcome)
        assertTrue(why.error.contains("token quota"), why.error)

        val started = record.mapNotNull { it.event as? PlanEvent.PlanStepStarted }
        assertTrue(started.none { it.stepIndex == 2 }, "step 3 was never started")
    }

    @Test
    fun `step 2 trips on a wall-clock quota that step 1 used up`() = runBlocking<Unit> {
        val transport = MeteredUpstreamLlmClient(onStep = { clock.advance(10.minutes) })

        val run = openRun(transport, RunPolicy(quotas = RunQuotas(wallClock = 10.minutes)))
        val result = run.execute()
        run.close()

        assertEquals(1, transport.stepCalls)
        val tripped = assertIs<StepOutcome.Failure>(result.stepOutcomes[1])
        assertTrue(tripped.error.contains("wall-clock quota"), tripped.error)
        assertTrue(tripped.error.contains("limit of 10m"), tripped.error)
        assertIs<StepOutcome.Skipped>(result.stepOutcomes[2])
    }

    @Test
    fun `step 2 trips on a step quota of one`() = runBlocking<Unit> {
        val transport = MeteredUpstreamLlmClient()

        val run = openRun(transport, RunPolicy(quotas = RunQuotas(steps = 1)))
        val result = run.execute()
        run.close()

        assertEquals(1, transport.stepCalls)
        val tripped = assertIs<StepOutcome.Failure>(result.stepOutcomes[1])
        assertTrue(tripped.error.contains("step quota"), tripped.error)
        assertTrue(tripped.error.contains("executed 1 steps"), tripped.error)
    }

    @Test
    fun `a run-wide USD quota stops the walk`() = runBlocking<Unit> {
        val transport = MeteredUpstreamLlmClient()

        val run = openRun(transport, RunPolicy(quotas = RunQuotas(usd = STEP_USD)))
        val result = run.execute()
        run.close()

        assertEquals(1, transport.stepCalls)
        assertEquals(RunStatus.Partial, result.status)
        val tripped = assertIs<StepOutcome.Failure>(result.stepOutcomes[1])
        assertEquals("Quota.Cost", tripped.tripped?.rule, tripped.error)
        assertTrue(tripped.error.contains("spent $STEP_USD USD"), tripped.error)
        assertIs<StepOutcome.Skipped>(result.stepOutcomes[2])
        assertEquals(STEP_USD, result.usage?.total?.estimatedUsd, "the quota and the result agree")
    }

    @Test
    fun `a capped seat's second step fails and the other seat's step still runs`() = runBlocking<Unit> {
        val cases = mapOf(
            "Quota.Cost:scout" to SeatQuota(role = SCOUT_ROLE, usd = STEP_USD),
            "Quota.Tokens:scout" to SeatQuota(role = SCOUT_ROLE, tokens = STEP_TOKENS),
        )
        cases.forEach { (ruleName, quota) ->
            val host = MeteredUpstreamLlmClient(stepSeats = listOf(SCOUT_ROLE, SCOUT_ROLE, HOST_ROLE))
            val scout = MeteredUpstreamLlmClient()

            val run = openRun(host, RunPolicy(quotas = RunQuotas(seats = listOf(quota))), scout = scout)
            val result = run.execute()
            run.close()

            assertEquals(1, scout.stepCalls, "$ruleName: the scout's second model call was never made")
            assertEquals(1, host.stepCalls, "$ruleName: the host's own step ran")
            assertEquals(RunStatus.Partial, result.status)
            assertIs<StepOutcome.Success>(result.stepOutcomes[0])
            val tripped = assertIs<StepOutcome.Failure>(result.stepOutcomes[1])
            assertEquals(ruleName, tripped.tripped?.rule, tripped.error)
            assertIs<StepOutcome.Success>(result.stepOutcomes[2])
        }
    }

    @Test
    fun `a seat quota does not count what another seat spent`() = runBlocking<Unit> {
        val host = MeteredUpstreamLlmClient(stepSeats = listOf(HOST_ROLE, HOST_ROLE, SCOUT_ROLE))
        val scout = MeteredUpstreamLlmClient()
        val quotas = RunQuotas(seats = listOf(SeatQuota(role = SCOUT_ROLE, usd = STEP_USD)))

        val run = openRun(host, RunPolicy(quotas = quotas), scout = scout)
        val result = run.execute()
        run.close()

        assertEquals(RunStatus.Succeeded, result.status, "${result.stepOutcomes}")
        assertEquals(1, scout.stepCalls)
    }

    @Test
    fun `a decision call's tokens count against the run's quota`() = runBlocking<Unit> {
        // Cycle 1's one step spends STEP_TOKENS and the goal question asked after it one more
        // token, so cycle 2's step is refused only if the question counted.
        val transport = MeteredUpstreamLlmClient(stepSeats = listOf(HOST_ROLE))
        val policy = RunPolicy(
            cycles = 2,
            goalCheck = GoalCheck.Record,
            quotas = RunQuotas(tokens = STEP_TOKENS + 1),
        )

        val run = openRun(transport, policy, judge = OneTokenJudge)
        val result = run.execute()
        run.close()

        assertEquals(1, transport.stepCalls)
        val tripped = assertIs<StepOutcome.Failure>(result.stepOutcomes.last())
        assertEquals("Quota.Tokens", tripped.tripped?.rule, tripped.error)
    }

    @Test
    fun `a seat quota for a role the roster does not have is refused at open`() = runBlocking<Unit> {
        val transport = MeteredUpstreamLlmClient()
        val quotas = RunQuotas(seats = listOf(SeatQuota(role = RoleId("nobody"), usd = STEP_USD)))

        val refused = assertFailsWith<IllegalArgumentException> { openRun(transport, RunPolicy(quotas = quotas)) }

        assertTrue(refused.message.orEmpty().contains("nobody"), "got '${refused.message}'")
    }

    @Test
    fun `a run with no quotas runs every step`() = runBlocking<Unit> {
        val transport = MeteredUpstreamLlmClient(onStep = { clock.advance(10.minutes) })

        val run = openRun(transport, RunPolicy())
        val result = run.execute()
        run.close()

        assertEquals(3, transport.stepCalls)
        assertEquals(RunStatus.Succeeded, result.status)
        assertTrue(result.stepOutcomes.all { it is StepOutcome.Success }, "${result.stepOutcomes}")
    }

    /** AMPR-549: the record cannot see a step in flight, so the run counts those itself. */
    @Test
    fun `with a step quota of two and three ready steps exactly two run`() = runBlocking<Unit>(Dispatchers.Default) {
        val transport = MeteredUpstreamLlmClient(
            stepSeats = listOf(HOST_ROLE, SCOUT_ROLE, WRITER_ROLE),
            // Long enough that all three would be running together were the third let in.
            takes = 300,
        )

        val run = openRun(
            transport,
            RunPolicy(
                quotas = RunQuotas(steps = 2),
                stepResults = StepResults.Dependencies,
                maxConcurrentSteps = 3,
            ),
            scout = transport,
            writer = transport,
        )
        val result = run.execute()
        run.close()

        assertEquals(2, transport.stepCalls)
        assertEquals(2, transport.mostAtOnce, "the two that ran, ran together")
        assertEquals(RunStatus.Partial, result.status)
        assertEquals(2, result.stepOutcomes.count { it is StepOutcome.Success })
        val tripped = result.stepOutcomes.filterIsInstance<StepOutcome.Failure>().single()
        assertEquals("Quota.Count:steps", tripped.tripped?.rule)
        assertTrue(tripped.error.contains("has 2 running"), tripped.error)
        assertTrue(tripped.isCritical, "a quota the steps in flight will reach is reached")
    }

    @Test
    fun `a seat's own quota stops that seat and not the steps running beside it`() =
        runBlocking<Unit>(Dispatchers.Default) {
            val host = MeteredUpstreamLlmClient(stepSeats = listOf(SCOUT_ROLE, SCOUT_ROLE, HOST_ROLE))
            val scout = MeteredUpstreamLlmClient()

            val run = openRun(
                host,
                RunPolicy(
                    quotas = RunQuotas(seats = listOf(SeatQuota(role = SCOUT_ROLE, tokens = STEP_TOKENS))),
                    stepResults = StepResults.Dependencies,
                    maxConcurrentSteps = 3,
                ),
                scout = scout,
            )
            val result = run.execute()
            run.close()

            assertEquals(1, scout.stepCalls)
            assertEquals(1, host.stepCalls)
            assertTrue(result.stepOutcomes[0] is StepOutcome.Success)
            val tripped = result.stepOutcomes[1] as StepOutcome.Failure
            assertEquals("Quota.Tokens:${SCOUT_ROLE.value}", tripped.tripped?.rule)
            assertTrue(!tripped.isCritical)
            assertTrue(result.stepOutcomes[2] is StepOutcome.Success)
        }

    // ========================================================================
    // What a run delegated is part of what it spent (AMPR-550)
    // ========================================================================

    @Test
    fun `a parent's tokens include what its child spent`() = runBlocking<Unit> {
        val parent = MeteredUpstreamLlmClient(delegatesFirst = true)
        val child = MeteredUpstreamLlmClient(stepSeats = listOf(HOST_ROLE), stepInputTokens = 9_400)

        val result = delegating(parent, child, RunPolicy(quotas = RunQuotas(tokens = 10_000)))

        // The child spent 9,500, then the parent's second step the other 500.
        assertIs<StepOutcome.Success>(result.stepOutcomes[0])
        assertIs<StepOutcome.Success>(result.stepOutcomes[1])
        val tripped = assertIs<StepOutcome.Failure>(result.stepOutcomes[2])
        assertEquals("Quota.Tokens", tripped.tripped?.rule)
        assertTrue(tripped.error.contains("spent 10000 tokens (runs it delegated included)"), tripped.error)
        assertEquals(1, parent.stepCalls)
    }

    @Test
    fun `a parent's USD includes what its child spent`() = runBlocking<Unit> {
        val parent = MeteredUpstreamLlmClient(delegatesFirst = true)
        val child = MeteredUpstreamLlmClient(stepSeats = listOf(HOST_ROLE, HOST_ROLE, HOST_ROLE))

        val result = delegating(parent, child, RunPolicy(quotas = RunQuotas(usd = 4 * STEP_USD)))

        assertIs<StepOutcome.Success>(result.stepOutcomes[1])
        assertEquals("Quota.Cost", assertIs<StepOutcome.Failure>(result.stepOutcomes[2]).tripped?.rule)
        assertEquals(3, child.stepCalls)
        assertEquals(1, parent.stepCalls)
    }

    @Test
    fun `a child's steps count against its parent's step quota`() = runBlocking<Unit> {
        val parent = MeteredUpstreamLlmClient(delegatesFirst = true)
        val child = MeteredUpstreamLlmClient(stepSeats = listOf(HOST_ROLE, HOST_ROLE))

        // Two of the child's, the delegating step, and one more.
        val result = delegating(parent, child, RunPolicy(quotas = RunQuotas(steps = 4)))

        assertIs<StepOutcome.Success>(result.stepOutcomes[1])
        val tripped = assertIs<StepOutcome.Failure>(result.stepOutcomes[2])
        assertTrue(tripped.error.contains("executed 4 steps"), tripped.error)
    }

    @Test
    fun `a child's time is not counted twice`() = runBlocking<Unit> {
        val parent = MeteredUpstreamLlmClient(delegatesFirst = true, onStep = { clock.advance(5.minutes) })
        val child = MeteredUpstreamLlmClient(stepSeats = listOf(HOST_ROLE), onStep = { clock.advance(10.minutes) })

        val result = delegating(parent, child, RunPolicy(quotas = RunQuotas(wallClock = 15.minutes)))

        assertIs<StepOutcome.Success>(result.stepOutcomes[1], "ten of the fifteen minutes had gone, not twenty")
        assertEquals("Quota.Time", assertIs<StepOutcome.Failure>(result.stepOutcomes[2]).tripped?.rule)
    }

    @Test
    fun `a child is held to what its parent has left`() = runBlocking<Unit> {
        val parent = MeteredUpstreamLlmClient(delegatesFirst = true)
        val child = MeteredUpstreamLlmClient(stepSeats = listOf(HOST_ROLE, HOST_ROLE))

        val result = delegating(
            parent,
            child,
            RunPolicy(quotas = RunQuotas(tokens = STEP_TOKENS)),
            childQuotas = RunQuotas(tokens = 1_000_000),
        )

        assertEquals(1, child.stepCalls, "its second step would have passed its own quota and not the parent's")
        val failed = assertIs<StepOutcome.Failure>(result.stepOutcomes[0])
        assertTrue(failed.error.contains("Delegated run: Partial"), failed.error)
        assertEquals(0, parent.stepCalls)
    }

    @Test
    fun `a parent with nothing left opens no child`() = runBlocking<Unit> {
        val child = MeteredUpstreamLlmClient(stepSeats = listOf(HOST_ROLE))

        // The delegating step is itself the one step the quota allows.
        val result = delegating(
            MeteredUpstreamLlmClient(delegatesFirst = true),
            child,
            RunPolicy(quotas = RunQuotas(steps = 1)),
        )

        val refused = assertIs<StepOutcome.Failure>(result.stepOutcomes[0])
        assertTrue(refused.error.contains("no steps to spend"), refused.error)
        assertEquals(0, child.stepCalls)
        assertTrue(record(result.runId).none { it.event is DelegationEvent })
    }

    @Test
    fun `a child is billed to the seat that briefed it and to no other`() = runBlocking<Unit> {
        // The child's own seat has the parent scout's role name, and is not the parent's scout.
        val parent = MeteredUpstreamLlmClient(
            stepSeats = listOf(HOST_ROLE, HOST_ROLE, SCOUT_ROLE),
            delegatesFirst = true,
        )
        val child = MeteredUpstreamLlmClient(stepSeats = listOf(SCOUT_ROLE))
        val scout = MeteredUpstreamLlmClient()

        val result = delegating(
            parent,
            child,
            RunPolicy(
                quotas = RunQuotas(
                    seats = listOf(
                        SeatQuota(HOST_ROLE, tokens = STEP_TOKENS),
                        SeatQuota(SCOUT_ROLE, tokens = STEP_TOKENS),
                    ),
                ),
            ),
            childRole = SCOUT_ROLE,
            scout = scout,
        )

        assertIs<StepOutcome.Success>(result.stepOutcomes[0])
        assertEquals("Quota.Tokens:planner", assertIs<StepOutcome.Failure>(result.stepOutcomes[1]).tripped?.rule)
        assertIs<StepOutcome.Success>(result.stepOutcomes[2])
        assertEquals(1, scout.stepCalls)
    }

    /** Runs a parent whose first step hands work to a one-seat child on [child]. */
    private suspend fun delegating(
        parent: MeteredUpstreamLlmClient,
        child: MeteredUpstreamLlmClient,
        policy: RunPolicy,
        childQuotas: RunQuotas = RunQuotas.None,
        childRole: RoleId = HOST_ROLE,
        scout: UpstreamLlmClient? = null,
    ): RunResult {
        val delegation = Delegation.of(
            roster = RosterConfig(
                host = childRole,
                roles = listOf(RoleConfig(id = childRole, title = "Lead", instructions = PROMPT)),
            ),
            seats = listOf(
                HostedAgent(
                    id = "seat-child",
                    role = childRole,
                    aiConfiguration = AI_CONFIGURATION,
                    upstreamLlmClient = child,
                ),
            ),
            policy = RunPolicy(quotas = childQuotas),
            maxChildren = 1,
        )
        val childHost = rosterRunHost(createEventApi = door::doorFor, agentScope = scope)
        val run = openRun(
            parent,
            policy,
            scout = scout,
            tools = setOf(delegateTool(DELEGATE_TOOL, childHost, delegation)),
        )
        return run.execute().also { run.close() }
    }

    // ========================================================================
    // Fixture
    // ========================================================================

    /**
     * A seat's transport. PERCEIVE and PLAN report no usage; each reasoning step reports
     * [STEP_TOKENS] and [STEP_USD] and runs [onStep], so a step is what moves the spend and
     * the clock. The host's plan is one step per entry of [stepSeats], on that seat.
     */
    private class MeteredUpstreamLlmClient(
        private val stepSeats: List<RoleId> = listOf(HOST_ROLE, HOST_ROLE, HOST_ROLE),
        private val takes: Long = 0,
        private val onStep: () -> Unit = {},
        private val stepInputTokens: Int = STEP_INPUT_TOKENS,
        private val delegatesFirst: Boolean = false,
    ) : UpstreamLlmClient {

        private val atOnce = AtomicInteger()
        private val most = AtomicInteger()
        val mostAtOnce: Int get() = most.get()

        private val stepPrompts = CopyOnWriteArrayList<String>()

        val stepCalls: Int get() = stepPrompts.size

        override suspend fun callDetailed(
            request: ChatCompletionRequest,
            configuration: AIConfiguration,
        ): UpstreamCompletion {
            val completion = call(request, configuration)
            return UpstreamCompletion(
                completion = completion,
                served = ServedBy(
                    providerId = "anthropic",
                    modelId = configuration.model.name,
                    estimatedCostUsd = STEP_USD.takeIf { completion.usage != null },
                ),
            )
        }

        override suspend fun call(
            request: ChatCompletionRequest,
            configuration: AIConfiguration,
        ): ChatCompletion {
            val prompt = request.messages.joinToString("\n") { it.content.orEmpty() }
            val isStep = prompt.contains(REASONING_STEP_MARKER)
            val answer = when {
                prompt.contains("perception module") -> PERCEPTION_JSON
                isStep -> "step conclusion ${stepPrompts.size + 1}"
                else -> planJson(
                    *stepSeats.mapIndexed { index, seat ->
                        if (delegatesFirst && index == 0) {
                            DELEGATE_STEP
                        } else {
                            planStep(STEPS[index], toolToUse = null, seat = seat.value)
                        }
                    }.toTypedArray(),
                )
            }
            if (isStep) {
                stepPrompts += prompt
                most.accumulateAndGet(atOnce.incrementAndGet(), ::maxOf)
                delay(takes)
                atOnce.decrementAndGet()
                onStep()
            }
            return ChatCompletion(
                id = generateUUID("metered-completion"),
                created = 0L,
                model = ModelId(configuration.model.name),
                choices = listOf(
                    ChatChoice(index = 0, message = ChatMessage(role = ChatRole.Assistant, content = answer)),
                ),
                usage = if (isStep) {
                    Usage(
                        promptTokens = stepInputTokens,
                        completionTokens = STEP_OUTPUT_TOKENS,
                        totalTokens = stepInputTokens + STEP_OUTPUT_TOKENS,
                    )
                } else {
                    null
                },
            )
        }
    }

    /** A decision endpoint that answers every question and reports one token for the call. */
    private object OneTokenJudge : UpstreamDecisionClient {
        private val answers = DeterministicDecisionClient(name = "test-judge") { _, question ->
            question.answerKeys.first()
        }

        override suspend fun decide(request: DecisionRequest, configuration: AIConfiguration): DecisionResponse =
            answers.decide(request, configuration).copy(usage = TokenUsage(inputTokens = 1, outputTokens = 0))
    }

    /** One run, with a seat more for each of [scout]'s and [writer]'s transports there is. */
    private suspend fun openRun(
        transport: UpstreamLlmClient,
        policy: RunPolicy,
        scout: UpstreamLlmClient? = null,
        judge: UpstreamDecisionClient? = null,
        writer: UpstreamLlmClient? = null,
        tools: Set<Tool<*>> = emptySet(),
    ): HostedRun =
        rosterRunHost(createEventApi = door::doorFor, agentScope = scope).open(
            roster = RosterConfig(
                host = HOST_ROLE,
                roles = listOf(
                    RoleConfig(
                        id = HOST_ROLE,
                        title = "Host",
                        instructions = PROMPT,
                        tools = setOf(DELEGATE_TOOL),
                    ),
                    RoleConfig(id = SCOUT_ROLE, title = "Scout", instructions = PROMPT),
                    RoleConfig(id = WRITER_ROLE, title = "Writer", instructions = PROMPT),
                ),
            ),
            seats = buildMap {
                put(
                    HOST_ROLE,
                    HostedAgent(
                        id = HOST_ID,
                        role = HOST_ROLE,
                        charter = "You are the host of this run.",
                        aiConfiguration = AI_CONFIGURATION,
                        upstreamLlmClient = transport,
                        upstreamDecisionClient = judge,
                    ),
                )
                scout?.let {
                    put(
                        SCOUT_ROLE,
                        HostedAgent(
                            id = SCOUT_ID,
                            role = SCOUT_ROLE,
                            aiConfiguration = AI_CONFIGURATION,
                            upstreamLlmClient = it,
                        ),
                    )
                }
                writer?.let {
                    put(
                        WRITER_ROLE,
                        HostedAgent(
                            id = WRITER_ID,
                            role = WRITER_ROLE,
                            aiConfiguration = AI_CONFIGURATION,
                            upstreamLlmClient = it,
                        ),
                    )
                }
            },
            goal = goal(GOAL_TEXT),
            tools = tools,
            policy = policy,
        )

    /** The run's record, read the way the Breaker reads it. */
    private suspend fun record(runId: String): List<StoredEvent> =
        door.repository.getEventsByRunId(runId).getOrThrow()

    private companion object {
        const val SDK_ID = "hosted-run-quota-test-sdk"
        const val HOST_ID = "seat-host"
        const val SCOUT_ID = "seat-scout"
        const val WRITER_ID = "seat-writer"
        const val GOAL_TEXT = "Summarise the retry policy"

        const val STEP_INPUT_TOKENS = 400
        const val STEP_OUTPUT_TOKENS = 100
        const val STEP_TOKENS: Long = 500L
        const val STEP_USD = 0.25

        /** How `SparkBasedAgent` opens the prompt for a step that nominates no tool. */
        const val REASONING_STEP_MARKER = "You are carrying out one step of a plan"

        val STEPS = listOf("Read the retry policy", "Compare it with the spec", "Write the summary")

        const val DELEGATE_TOOL = "delegate"

        val START: Instant = Instant.parse("2026-10-11T12:00:00Z")
        val HOST_ROLE = RoleId("planner")
        val SCOUT_ROLE = RoleId("scout")
        val WRITER_ROLE = RoleId("writer")

        val DELEGATE_STEP: String =
            planStep("Hand it over", SeatTool(HOST_ROLE, DELEGATE_TOOL).id, HOST_ROLE.value).dropLast(1) +
                """, "arguments": {"problem": "p", "acceptanceCriteria": ["a"], "contextSummary": "c",""" +
                """ "decisions": [], "handoffContract": "h"}}"""

        val PROMPT = PromptRef(id = "test-prompt", version = 1)
        val AI_CONFIGURATION = AIConfiguration_Default(
            provider = AIProvider_Anthropic,
            model = AIModel_Claude.Sonnet_5,
        )
    }
}
