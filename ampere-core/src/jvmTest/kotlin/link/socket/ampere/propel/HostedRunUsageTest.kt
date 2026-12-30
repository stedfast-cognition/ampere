package link.socket.ampere.propel

import com.aallam.openai.api.chat.ChatChoice
import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.model.ModelId
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import link.socket.ampere.agents.domain.cognition.sparks.CognitivePhase
import link.socket.ampere.agents.domain.event.CognitiveEvent
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.agents.events.utils.generateUUID
import link.socket.ampere.api.model.TokenUsage
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.llm.ServedBy
import link.socket.ampere.llm.UpstreamCompletion
import link.socket.ampere.llm.UpstreamLlmClient
import link.socket.ampere.llm.decide.DeterministicDecisionClient
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.RosterConfig
import link.socket.ampere.trace.AgentUsage
import link.socket.ampere.trace.ArcTraceProjection
import link.socket.ampere.trace.CallUsage

/**
 * AMPR-543: a hosted run says what it cost, per seat, and the numbers are the transport's.
 *
 * Drives the production wiring over an in-memory door with two seats, each on a transport
 * that keeps a tally of what it reported. `runBlocking`, not `runTest`: a door's publish hops
 * to the IO dispatcher and a virtual clock walks straight past it.
 */
class HostedRunUsageTest {

    private lateinit var scope: CoroutineScope
    private lateinit var door: InMemoryEventDoor.Handle

    private val hostTransport = TallyingUpstreamLlmClient(
        modelId = "claude-sonnet-5",
        perCall = TokenUsage(1_000, 100, 0.02, cacheReadInputTokens = 600, cacheWriteInputTokens = 50),
        answer = hostAnswers { planJson(planStep("Read the policy", toolToUse = null, seat = SCOUT_ROLE.value)) },
    )
    private val scoutTransport = TallyingUpstreamLlmClient(
        modelId = "claude-haiku-4-5",
        perCall = TokenUsage(200, 20, 0.001),
        answer = fixedAnswer { "the policy allows three attempts" },
    )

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
    fun `each seat's usage is what its transport reported`() = runBlocking<Unit> {
        val run = openRun(RunPolicy())
        val result = run.execute()

        val usage = assertNotNull(result.usage)
        assertEquals(RunStatus.Succeeded, result.status)
        val bySeat = usage.byAgent.associateBy { it.seat }
        assertEquals(setOf<String?>(HOST_ROLE.value, SCOUT_ROLE.value), bySeat.keys)
        assertUsage(HOST_ID, hostTransport, bySeat.getValue(HOST_ROLE.value))
        assertUsage(SCOUT_ID, scoutTransport, bySeat.getValue(SCOUT_ROLE.value))

        assertEquals(hostTransport.calls.size + scoutTransport.calls.size, usage.total.modelCalls)
        assertEquals(setOf("claude-sonnet-5", "claude-haiku-4-5"), usage.byModel.map { it.modelId }.toSet())
        assertEquals(
            listOf(CognitivePhase.PERCEIVE, CognitivePhase.PLAN, CognitivePhase.EXECUTE),
            usage.byPhase.map { it.phase },
        )
        assertTrue(usage.wallClockMs >= 0)
        run.close()
    }

    @Test
    fun `usage read after close adds the call LEARN made`() = runBlocking<Unit> {
        val run = openRun(RunPolicy(learn = LearnPolicy.ModelBacked))
        val atExecute = assertNotNull(run.execute().usage)
        run.close()
        val atClose = run.usage().getOrThrow()

        assertTrue(atExecute.byPhase.none { it.phase == CognitivePhase.LEARN }, "${atExecute.byPhase}")
        val learn = atClose.byPhase.single { it.phase == CognitivePhase.LEARN }
        assertEquals(1, learn.usage.modelCalls)
        assertEquals(atExecute.total.modelCalls + 1, atClose.total.modelCalls)
        assertEquals(atExecute.total.inputTokens + 1_000, atClose.total.inputTokens)
        assertEquals(atExecute, run.execute().usage, "the result keeps what it said when it settled")

        // One fold: the trace of the same run says the same.
        assertEquals(atClose, ArcTraceProjection(door.database).project(run.runId).getOrThrow().usage)
    }

    @Test
    fun `a judgment the run asked for names its seat and counts as one decision call`() = runBlocking<Unit> {
        val judge = DeterministicDecisionClient(name = "test-judge") { _, question -> question.answerKeys.first() }
        val run = openRun(RunPolicy(goalCheck = GoalCheck.Record), judge = judge)
        val usage = assertNotNull(run.execute().usage)
        run.close()

        val judgment = door.repository.getEventsByRunId(run.runId).getOrThrow()
            .mapNotNull { it.event as? CognitiveEvent.JudgmentRecorded }
            .single()
        assertEquals(HOST_ROLE.value, judgment.seat)
        assertEquals(1, usage.total.decisionCalls)
        assertEquals(1, usage.byAgent.single { it.seat == HOST_ROLE.value }.usage.decisionCalls)
    }

