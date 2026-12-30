package link.socket.ampere.propel

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.Clock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import link.socket.ampere.agents.config.AgentActionAutonomy
import link.socket.ampere.agents.domain.event.Event
import link.socket.ampere.agents.domain.event.PlanEvent
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.agents.domain.outcome.StepOutcome
import link.socket.ampere.agents.domain.reasoning.Plan
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.agents.execution.request.ExecutionContext
import link.socket.ampere.agents.execution.request.ExecutionRequest
import link.socket.ampere.agents.execution.tools.FunctionTool
import link.socket.ampere.agents.execution.tools.Tool
import link.socket.ampere.data.DEFAULT_JSON
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.RosterConfig
import link.socket.ampere.roster.SeatTool

/**
 * AMPR-549: a run opened with [RunPolicy.maxConcurrentSteps] above 1 runs independent steps on
 * different seats together, and keeps the rules of a run that walks one step at a time.
 *
 * Driven through the production wiring like [HostedRunHeldTest], and on [Dispatchers.Default],
 * so steps that may overlap do so on several threads.
 */
class HostedRunConcurrencyTest {

    private lateinit var scope: CoroutineScope
    private lateinit var door: InMemoryEventDoor.Handle

    private val requests = CopyOnWriteArrayList<ExecutionRequest<*>>()
    private val running = AtomicInteger()
    private val mostRunning = AtomicInteger()

    /** Completes once two steps have had their arguments filled in. */
    private val bothFilled = CompletableDeferred<Unit>()
    private val filled = AtomicInteger()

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
    fun `steps on two seats overlap`() = running {
        val meeting = Meeting(2)
        val run = open(
            planJson(step("Search", SCOUT, SEARCH), step("File", CLERK, FILE)),
            tool(SEARCH) { meeting.arrive() },
            tool(FILE) { meeting.arrive() },
        )

        val result = run.execute()
        run.close()

        assertEquals(RunStatus.Succeeded, result.status)
        assertEquals(2, mostRunning.get())
        assertEquals(listOf("Search", "File"), result.stepOutcomes.map { it.stepDescription }, "in plan order")
    }

    @Test
    fun `steps on one seat do not overlap`() = running {
        val run = open(
            planJson(step("Search", SCOUT, SEARCH), step("Search again", SCOUT, SEARCH)),
            tool(SEARCH) { delay(50) },
        )

        assertEquals(RunStatus.Succeeded, run.execute().status)
        run.close()

        assertEquals(2, requests.size)
        assertEquals(1, mostRunning.get())
    }

    @Test
    fun `a tool that does not declare itself safe runs alone`() = running {
        val run = open(
            planJson(step("Search", SCOUT, SEARCH), step("File", CLERK, FILE), step("Think", HOST, tool = null)),
            tool(SEARCH) { delay(50) },
            tool(FILE, safe = false) { delay(50) },
        )

        assertEquals(RunStatus.Succeeded, run.execute().status)
        run.close()

        assertEquals(1, mostRunning.get())
        val pairs = pairs(run.runId)
        val filed = pairs.indexOf("start File")
        assertEquals("end File", pairs[filed + 1], "nothing starts or ends while it runs: $pairs")
    }

    @Test
    fun `the default policy runs one step at a time whatever its tools declare`() = running {
        val run = open(
            planJson(step("Search", SCOUT, SEARCH), step("File", CLERK, FILE)),
            tool(SEARCH) { delay(50) },
            tool(FILE) { delay(50) },
            policy = RunPolicy(),
        )

        assertEquals(RunStatus.Succeeded, run.execute().status)
        run.close()

        assertEquals(1, mostRunning.get())
        assertEquals(listOf("start Search", "end Search", "start File", "end File"), pairs(run.runId))
    }

    @Test
    fun `a step is handed its parents' results and no others`() = running {
        val run = open(
            planJson(
                step("Search", SCOUT, SEARCH),
                step("File", CLERK, FILE),
                step("Join both", SCOUT, SEARCH, 1, 2),
                step("Take the second", CLERK, FILE, 2),
            ),
            tool(SEARCH),
            tool(FILE),
        )

        assertEquals(RunStatus.Succeeded, run.execute().status)
        run.close()

        assertEquals(listOf("Search", "File"), handedTo("Join both"))
        assertEquals(listOf("File"), handedTo("Take the second"))
        assertEquals(emptyList(), handedTo("File"))
    }

