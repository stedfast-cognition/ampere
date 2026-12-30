package link.socket.ampere.propel

import com.aallam.openai.api.chat.ChatRole
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.Clock
import link.socket.ampere.agents.config.AgentActionAutonomy
import link.socket.ampere.agents.domain.cognition.Spark
import link.socket.ampere.agents.domain.event.Event
import link.socket.ampere.agents.domain.event.SparkAppliedEvent
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.agents.execution.request.ExecutionContext
import link.socket.ampere.agents.execution.tools.FunctionTool
import link.socket.ampere.data.DEFAULT_JSON
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.RosterConfig
import link.socket.ampere.roster.RosterPrompts
import link.socket.ampere.roster.SeatTool

/**
 * AMPR-552: a seat with no charter runs under its role's instructions.
 *
 * `RoleConfig.instructions` is a reference, so what reaches the seat depends on who resolves
 * it: the bundled catalogue by default, the consumer's own function when it passes one, and
 * nothing at all for a reference neither knows. Each case is read in the two places it shows:
 * the system prompt the transport was sent, and the spark stack on the run's record.
 *
 * `runBlocking`, not `runTest`: a door's publish hops to the IO dispatcher and a virtual clock
 * walks straight past it.
 */
class HostedRunInstructionsTest {

    private lateinit var scope: CoroutineScope
    private lateinit var door: InMemoryEventDoor.Handle

