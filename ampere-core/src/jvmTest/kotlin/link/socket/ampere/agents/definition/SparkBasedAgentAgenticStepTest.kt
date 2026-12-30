package link.socket.ampere.agents.definition

import com.aallam.openai.api.chat.ToolChoice
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import link.socket.ampere.agents.definition.code.CodeState
import link.socket.ampere.agents.domain.cognition.CognitiveAffinity
import link.socket.ampere.agents.domain.event.ProviderCallCompletedEvent
import link.socket.ampere.agents.domain.event.ProviderCallStartedEvent
import link.socket.ampere.agents.domain.outcome.ContentOrigin
import link.socket.ampere.agents.domain.reasoning.StepResult
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.agents.execution.DATA_BLOCK_BEGIN
import link.socket.ampere.agents.execution.executor.FunctionExecutor
import link.socket.ampere.agents.execution.request.ExecutionRequest
import link.socket.ampere.agents.execution.tools.Tool
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.propel.PlanGate
import link.socket.ampere.propel.ScriptedTurnsClient
import link.socket.ampere.propel.StepLoop
import link.socket.ampere.propel.StepLoopControls
import link.socket.ampere.propel.asked
import link.socket.ampere.propel.callTools
import link.socket.ampere.propel.clippedTo
import link.socket.ampere.propel.dispatchPlanStep
import link.socket.ampere.propel.goal
import link.socket.ampere.propel.recordingTool
import link.socket.ampere.propel.say
import link.socket.ampere.propel.taking
import link.socket.ampere.propel.toolMessages
import link.socket.ampere.propel.wireNames

/**
 * AMPR-556: a tool-less step worked over several model turns with the seat's own tools.
 *
 * The agent, its reasoning unit, engine and executor are the real ones; the transport is a
 * fake that plays a script. What a hosted run puts around this is `HostedRunStepLoopTest`'s.
 */
class SparkBasedAgentAgenticStepTest {

    private lateinit var scope: CoroutineScope
    private lateinit var door: InMemoryEventDoor.Handle
    private val dispatched = CopyOnWriteArrayList<ExecutionRequest<*>>()
    private val search = recordingTool("scout/search", "found it", dispatched).taking()
    private val wireName = "scout_search"

