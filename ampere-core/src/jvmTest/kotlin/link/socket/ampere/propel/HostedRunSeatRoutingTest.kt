package link.socket.ampere.propel

import com.aallam.openai.api.chat.ChatCompletionRequest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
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
import link.socket.ampere.agents.config.OutputBudgets
import link.socket.ampere.agents.definition.SparkBasedAgent
import link.socket.ampere.agents.domain.cognition.CognitiveAffinity
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.agents.domain.routing.CognitiveRelay
import link.socket.ampere.agents.domain.routing.CognitiveRelayImpl
import link.socket.ampere.agents.domain.routing.ExecutionTags
import link.socket.ampere.agents.domain.routing.RelayConfig
import link.socket.ampere.agents.domain.routing.RoutingContext
import link.socket.ampere.agents.domain.routing.RoutingResolution
import link.socket.ampere.agents.domain.routing.RoutingRule
import link.socket.ampere.agents.domain.state.AgentState
import link.socket.ampere.agents.domain.task.EffortLevel
import link.socket.ampere.agents.domain.task.ExecutionAssignment
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.agents.execution.request.ExecutionContext
import link.socket.ampere.agents.execution.tools.FunctionTool
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModelFeatures.RelativeReasoning
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.model.AIModel_OpenAI
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.domain.ai.provider.AIProvider_OpenAI
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.RosterConfig
import link.socket.ampere.roster.SeatTool

/**
 * AMPR-545: a hosted seat's declared model and effort are on every model call it makes, and
 * a [RoutingRule.ByRole] can name the seat.
 *
 * Read off what the relay was asked and what the transport was sent. One cycle whose plan is
 * a tool step with no arguments and a reasoning step, under [LearnPolicy.ModelBacked], makes
 * every kind of call a run has: PERCEIVE, PLAN, the tool's parameters, the step, LEARN.
 *
 * `runBlocking`, not `runTest`: a door's publish hops to the IO dispatcher and a virtual
 * clock walks straight past it.
 */
class HostedRunSeatRoutingTest {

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
    fun `every call of a seat that declares a model goes to the model its tag rule names`() = runBlocking<Unit> {
        val transport = transport()
        val relay = RecordingRelay(RoutingRule.ByTag(ExecutionTags.model(BIG_MODEL), BIG))

        runToClose(
            relay,
            Seated(role(HOST_ROLE, ExecutionAssignment(model = BIG_MODEL), tools = setOf(SEND_TOOL)), transport),
        )

        assertEquals(EVERY_CALL.associateWith { BIG.model.name }, transport.modelByCall())
        assertEquals(EVERY_CALL.size, relay.contexts.size)
        relay.contexts.forEach { context ->
            assertEquals(setOf(ExecutionTags.model(BIG_MODEL)), context.tags, "$context")
            assertEquals(HOST_ROLE.value, context.agentRole, "$context")
        }
    }

    @Test
    fun `a declared model is on the calls of its own seat and no other's`() = runBlocking<Unit> {
        val hostTransport = transport(stepSeat = DOER_ROLE)
        val doerTransport = transport()
        val relay = RecordingRelay(RoutingRule.ByTag(ExecutionTags.model(BIG_MODEL), BIG))

        runToClose(
            relay,
            Seated(role(HOST_ROLE), hostTransport),
            Seated(role(DOER_ROLE, ExecutionAssignment(model = BIG_MODEL), tools = setOf(SEND_TOOL)), doerTransport),
        )

        assertEquals(
            listOf(PERCEIVE, PLAN, LEARN).associateWith { DEFAULT.model.name },
            hostTransport.modelByCall(),
        )
        assertEquals(listOf(PARAMETERS, STEP).associateWith { BIG.model.name }, doerTransport.modelByCall())
    }

    @Test
    fun `two seats route apart by role id`() = runBlocking<Unit> {
        val hostTransport = transport(stepSeat = DOER_ROLE)
        val doerTransport = transport()
        val relay = RecordingRelay(
            RoutingRule.ByRole(HOST_ROLE.value, BIG),
            RoutingRule.ByRole(DOER_ROLE.value, THINKING),
        )

        runToClose(
            relay,
            Seated(role(HOST_ROLE), hostTransport),
            Seated(role(DOER_ROLE, tools = setOf(SEND_TOOL)), doerTransport),
        )

        assertEquals(listOf(PERCEIVE, PLAN, LEARN).associateWith { BIG.model.name }, hostTransport.modelByCall())
        assertEquals(listOf(PARAMETERS, STEP).associateWith { THINKING.model.name }, doerTransport.modelByCall())
    }

    @Test
    fun `a declared effort is the effort a thinking model is sent`() = runBlocking<Unit> {
        assertEquals("low", stepEffortFor(EffortLevel.LOW))
        assertEquals("medium", stepEffortFor(EffortLevel.MEDIUM))
        assertEquals("high", stepEffortFor(EffortLevel.HIGH))
        assertEquals("medium", stepEffortFor(effort = null), "the model's own default")
    }