    @Test
    fun `a record this build cannot read in full leaves the usage unknown and the run as it was`() =
        runBlocking<Unit> {
            val run = openRun(RunPolicy())
            door.database.eventStoreQueries.insertEvent(
                event_id = "future-1",
                event_type = "EventFromTheFuture",
                source_id = HOST_ID,
                timestamp = 1,
                payload = """{"type":"EventFromTheFuture","eventId":"future-1"}""",
                run_id = run.runId,
                sequence = 1_000_000,
                caused_by = null,
                recorded_at = 1,
                truncated = 0,
            )

            val result = run.execute()
            run.close()

            assertEquals(RunStatus.Succeeded, result.status)
            assertNull(result.usage)
            assertTrue(run.usage().isFailure)
        }

    // ========================================================================
    // Fixture
    // ========================================================================

    private fun assertUsage(agentId: String, transport: TallyingUpstreamLlmClient, reported: AgentUsage) {
        assertEquals(agentId, reported.agentId)
        val expected = CallUsage(
            modelCalls = transport.calls.size,
            inputTokens = transport.calls.sumOf { (it.inputTokens ?: 0).toLong() },
            outputTokens = transport.calls.sumOf { (it.outputTokens ?: 0).toLong() },
            cacheReadInputTokens = transport.calls.sumOf { (it.cacheReadInputTokens ?: 0).toLong() },
            cacheWriteInputTokens = transport.calls.sumOf { (it.cacheWriteInputTokens ?: 0).toLong() },
            latencyMs = transport.calls.size * CALL_LATENCY_MS,
        )
        assertTrue(transport.calls.isNotEmpty(), "$agentId made no call")
        assertEquals(expected, reported.usage.copy(estimatedUsd = null))
        assertEquals(
            transport.calls.sumOf { it.estimatedCost ?: 0.0 },
            assertNotNull(reported.usage.estimatedUsd),
            absoluteTolerance = 1e-9,
        )
    }

    /** A transport that reports [perCall] for every call, and keeps what it reported in [calls]. */
    private class TallyingUpstreamLlmClient(
        private val modelId: String,
        private val perCall: TokenUsage,
        private val answer: (String) -> String,
    ) : UpstreamLlmClient {

        val calls: MutableList<TokenUsage> = CopyOnWriteArrayList()

        override suspend fun callDetailed(
            request: ChatCompletionRequest,
            configuration: AIConfiguration,
        ): UpstreamCompletion {
            val completion = call(request, configuration)
            calls += perCall
            return UpstreamCompletion(
                completion = completion,
                served = ServedBy(
                    providerId = "anthropic",
                    modelId = modelId,
                    usage = perCall,
                    estimatedCostUsd = perCall.estimatedCost,
                    latencyMs = CALL_LATENCY_MS,
                ),
            )
        }

        override suspend fun call(request: ChatCompletionRequest, configuration: AIConfiguration): ChatCompletion =
            ChatCompletion(
                id = generateUUID("tallied-completion"),
                created = 0L,
                model = ModelId(modelId),
                choices = listOf(
                    ChatChoice(
                        index = 0,
                        message = ChatMessage(
                            role = ChatRole.Assistant,
                            content = answer(request.messages.joinToString("\n") { it.content.orEmpty() }),
                        ),
                    ),
                ),
                usage = null,
            )
    }

    private suspend fun openRun(policy: RunPolicy, judge: DeterministicDecisionClient? = null): HostedRun =
        rosterRunHost(createEventApi = door::doorFor, agentScope = scope).open(
            roster = RosterConfig(
                host = HOST_ROLE,
                roles = listOf(
                    RoleConfig(id = HOST_ROLE, title = "Host", instructions = PROMPT),
                    RoleConfig(id = SCOUT_ROLE, title = "Scout", instructions = PROMPT),
                ),
            ),
            seats = mapOf(
                HOST_ROLE to HostedAgent(
                    id = HOST_ID,
                    role = HOST_ROLE,
                    aiConfiguration = AI_CONFIGURATION,
                    upstreamLlmClient = hostTransport,
                    upstreamDecisionClient = judge,
                ),
                SCOUT_ROLE to HostedAgent(
                    id = SCOUT_ID,
                    role = SCOUT_ROLE,
                    aiConfiguration = AI_CONFIGURATION,
                    upstreamLlmClient = scoutTransport,
                ),
            ),
            goal = goal("Summarise the retry policy"),
            tools = emptySet(),
            policy = policy,
        )

    private companion object {
        const val SDK_ID = "hosted-run-usage-test-sdk"
        const val HOST_ID = "seat-host"
        const val SCOUT_ID = "seat-scout"
        const val CALL_LATENCY_MS = 25L

        val HOST_ROLE = RoleId("planner")
        val SCOUT_ROLE = RoleId("scout")
        val PROMPT = PromptRef(id = "test-prompt", version = 1)
        val AI_CONFIGURATION = AIConfiguration_Default(
            provider = AIProvider_Anthropic,
            model = AIModel_Claude.Sonnet_5,
        )
    }
}