    @Test
    fun `a failure beside a running step skips its dependents and no others`() = running {
        val meeting = Meeting(2)
        val run = open(
            planJson(
                step("Search", SCOUT, SEARCH),
                step("File", CLERK, FILE),
                step("Needs the search", CLERK, FILE, 1),
                step("Needs the filing", SCOUT, SEARCH, 2),
            ),
            tool(SEARCH) {
                if (it.context.instructions.contains("Needs")) return@tool
                meeting.arrive()
                error("the index is unreachable")
            },
            tool(FILE) { meeting.arrive() },
        )

        val result = run.execute()
        run.close()

        assertEquals(RunStatus.Partial, result.status)
        val failed = assertIs<StepOutcome.Failure>(result.stepOutcomes[0])
        assertFalse(failed.isCritical)
        assertIs<StepOutcome.Success>(result.stepOutcomes[1])
        assertEquals(
            "depends on failed step ${failed.id}",
            assertIs<StepOutcome.Skipped>(result.stepOutcomes[2]).reason,
        )
        assertIs<StepOutcome.Success>(result.stepOutcomes[3])
    }

    @Test
    fun `one changed step is reviewed at a time and a stop answers the one waiting`() = running {
        val asked = AtomicInteger()
        val asking = AtomicInteger()
        val mostAsking = AtomicInteger()
        val gate = object : PlanGate {
            override suspend fun review(plan: Plan): PlanDecision = PlanDecision.Approved(plan)

            override suspend fun reviewChangedStep(
                step: Task.Step,
                approved: JsonElement?,
                actual: JsonElement,
            ): PlanDecision {
                asked.incrementAndGet()
                mostAsking.accumulateAndGet(asking.incrementAndGet(), ::maxOf)
                bothFilled.await()
                delay(100)
                asking.decrementAndGet()
                return PlanDecision.Stopped("not today")
            }
        }
        val run = open(
            planJson(step("Search", SCOUT, SEARCH), step("File", CLERK, FILE), step("File more", CLERK, FILE)),
            // The plan carries no arguments, so what each seat fills in is a change to it.
            tool(SEARCH, schema = SCHEMA),
            tool(FILE, schema = SCHEMA),
            policy = CONCURRENT.copy(planGate = gate),
        )

        val result = run.execute()
        run.close()

        assertEquals(RunStatus.Stopped, result.status)
        assertEquals(1, asked.get(), "nobody is asked about a run they have just stopped")
        assertEquals(1, mostAsking.get())
        assertTrue(requests.isEmpty())
        assertTrue(result.stepOutcomes.all { it is StepOutcome.Skipped }, "${result.stepOutcomes}")
    }

    @Test
    fun `a cancelled run leaves a completed pair for every started step`() = running {
        val meeting = Meeting(2)
        val run = open(
            planJson(step("Search", SCOUT, SEARCH), step("File", CLERK, FILE), step("File more", CLERK, FILE)),
            tool(SEARCH) {
                meeting.arrive()
                awaitCancellation()
            },
            tool(FILE) {
                meeting.arrive()
                awaitCancellation()
            },
        )
        val thrown = CompletableDeferred<Throwable?>()

        val job = scope.launch { thrown.complete(runCatching { run.execute() }.exceptionOrNull()) }
        meeting.met.await()
        job.cancelAndJoin()
        run.close()

        assertIs<CancellationException>(thrown.await())
        val events = events(run.runId)
        val started = events.filterIsInstance<PlanEvent.PlanStepStarted>().map { it.stepId }
        val completed = events.filterIsInstance<PlanEvent.PlanStepCompleted>().map { it.stepId }
        assertEquals(2, started.size, "the third step never started")
        assertEquals(started.toSet(), completed.toSet())
        assertEquals(started.size, completed.size)
    }

    @Test
    fun `a tool is written as safe only when it is`() {
        fun encoded(safe: Boolean) =
            DEFAULT_JSON.encodeToString(
                FunctionTool.serializer(ExecutionContext.NoChanges.serializer()),
                tool(SEARCH, safe),
            )

        assertFalse("concurrentSafe" in encoded(safe = false))
        assertTrue("\"concurrentSafe\":true" in encoded(safe = true).replace(" ", ""))
    }

    // ========================================================================
    // Fixture
    // ========================================================================

    /** Lets [size] steps through once all of them have arrived; later arrivals pass. */
    private class Meeting(private val size: Int) {
        private val arrived = AtomicInteger()
        val met = CompletableDeferred<Unit>()

        suspend fun arrive() {
            if (arrived.incrementAndGet() == size) met.complete(Unit)
            met.await()
        }
    }

    /** Steps that never meet fail the test here rather than hanging it. */
    private fun running(test: suspend CoroutineScope.() -> Unit) = runBlocking<Unit>(Dispatchers.Default) {
        withTimeout(30.seconds) { test() }
    }

