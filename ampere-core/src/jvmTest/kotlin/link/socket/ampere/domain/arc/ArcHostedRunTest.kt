package link.socket.ampere.domain.arc

import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatRole
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import link.socket.ampere.agents.domain.cognition.sparks.DefaultPhaseSparkLibrary
import link.socket.ampere.agents.domain.event.Event
import link.socket.ampere.agents.domain.event.EventSource
import link.socket.ampere.agents.domain.event.PlanEvent
import link.socket.ampere.agents.domain.task.ExecutionAssignment
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.agents.execution.request.ExecutionRequest
import link.socket.ampere.api.AmpereExperimentalApi
import link.socket.ampere.data.DEFAULT_JSON
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.llm.UpstreamLlmClient
import link.socket.ampere.propel.CountingUpstreamLlmClient
import link.socket.ampere.propel.HostedAgent
import link.socket.ampere.propel.RunResult
import link.socket.ampere.propel.RunStatus
import link.socket.ampere.propel.goal
import link.socket.ampere.propel.hostAnswers
import link.socket.ampere.propel.planJson
import link.socket.ampere.propel.planStep
import link.socket.ampere.propel.recordingTool
import link.socket.ampere.propel.rosterRunHost
import link.socket.ampere.roster.RoleId

/**
 * AMPR-559: a compiled `startup-saas` runs on [rosterRunHost], each step on the seat its plan
 * names, under that role's own words and on that role's own model.
 *
 * `runBlocking`, not `runTest`: a door's publish hops to the IO dispatcher.
 */
@OptIn(AmpereExperimentalApi::class)
class ArcHostedRunTest {

    private lateinit var scope: CoroutineScope
    private lateinit var door: InMemoryEventDoor.Handle
    private lateinit var project: File

    private val dispatched = CopyOnWriteArrayList<ExecutionRequest<*>>()
    private val transport = RecordingClient()
    private val arc = ArcRegistry.getDefault()

    @BeforeTest
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        door = InMemoryEventDoor.open(agentId = "arc-hosted-run-test", scope = scope)
        project = createTempDirectory("arc-hosted-run").toFile()
        File(project, "README.md").writeText("# Shelf\n\nA shelf planner.\n")
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        door.close()
        project.deleteRecursively()
    }

    @Test
    fun `a write runs on the code seat and qa sees its result under its own instructions`() = runBlocking<Unit> {
        val result = run(arc)

        assertEquals(RunStatus.Succeeded, result.status, "${result.stepOutcomes}")
        assertEquals(1, dispatched.size)
        assertEquals(listOf("arc-startup-saas-code", "arc-startup-saas-qa"), stepSeats(result.runId))

        val qa = transport.calls.last().first
        val system = qa.messages.first { it.role == ChatRole.System }.content.orEmpty()
        assertTrue(told("qa") in system, system)
        assertTrue(told("code") !in system, system)
        assertTrue("# Shelf" in system || "**Shelf**" in system, "the project spark: $system")
        assertTrue(qa.messages.any { WRITTEN in it.content.orEmpty() }, "the first step's result reaches qa")
    }

    @Test
    fun `a role spark that permits only bare ids withdraws the seat's tools`() = runBlocking<Unit> {
        // Why the compiler widens it: the same run with the bundled spark on the seat unchanged.
        val bundled = checkNotNull(DefaultPhaseSparkLibrary.load().roleSparkById("code"))
        val result = run(arc) { seats ->
            seats.mapValues { (role, seat) ->
                if (role == RoleId("code")) seat.copy(sparks = listOf(bundled)) else seat
            }
        }

        assertTrue(dispatched.isEmpty())
        assertTrue(result.status != RunStatus.Succeeded, "${result.status}")
    }

    @Test
    fun `a role that names a model has its calls arrive on it, with no relay`() = runBlocking<Unit> {
        val named = AIModel_Claude.Opus_4_8
        val withModel = arc.copy(
            agents = arc.agents.map {
                if (it.role == "qa") it.copy(execution = ExecutionAssignment(model = named.name)) else it
            },
        )

        run(withModel) { seats -> seats.onEach { (_, seat) -> assertNull(seat.cognitiveRelay) } }

        val (qa, others) = transport.calls.partition { (request, _) ->
            request.messages.any { told("qa") in it.content.orEmpty() }
        }
        assertEquals(setOf(named), qa.map { it.second.model }.toSet())
        assertEquals(setOf(DEFAULT.model), others.map { it.second.model }.toSet())
    }

    /** Who ran each step of the run, in order: a step's events leave through its seat's door. */
    private fun stepSeats(runId: String): List<String> =
        door.database.eventStoreQueries.getEventsByRunId(runId).executeAsList()
            .map { DEFAULT_JSON.decodeFromString(Event.serializer(), it.payload) }
            .filterIsInstance<PlanEvent.PlanStepStarted>()
            .sortedBy { it.stepIndex }
            .map { (it.eventSource as EventSource.Agent).agentId }

    private fun told(role: String): String =
        checkNotNull(arc.agents.first { it.role == role }.instructions)

    private suspend fun run(
        arc: ArcConfig,
        adjust: (Map<RoleId, HostedAgent>) -> Map<RoleId, HostedAgent> = { it },
    ): RunResult {
        val run = rosterRunHost(
            createEventApi = door::doorFor,
            agentScope = scope,
            prompts = arc.rolePrompts(),
        ).open(
            roster = arc.toRoster(),
            seats = adjust(arc.seats(project.path, DEFAULT, transport)),
            goal = goal("Add a health check"),
            tools = setOf(recordingTool("write_code_file", WRITTEN, dispatched)),
        )
        return try {
            run.execute()
        } finally {
            run.close()
        }
    }

    /** Answers a two-step plan, and keeps each request with the configuration it came on. */
    private class RecordingClient : UpstreamLlmClient {
        val calls = CopyOnWriteArrayList<Pair<ChatCompletionRequest, AIConfiguration>>()

        private val answers = CountingUpstreamLlmClient(
            hostAnswers {
                planJson(
                    planStep("Write the health check", "code/write_code_file", "code"),
                    planStep("Review the health check", null, "qa"),
                )
            },
        )

        override suspend fun call(
            request: ChatCompletionRequest,
            configuration: AIConfiguration,
        ): ChatCompletion {
            calls += request to configuration
            return answers.call(request, configuration)
        }
    }

    private companion object {
        const val WRITTEN = "wrote Health.kt"
        val DEFAULT = AIConfiguration_Default(provider = AIProvider_Anthropic, model = AIModel_Claude.Sonnet_5)
    }
}
