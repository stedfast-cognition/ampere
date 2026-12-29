package link.socket.ampere.propel

import com.aallam.openai.api.chat.ChatCompletionRequest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import link.socket.ampere.agents.config.OutputBudgets
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.model.AIModel_OpenAI
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.domain.ai.provider.AIProvider_OpenAI
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.RosterConfig

/**
 * AMPR-546: the output cap of each of a seat's phase calls is the seat's
 * [HostedAgent.outputBudgets], read off the requests its transport is sent.
 *
 * One cycle of one reasoning step under [LearnPolicy.ModelBacked] is one call per budget:
 * PERCEIVE, PLAN, the step, LEARN.
 *
 * `runBlocking`, not `runTest`: a door's publish hops to the IO dispatcher and a virtual
 * clock walks straight past it.
 */
class HostedRunOutputBudgetTest {

    private lateinit var scope: CoroutineScope
    private lateinit var door: InMemoryEventDoor.Handle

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
    fun `a seat with no budget sends the caps it always sent`() = runBlocking<Unit> {
        val transport = recordingTransport()

        runToClose(seat(transport))

        assertEquals(DEFAULT_CAPS, transport.capsByCall())
    }

    @Test
    fun `a plan budget is sent on PLAN and on no other call`() = runBlocking<Unit> {
        val transport = recordingTransport()

        runToClose(seat(transport, budgets = OutputBudgets(plan = 3000)))

        assertEquals(DEFAULT_CAPS + (PLAN to 3000), transport.capsByCall())
    }

    @Test
    fun `every budget reaches its own call`() = runBlocking<Unit> {
        val transport = recordingTransport()

        runToClose(
            seat(transport, budgets = OutputBudgets(perceive = 501, plan = 1002, learn = 1003, reasoningStep = 4004)),
        )

        assertEquals(mapOf(PERCEIVE to 501, PLAN to 1002, STEP to 4004, LEARN to 1003), transport.capsByCall())
    }

    /** OpenAI's own endpoint takes the cap under another name (AMPR-501); it is the same budget. */
    @Test
    fun `a budget reaches the OpenAI route as max completion tokens`() = runBlocking<Unit> {
        val transport = recordingTransport()

        runToClose(seat(transport, budgets = OutputBudgets(plan = 3000), aiConfiguration = OPENAI))

        assertEquals(DEFAULT_CAPS + (PLAN to 3000), transport.capsByCall())
        assertEquals(listOf(null, null, null, null), transport.requests.map { it.maxTokens })
    }

    @Test
    fun `a budget is the seat's own and not the run's`() = runBlocking<Unit> {
        val hostTransport = recordingTransport(stepSeat = DOER_ROLE)
        val doerTransport = recordingTransport()

        runToClose(
            seat(hostTransport, budgets = OutputBudgets(reasoningStep = 6000)),
            seat(doerTransport, role = DOER_ROLE, budgets = OutputBudgets(plan = 3000, reasoningStep = 2500)),
        )

        assertEquals(DEFAULT_CAPS - STEP, hostTransport.capsByCall())
        assertEquals(mapOf(STEP to 2500), doerTransport.capsByCall())
    }

    // ========================================================================
    // Fixture
    // ========================================================================

    private fun recordingTransport(stepSeat: RoleId = HOST_ROLE) = CountingUpstreamLlmClient { prompt ->
        when (callOf(prompt)) {
            PERCEIVE -> PERCEPTION_JSON
            PLAN -> planJson(planStep("Decide the approach", toolToUse = null, seat = stepSeat.value))
            STEP -> "the approach is decided"
            else -> "[]"
        }
    }

    /** What the service was asked to cap each call at, whichever name the route sends it under. */
    private fun CountingUpstreamLlmClient.capsByCall(): Map<String, Int?> {
        val calls = prompts.zip(requests).map { (prompt, request) -> callOf(prompt) to request.outputCap() }
        assertEquals(calls.size, calls.map { it.first }.toSet().size, "one call of each kind: $calls")
        return calls.toMap()
    }

    private fun ChatCompletionRequest.outputCap(): Int? = maxTokens ?: maxCompletionTokens

    private fun callOf(prompt: String): String = when {
        prompt.contains("perception module") -> PERCEIVE
        prompt.contains("You are carrying out one step of a plan") -> STEP
        prompt.contains(LEARN_MARKER) -> LEARN
        else -> PLAN
    }

    private fun seat(
        transport: CountingUpstreamLlmClient,
        role: RoleId = HOST_ROLE,
        budgets: OutputBudgets? = null,
        aiConfiguration: AIConfiguration = ANTHROPIC,
    ): HostedAgent {
        val seat = HostedAgent(
            id = "seat-${role.value}",
            role = role,
            aiConfiguration = aiConfiguration,
            upstreamLlmClient = transport,
        )
        return budgets?.let { seat.copy(outputBudgets = it) } ?: seat
    }

    private suspend fun runToClose(vararg seats: HostedAgent) {
        val run = rosterRunHost(createEventApi = door::doorFor, agentScope = scope).open(
            roster = RosterConfig(
                host = HOST_ROLE,
                roles = seats.map { RoleConfig(id = it.role, title = it.role.value, instructions = PROMPT) },
            ),
            seats = seats.associateBy { it.role },
            goal = goal("Summarise the retry policy"),
            tools = emptySet(),
            policy = RunPolicy(learn = LearnPolicy.ModelBacked),
        )
        assertEquals(RunStatus.Succeeded, run.execute().status)
        run.close()
    }

    private companion object {
        const val SDK_ID = "hosted-run-output-budget-test-sdk"

        const val PERCEIVE = "PERCEIVE"
        const val PLAN = "PLAN"
        const val STEP = "STEP"
        const val LEARN = "LEARN"

        /** How `OutcomeEvaluator` opens its prompt. */
        const val LEARN_MARKER = "learning module"

        val DEFAULT_CAPS: Map<String, Int?> = mapOf(PERCEIVE to 500, PLAN to 1000, STEP to 4000, LEARN to 1000)

        val HOST_ROLE = RoleId("planner")
        val DOER_ROLE = RoleId("doer")
        val PROMPT = PromptRef(id = "test-prompt", version = 1)
        val ANTHROPIC = AIConfiguration_Default(
            provider = AIProvider_Anthropic,
            model = AIModel_Claude.Sonnet_5,
        )
        val OPENAI = AIConfiguration_Default(
            provider = AIProvider_OpenAI,
            model = AIModel_OpenAI.GPT_6_Sol,
        )
    }
}