    @BeforeTest
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        door = InMemoryEventDoor.open(agentId = "looping-agent", scope = scope)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        door.close()
    }

    @Test
    fun `the tool runs once per call and the closing text is the step's result`() = runBlocking<Unit> {
        val client = ScriptedTurnsClient(
            listOf(
                callTools(wireName to """{"q":"a"}"""),
                callTools(wireName to """{"q":"b"}"""),
                say(" Both are done. "),
            ),
        )

        val result = assertIs<StepResult.Success>(run(client))

        assertEquals("Both are done.", result.details)
        assertEquals(ContentOrigin.External, result.origin, "it was reasoned from what a tool returned")
        assertEquals(listOf("a", "b"), dispatched.asked())
        assertEquals(3, client.requests.size)
        assertTrue(client.requests.all { it.toolChoice == ToolChoice.Auto })
        assertTrue(client.others.isEmpty(), "no parameter call was made")

        val shown = client.requests.last().toolMessages()
        assertEquals(2, shown.size)
        shown.forEach {
            assertEquals(1, it.content.orEmpty().lines().count { line -> line == DATA_BLOCK_BEGIN })
            assertContains(it.content.orEmpty(), "[external] found it")
        }

        val events = door.repository.getAllEvents().getOrThrow()
        assertEquals(3, events.count { it is ProviderCallStartedEvent }, "one provider-call pair a turn")
        assertEquals(3, events.count { it is ProviderCallCompletedEvent })
    }

    @Test
    fun `every call of one turn is answered and the ones that cannot run cost nothing`() = runBlocking<Unit> {
        val client = ScriptedTurnsClient(
            listOf(
                callTools(
                    "made_up" to "{}",
                    wireName to """{"q":null}""",
                    wireName to """{"q":""",
                    wireName to """{"q":"a"}""",
                ),
                say("Done."),
            ),
        )

        assertIs<StepResult.Success>(run(client))

        assertEquals(listOf("a"), dispatched.asked(), "only the call that could run did")
        val answers = client.requests.last().toolMessages()
        assertEquals(listOf("call-0", "call-1", "call-2", "call-3"), answers.map { it.toolCallId?.id })
        assertContains(answers[0].content.orEmpty(), "[own] Nothing ran: there is no tool named 'made_up'")
        assertContains(answers[1].content.orEmpty(), "required argument 'q' is missing")
        assertContains(answers[2].content.orEmpty(), "not one JSON object")
        assertEquals(2, client.requests.size)
        assertTrue(client.others.isEmpty(), "bad arguments never become a parameter call")
    }

    @Test
    fun `the last turn keeps the tools and may not call them`() = runBlocking<Unit> {
        val calling = callTools(wireName to """{"q":"a"}""")
        val client = ScriptedTurnsClient(listOf(calling, say("Enough.")))

        val result = assertIs<StepResult.Success>(run(client, StepLoop.Bounded(maxTurns = 2)))

        assertEquals("Enough.", result.details)
        assertEquals(listOf<ToolChoice?>(ToolChoice.Auto, ToolChoice.None), client.requests.map { it.toolChoice })
        assertEquals(client.requests[0].tools, client.requests[1].tools)

        val silent = assertIs<StepResult.Failure>(
            run(ScriptedTurnsClient(listOf(calling, calling)), StepLoop.Bounded(maxTurns = 2)),
        )
        assertContains(silent.error, "maxTurns = 2")
    }

    @Test
    fun `a token cap closes the step early and one with no room makes no call`() = runBlocking<Unit> {
        val calling = callTools(wireName to """{"q":"a"}""")
        val cap = agent(ScriptedTurnsClient(emptyList())).agentConfiguration.cognitiveConfig.outputBudgets.reasoningStep

        // Room for one turn and not for the turn after it.
        val closing = ScriptedTurnsClient(listOf(say("From what I know.")))
        assertIs<StepResult.Success>(run(closing, StepLoop.Bounded(maxTokens = cap * 2)))
        assertEquals(ToolChoice.None, closing.requests.single().toolChoice)

        val none = ScriptedTurnsClient(listOf(calling))
        val failed = assertIs<StepResult.Failure>(run(none, StepLoop.Bounded(maxTokens = cap)))
        assertContains(failed.error, "maxTokens = $cap")
        assertTrue(none.requests.isEmpty())
    }

    @Test
    fun `a transport that carries no tools gets the request it got before`() = runBlocking<Unit> {
        val before = ScriptedTurnsClient(listOf(say("Thought.")), carries = false)
        dispatchPlanStep(agent(before), STEP, STEP, emptyList())

        val client = ScriptedTurnsClient(listOf(say("Thought.")), carries = false)
        val result = assertIs<StepResult.Success>(run(client))

        assertEquals("Thought.", result.details)
        assertEquals(before.requests.toList(), client.requests.toList())
        assertNull(client.requests.single().tools)
    }

    @Test
    fun `only tools that declare their arguments and have no strategy are offered`() = runBlocking<Unit> {
        val plain = recordingTool("plain", "x", dispatched)

        assertEquals(
            listOf("scout/search"),
            agent(ScriptedTurnsClient(emptyList()), plain, search).loopTools().map { it.id },
        )

        val client = ScriptedTurnsClient(listOf(say("Thought.")))
        assertIs<StepResult.Success>(run(client, tools = arrayOf(plain)))
        assertNull(client.requests.single().tools, "a seat with nothing to offer runs a plain reasoning step")
    }

    @Test
    fun `wire names are safe and stay apart`() {
        val tools = listOf("a/b", "a_b", "9 lives", "x".repeat(80)).map { recordingTool(it, "", dispatched) }

        assertEquals(listOf("a_b", "a_b_2", "_9_lives", "x".repeat(64)), wireNames(tools).keys.toList())
    }

    @Test
    fun `a long result keeps its opening and its end`() {
        val text = "start " + "-".repeat(500) + " end"

        val clipped = text.clippedTo(100)

        assertEquals(100, clipped.length)
        assertTrue(clipped.startsWith("start ") && clipped.endsWith(" end") && clipped.contains("(truncated)"))
        assertEquals("short", "short".clippedTo(100))
        assertEquals("sta", text.clippedTo(3))
    }

    @Test
    fun `a loop takes two turns at least`() {
        assertFailsWith<IllegalArgumentException> { StepLoop.Bounded(maxTurns = 1) }
    }

    private suspend fun run(
        client: ScriptedTurnsClient,
        bounds: StepLoop.Bounded = StepLoop.Bounded(),
        tools: Array<Tool<*>> = arrayOf(search),
    ): StepResult = dispatchPlanStep(
        agent = agent(client, *tools),
        step = STEP,
        parentTask = STEP,
        priorResults = emptyList(),
        loop = StepLoopControls(bounds = bounds, gate = PlanGate.Pass, showingExternal = {}),
    )

    private fun agent(client: ScriptedTurnsClient, vararg tools: Tool<*>): SparkBasedAgent<CodeState> = SparkBasedAgent(
        agentId = "looping-agent",
        cognitiveAffinity = CognitiveAffinity.ANALYTICAL,
        initialState = CodeState.blank,
        _additionalTools = tools.toSet(),
        _eventApi = door.api,
        _aiConfiguration = AIConfiguration_Default(provider = AIProvider_Anthropic, model = AIModel_Claude.Sonnet_5),
        _upstreamLlmClient = client,
        _observabilityScope = scope,
        _executor = FunctionExecutor.create(),
        _runId = "run-ampr-556",
    )

    private companion object {
        val STEP = goal("Find out what is open", id = "step-1")
    }
}