    @Test
    fun `a declared effort needs no relay and stays under what each call's output cap affords`() =
        runBlocking<Unit> {
            val transport = transport()

            runToClose(
                relay = null,
                Seated(
                    role(HOST_ROLE, ExecutionAssignment(effort = EffortLevel.HIGH), tools = setOf(SEND_TOOL)),
                    transport,
                    configuration = THINKING,
                    budgets = OutputBudgets(plan = 5_000, reasoningStep = 9_000),
                ),
            )

            val efforts = transport.effortByCall()
            assertEquals("low", efforts[PERCEIVE], "500 tokens")
            assertEquals("medium", efforts[PLAN], "5,000 tokens")
            assertEquals("high", efforts[STEP], "9,000 tokens")
            assertEquals("low", efforts[LEARN], "1,000 tokens")
        }

    @Test
    fun `a features rule on reasoning matches a seat that declares the effort`() = runBlocking<Unit> {
        val transport = transport()
        val relay = RecordingRelay(RoutingRule.ByFeatures(reasoning = RelativeReasoning.HIGH, configuration = BIG))

        runToClose(
            relay,
            Seated(
                role(HOST_ROLE, ExecutionAssignment(effort = EffortLevel.HIGH), tools = setOf(SEND_TOOL)),
                transport,
            ),
        )

        assertEquals(EVERY_CALL.associateWith { BIG.model.name }, transport.modelByCall())
    }

    @Test
    fun `a seat with no execution sends the requests it always sent`() = runBlocking<Unit> {
        val transport = transport()
        val relay = RecordingRelay(
            RoutingRule.ByTag(ExecutionTags.model(BIG_MODEL), BIG),
            RoutingRule.ByFeatures(reasoning = RelativeReasoning.HIGH, configuration = BIG),
        )

        runToClose(
            relay,
            Seated(role(HOST_ROLE, tools = setOf(SEND_TOOL)), transport, configuration = THINKING),
        )

        assertEquals(EVERY_CALL.associateWith { THINKING.model.name }, transport.modelByCall())
        // Today's levels: the model's default of medium, under what each cap affords.
        val efforts = transport.effortByCall()
        assertEquals(
            mapOf(PERCEIVE to "low", PLAN to "low", STEP to "medium", LEARN to "low"),
            efforts - PARAMETERS,
        )
        relay.contexts.forEach { context ->
            assertEquals(emptySet(), context.tags, "$context")
            assertEquals(null, context.preferredReasoning, "$context")
        }
    }

    @Test
    fun `the role a prompt states is still the affinity's and not the seat's id`() = runBlocking<Unit> {
        val transport = transport()

        runToClose(
            RecordingRelay(),
            Seated(role(HOST_ROLE, ExecutionAssignment(model = BIG_MODEL), tools = setOf(SEND_TOOL)), transport),
        )

        val byCall = transport.prompts.associateBy(::callOf)
        listOf(PERCEIVE, PLAN, LEARN).forEach { call ->
            val prompt = byCall.getValue(call)
            assertTrue(prompt.contains("of an autonomous $AFFINITY_ROLE agent"), "$call\n$prompt")
        }
    }

    @Test
    fun `an agent outside a hosted run keeps its agent role`() = runBlocking<Unit> {
        val relay = RecordingRelay()
        val agent = SparkBasedAgent(
            agentId = "loner",
            cognitiveAffinity = CognitiveAffinity.INTEGRATIVE,
            initialState = AgentState(),
            _aiConfiguration = DEFAULT,
            _upstreamLlmClient = CountingUpstreamLlmClient { "an answer" },
            _cognitiveRelay = relay,
        )

        agent.callLLM("a question")

        val context = relay.contexts.single()
        assertEquals(AFFINITY_ROLE, context.agentRole)
        assertEquals(emptySet(), context.tags)
        assertEquals(null, context.preferredReasoning)
    }

    // ========================================================================
    // Fixture
    // ========================================================================

    /** The real relay over [rules], keeping every context it was asked to route. */
    private class RecordingRelay(
        vararg rules: RoutingRule,
        private val delegate: CognitiveRelay = CognitiveRelayImpl(RelayConfig(rules = rules.toList())),
    ) : CognitiveRelay by delegate {

        val contexts: MutableList<RoutingContext> = CopyOnWriteArrayList()

        override suspend fun resolveWithMetadata(
            context: RoutingContext,
            fallbackConfiguration: AIConfiguration,
        ): RoutingResolution {
            contexts += context
            return delegate.resolveWithMetadata(context, fallbackConfiguration)
        }
    }

    private class Seated(
        val role: RoleConfig,
        val transport: CountingUpstreamLlmClient,
        val configuration: AIConfiguration = DEFAULT,
        val budgets: OutputBudgets = OutputBudgets(),
    )

    private fun role(
        id: RoleId,
        execution: ExecutionAssignment? = null,
        tools: Set<String> = emptySet(),
    ) = RoleConfig(id = id, title = id.value, instructions = PROMPT, tools = tools, execution = execution)