    private fun tool(
        id: String,
        safe: Boolean = true,
        schema: JsonObject? = null,
        body: suspend (ExecutionRequest<ExecutionContext.NoChanges>) -> Unit = {},
    ): FunctionTool<ExecutionContext.NoChanges> = FunctionTool(
        id = id,
        name = "Test $id",
        description = "does $id",
        requiredAgentAutonomy = AgentActionAutonomy.FULLY_AUTONOMOUS,
        concurrentSafe = safe,
        argumentSchema = schema,
        executionFunction = { request ->
            requests += request
            mostRunning.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            try {
                body(request)
            } finally {
                running.decrementAndGet()
            }
            val now = Clock.System.now()
            ExecutionOutcome.NoChanges.Success(
                executorId = request.context.executorId,
                ticketId = request.context.ticket.id,
                taskId = request.context.task.id,
                executionStartTimestamp = now,
                executionEndTimestamp = now,
                message = "$id done",
            )
        },
    )

    private suspend fun open(plan: String, vararg tools: Tool<*>, policy: RunPolicy = CONCURRENT): HostedRun =
        rosterRunHost(createEventApi = door::doorFor, agentScope = scope).open(
            roster = RosterConfig(
                host = HOST,
                roles = listOf(
                    RoleConfig(id = HOST, title = "Host", instructions = PROMPT),
                    RoleConfig(id = SCOUT, title = "Scout", instructions = PROMPT, tools = setOf(SEARCH)),
                    RoleConfig(id = CLERK, title = "Clerk", instructions = PROMPT, tools = setOf(FILE)),
                ),
            ),
            seats = listOf(HOST, SCOUT, CLERK).associateWith { role ->
                HostedAgent(
                    id = "seat-${role.value}",
                    role = role,
                    charter = "You are the ${role.value} of this run.",
                    aiConfiguration = AI_CONFIGURATION,
                    upstreamLlmClient = CountingUpstreamLlmClient { prompt ->
                        if (prompt.contains(PARAMETER_PROMPT)) {
                            if (filled.incrementAndGet() == 2) bothFilled.complete(Unit)
                            FILLED
                        } else {
                            hostAnswers { plan }(prompt)
                        }
                    },
                )
            },
            goal = goal("Answer the thread"),
            tools = tools.toSet(),
            policy = policy,
        )

    private fun step(description: String, seat: RoleId, tool: String?, vararg dependsOn: Int): String = buildString {
        append("{\"description\": \"$description\", ")
        append("\"toolToUse\": ${tool?.let { "\"${SeatTool(seat, it).id}\"" } ?: "null"}, ")
        append("\"seat\": \"${seat.value}\", ")
        append("\"dependsOn\": ${dependsOn.toList()}}")
    }

    /** The descriptions of the steps whose results the step called [description] was handed. */
    private fun handedTo(description: String): List<String> =
        requests.single { it.context.instructions.contains(description) }.priorResults.map { it.stepDescription }

    private fun events(runId: String): List<Event> =
        door.database.eventStoreQueries.getEventsByRunId(runId).executeAsList()
            .map { DEFAULT_JSON.decodeFromString(Event.serializer(), it.payload) }

    /** The record's step events in order, as `start <description>` and `end <description>`. */
    private fun pairs(runId: String): List<String> = events(runId).mapNotNull { event ->
        when (event) {
            is PlanEvent.PlanStepStarted -> "start ${event.stepDescription}"
            is PlanEvent.PlanStepCompleted -> "end ${event.stepDescription}"
            else -> null
        }
    }

    private companion object {
        const val SDK_ID = "hosted-run-concurrency-test-sdk"
        const val SEARCH = "search"
        const val FILE = "file_thread"
        val HOST = RoleId("planner")
        val SCOUT = RoleId("scout")
        val CLERK = RoleId("clerk")
        val PROMPT = PromptRef(id = "test-prompt", version = 1)
        val CONCURRENT = RunPolicy(stepResults = StepResults.Dependencies, maxConcurrentSteps = 3)

        /** How the schema strategy's parameter prompt introduces itself. */
        const val PARAMETER_PROMPT = "Fill in the call arguments for one tool invocation."
        const val FILLED = """{"query": "the thread"}"""
        val SCHEMA: JsonObject = DEFAULT_JSON.parseToJsonElement(
            """{"properties": {"query": {"type": "string", "description": "What"}}, "required": ["query"]}""",
        ).jsonObject
        val AI_CONFIGURATION = AIConfiguration_Default(
            provider = AIProvider_Anthropic,
            model = AIModel_Claude.Sonnet_5,
        )
    }
}