    @BeforeTest
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        door = InMemoryEventDoor.open(agentId = "instructions-test-sdk", scope = scope)
    }

    @AfterTest
    fun tearDown() {
        // Cancel before closing: a spark event still in flight would otherwise write to a
        // closed driver.
        scope.cancel()
        door.close()
    }

    @Test
    fun `a seat with no charter plans under its role's instructions, ahead of its own sparks`() = runBlocking<Unit> {
        val host = seat()
        val run = openAndClose(runHost(), roster(RosterPrompts.PLANNER), host)

        val plan = host.planSystemPrompt()
        val instructions = plan.indexOf(PLANNER_TEXT)
        assertTrue(instructions >= 0, "the planner prompt reaches PLAN: $plan")
        assertTrue(instructions < plan.indexOf(OWN_SPARK_BODY), "and precedes the seat's sparks: $plan")
        assertTrue(host.systemPrompts().all { PLANNER_TEXT in it }, "on every call of the seat, not only PLAN's")

        val applied = sparkEvent(run.runId, "Instructions:blueprint.planner@v1")
        assertEquals(HOST_ID, applied.agentId, "attributed to the seat it was stacked on")
        assertEquals(1, applied.stackDepth, "the first spark of the seat")
    }

    @Test
    fun `a seat with a charter keeps the charter and is not given the instructions`() = runBlocking<Unit> {
        val host = seat(charter = CHARTER)
        val run = openAndClose(runHost(), roster(RosterPrompts.PLANNER), host)

        assertTrue(host.systemPrompts().all { CHARTER in it && PLANNER_TEXT !in it })
        val stack = stackUnder(run.runId)
        assertTrue("Charter:${HOST_ROLE.value}" in stack, stack)
        assertFalse(INSTRUCTIONS_PREFIX in stack, stack)
    }

    @Test
    fun `a blank charter is no charter`() = runBlocking<Unit> {
        val host = seat(charter = "  ")
        openAndClose(runHost(), roster(RosterPrompts.PLANNER), host)

        assertTrue(PLANNER_TEXT in host.planSystemPrompt())
    }

    @Test
    fun `a reference that resolves to nothing or to blank text adds nothing`() = runBlocking<Unit> {
        val unknown = seat()
        val unknownRun = openAndClose(runHost(), roster(OWN_REF), unknown)
        val blank = seat()
        val blankRun = openAndClose(runHost(prompts = { " \n" }), roster(OWN_REF), blank)

        listOf(unknownRun, blankRun).forEach { run ->
            val stack = stackUnder(run.runId)
            assertFalse(INSTRUCTIONS_PREFIX in stack, stack)
        }
        assertEquals(unknown.systemPrompts(), blank.systemPrompts())
    }

    @Test
    fun `a consumer's own resolver supplies the text, and is asked only for seats with no charter`() =
        runBlocking<Unit> {
            val asked = mutableListOf<PromptRef>()
            val host = seat()
            val doer = seat(id = DOER_ID, role = DOER_ROLE, charter = CHARTER)
            val run = runHost(prompts = { ref -> OWN_TEXT.also { asked += ref } }).open(
                roster = roster(OWN_REF),
                seats = mapOf(HOST_ROLE to host.descriptor, DOER_ROLE to doer.descriptor),
                goal = goal(GOAL_TEXT),
            )
            run.execute()
            run.close()

            assertEquals(listOf(OWN_REF), asked)
            assertTrue(OWN_TEXT in host.planSystemPrompt())
            sparkEvent(run.runId, "Instructions:consumer.host@v3") // times out if it was never stacked
        }

    @Test
    fun `a resolver that answers null leaves a bundled-roster seat as it was`() = runBlocking<Unit> {
        val host = seat()
        val run = openAndClose(runHost(prompts = { null }), roster(RosterPrompts.PLANNER), host)
        // The seat as it was before instructions were read: a reference nobody could resolve.
        val before = seat()
        openAndClose(runHost(), roster(OWN_REF), before)

        assertEquals(before.systemPrompts(), host.systemPrompts())
        val stack = stackUnder(run.runId)
        assertFalse(INSTRUCTIONS_PREFIX in stack, stack)
    }

    @Test
    fun `instructions withdraw none of the seat's tools`() = runBlocking<Unit> {
        val host = seat()
        val run = runHost().open(
            roster = roster(RosterPrompts.PLANNER),
            seats = mapOf(HOST_ROLE to host.descriptor),
            goal = goal(GOAL_TEXT),
            tools = setOf(recordingTool(SEND_TOOL, "sent", mutableListOf())),
        )
        run.close()

        assertTrue(SeatTool(HOST_ROLE, SEND_TOOL).id in host.planPrompt(), "the planner is still offered it")
    }

    @Test
    fun `a resumed run resolves instructions too, and a resolver that throws leaves the hold resumable`() =
        runBlocking<Unit> {
            val heldRuns = InMemoryHeldRunStore()
            val roster = roster(RosterPrompts.PLANNER)
            val opened = seat {
                planJson(
                    planStep("Send the reply", SeatTool(HOST_ROLE, SEND_TOOL).id, HOST_ROLE.value),
                    planStep("Say what was sent", null, HOST_ROLE.value),
                )
            }
            val held = runHost(heldRuns = heldRuns).open(
                roster = roster,
                seats = mapOf(HOST_ROLE to opened.descriptor),
                goal = goal(GOAL_TEXT),
                tools = setOf(holdingTool),
            )
            assertEquals(RunStatus.Held, held.execute().status)
            held.close()

            suspend fun resumeWith(prompts: (PromptRef) -> String?, seat: Seat): HostedRun =
                runHost(prompts = prompts, heldRuns = heldRuns).resume(
                    runId = held.runId,
                    roster = roster,
                    seats = mapOf(HOST_ROLE to seat.descriptor),
                    resolution = HoldResolution.Completed("sent"),
                    tools = setOf(holdingTool),
                )

            assertFailsWith<IllegalStateException> { resumeWith({ error("no catalogue") }, seat()) }

            val resumed = seat()
            val run = resumeWith(RosterPrompts::text, resumed)
            assertEquals(RunStatus.Succeeded, run.execute().status)
            run.close()
            assertTrue(resumed.systemPrompts().isNotEmpty(), "the step after the hold called the model")
            assertTrue(resumed.systemPrompts().all { PLANNER_TEXT in it })
        }

    // --- the harness --------------------------------------------------------

    private class Seat(val descriptor: HostedAgent, val transport: CountingUpstreamLlmClient) {

        fun systemPrompts(): List<String> = transport.requests.map { request ->
            request.messages.first { it.role == ChatRole.System }.content.orEmpty()
        }

        /** PLAN's is the first call after PERCEIVE's. */
        fun planSystemPrompt(): String = systemPrompts()[1]

        fun planPrompt(): String = transport.prompts[1]
    }

    private fun seat(
        id: String = HOST_ID,
        role: RoleId = HOST_ROLE,
        charter: String? = null,
        steps: () -> String = { planJson(planStep("Decide what to change", null, HOST_ROLE.value)) },
    ): Seat {
        val transport = CountingUpstreamLlmClient(hostAnswers(steps))
        return Seat(
            descriptor = HostedAgent(
                id = id,
                role = role,
                sparks = listOf(Spark.fromMarkdown(OWN_SPARK, OWN_SPARK_BODY)),
                charter = charter,
                aiConfiguration = AI_CONFIGURATION,
                upstreamLlmClient = transport,
            ),
            transport = transport,
        )
    }

    private fun runHost(
        prompts: ((PromptRef) -> String?)? = null,
        heldRuns: HeldRunStore? = null,
    ): RunHost = if (prompts == null) {
        // The default is under test too, so it is left to the factory.
        rosterRunHost(createEventApi = door::doorFor, agentScope = scope, heldRuns = heldRuns)
    } else {
        rosterRunHost(createEventApi = door::doorFor, agentScope = scope, heldRuns = heldRuns, prompts = prompts)
    }

    private fun roster(hostInstructions: PromptRef): RosterConfig = RosterConfig(
        host = HOST_ROLE,
        roles = listOf(
            RoleConfig(id = HOST_ROLE, title = "Host", instructions = hostInstructions, tools = setOf(SEND_TOOL)),
            RoleConfig(id = DOER_ROLE, title = "Doer", instructions = RosterPrompts.SCOUT),
        ),
    )

    private suspend fun openAndClose(runHost: RunHost, roster: RosterConfig, host: Seat): HostedRun {
        val run = runHost.open(
            roster = roster,
            seats = mapOf(HOST_ROLE to host.descriptor),
            goal = goal(GOAL_TEXT),
        )
        run.execute()
        run.close()
        return run
    }

    /**
     * The host's whole stack as its last spark recorded it.
     *
     * [OWN_SPARK] is stacked last, so its event names everything beneath it. That makes "no
     * instructions were stacked" a statement about an event that arrived, not about one that
     * might still be on its way.
     */
    private suspend fun stackUnder(runId: String): String = sparkEvent(runId, OWN_SPARK).stackDescription

    /** Spark events are published on the agents' own scope, so a reader waits for them. */
    private suspend fun sparkEvent(runId: String, name: String): SparkAppliedEvent = withTimeout(10.seconds) {
        var found: SparkAppliedEvent? = null
        while (found == null) {
            found = door.database.eventStoreQueries.getEventsByRunId(runId).executeAsList()
                .map { DEFAULT_JSON.decodeFromString(Event.serializer(), it.payload) }
                .filterIsInstance<SparkAppliedEvent>()
                .firstOrNull { it.sparkName == name }
            if (found == null) delay(10.milliseconds)
        }
        found
    }

    /** A tool whose action waits on a person. */
    private val holdingTool = FunctionTool<ExecutionContext.NoChanges>(
        id = SEND_TOOL,
        name = "Holding $SEND_TOOL",
        description = "acts on a person's behalf once they approve",
        requiredAgentAutonomy = AgentActionAutonomy.FULLY_AUTONOMOUS,
        executionFunction = { request ->
            val now = Clock.System.now()
            ExecutionOutcome.Held(
                executorId = request.context.executorId,
                ticketId = request.context.ticket.id,
                taskId = request.context.task.id,
                executionStartTimestamp = now,
                executionEndTimestamp = now,
                reason = "waiting for approval",
                reference = null,
            )
        },
    )

    private companion object {
        const val HOST_ID = "seat-host"
        const val DOER_ID = "seat-doer"
        const val SEND_TOOL = "send_reply"
        const val GOAL_TEXT = "Plan the shelf"
        const val CHARTER = "You are the host of this run."
        const val OWN_SPARK = "Consumer:own"
        const val OWN_SPARK_BODY = "Answer in short sentences."
        const val OWN_TEXT = "You host the consumer's own run."
        const val INSTRUCTIONS_PREFIX = "Instructions:"

        val HOST_ROLE = RoleId("planner")
        val DOER_ROLE = RoleId("scout")

        /** A reference the bundled catalogue does not hold. */
        val OWN_REF = PromptRef(id = "consumer.host", version = 3)
        val PLANNER_TEXT = checkNotNull(RosterPrompts.text(RosterPrompts.PLANNER))
        val AI_CONFIGURATION = AIConfiguration_Default(
            provider = AIProvider_Anthropic,
            model = AIModel_Claude.Sonnet_5,
        )
    }
}