    /** Answers every kind of call; its plan gives both steps to [stepSeat]. */
    private fun transport(stepSeat: RoleId = HOST_ROLE) = CountingUpstreamLlmClient { prompt ->
        when (callOf(prompt)) {
            PERCEIVE -> PERCEPTION_JSON
            PLAN -> planJson(
                planStep("Tell ops", toolToUse = SeatTool(stepSeat, SEND_TOOL).id, seat = stepSeat.value),
                planStep("Decide the approach", toolToUse = null, seat = stepSeat.value),
            )
            PARAMETERS -> """{"body": "the deploy is done"}"""
            STEP -> "the approach is decided"
            else -> "[]"
        }
    }

    private fun callOf(prompt: String): String = when {
        prompt.contains("Fill in the call arguments for one tool invocation.") -> PARAMETERS
        prompt.contains("perception module") -> PERCEIVE
        prompt.contains("You are carrying out one step of a plan") -> STEP
        prompt.contains("learning module") -> LEARN
        else -> PLAN
    }

    private fun CountingUpstreamLlmClient.modelByCall(): Map<String, String> =
        byCall { it.model.id }

    private fun CountingUpstreamLlmClient.effortByCall(): Map<String, String?> =
        byCall { it.reasoningEffort?.id }

    private fun <T> CountingUpstreamLlmClient.byCall(
        read: (ChatCompletionRequest) -> T,
    ): Map<String, T> {
        val calls = prompts.zip(requests).map { (prompt, request) -> callOf(prompt) to read(request) }
        assertEquals(calls.size, calls.map { it.first }.toSet().size, "one call of each kind: $calls")
        return calls.toMap()
    }

    /** What a step with room for `high` sends when its seat declares [effort]. */
    private suspend fun stepEffortFor(effort: EffortLevel?): String? {
        val transport = transport()
        runToClose(
            RecordingRelay(),
            Seated(
                role(HOST_ROLE, effort?.let { ExecutionAssignment(effort = it) }, tools = setOf(SEND_TOOL)),
                transport,
                configuration = THINKING,
                budgets = OutputBudgets(reasoningStep = 9_000),
            ),
        )
        return transport.effortByCall().getValue(STEP)
    }

    private suspend fun runToClose(relay: CognitiveRelay?, vararg seats: Seated) {
        val run = rosterRunHost(createEventApi = door::doorFor, agentScope = scope).open(
            roster = RosterConfig(host = HOST_ROLE, roles = seats.map { it.role }),
            seats = seats.associate { seated ->
                seated.role.id to HostedAgent(
                    id = "seat-${seated.role.id.value}",
                    role = seated.role.id,
                    aiConfiguration = seated.configuration,
                    cognitiveRelay = relay,
                    upstreamLlmClient = seated.transport,
                    outputBudgets = seated.budgets,
                )
            },
            goal = goal("Tell ops the deploy is done"),
            tools = setOf(sendTool()),
            policy = RunPolicy(learn = LearnPolicy.ModelBacked),
        )
        assertEquals(RunStatus.Succeeded, run.execute().status)
        run.close()
    }

    /** A tool with a schema, so a step that states no arguments needs a model call for them. */
    private fun sendTool(): FunctionTool<ExecutionContext.NoChanges> = FunctionTool(
        id = SEND_TOOL,
        name = "Send a message",
        description = "sends a message",
        requiredAgentAutonomy = AgentActionAutonomy.FULLY_AUTONOMOUS,
        executionFunction = { request ->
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

    private companion object {
        const val SDK_ID = "hosted-run-seat-routing-test-sdk"
        const val SEND_TOOL = "send_message"

        /** A consumer's own alias for a model, which is all Ampere ever sees of one. */
        const val BIG_MODEL = "the-big-one"

        /** What every hosted seat's prompts call it, whichever role it fills. */
        const val AFFINITY_ROLE = "Spark-Based Agent (INTEGRATIVE)"

        const val PERCEIVE = "PERCEIVE"
        const val PLAN = "PLAN"
        const val PARAMETERS = "PARAMETERS"
        const val STEP = "STEP"
        const val LEARN = "LEARN"
        val EVERY_CALL = listOf(PERCEIVE, PLAN, PARAMETERS, STEP, LEARN)

        val HOST_ROLE = RoleId("planner")
        val DOER_ROLE = RoleId("doer")
        val PROMPT = PromptRef(id = "test-prompt", version = 1)

        val DEFAULT = AIConfiguration_Default(AIProvider_OpenAI, AIModel_OpenAI.GPT_4_1)
        val BIG = AIConfiguration_Default(AIProvider_Anthropic, AIModel_Claude.Sonnet_5)

        /** Takes a reasoning effort, and thinks at `medium` when sent none. */
        val THINKING = AIConfiguration_Default(AIProvider_OpenAI, AIModel_OpenAI.GPT_6_Sol)
    }
}
