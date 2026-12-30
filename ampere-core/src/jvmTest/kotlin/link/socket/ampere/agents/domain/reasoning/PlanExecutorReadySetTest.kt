package link.socket.ampere.agents.domain.reasoning

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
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
import link.socket.ampere.agents.domain.event.Event
import link.socket.ampere.agents.domain.event.PlanEvent
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.agents.domain.outcome.StepOutcome
import link.socket.ampere.agents.domain.status.TaskStatus
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.data.DEFAULT_JSON

/**
 * AMPR-549: above a limit of 1 `PlanExecutor` walks the ready set. A step starts once every
 * step it depends on has ended, several may run at once, and a stop starts nothing new.
 *
 * `runBlocking` on [Dispatchers.Default], not `runTest`: the steps have to really overlap, and
 * the door's persist hops to an IO dispatcher.
 */
class PlanExecutorReadySetTest {

    private lateinit var scope: CoroutineScope
    private lateinit var door: InMemoryEventDoor.Handle

    @BeforeTest
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        door = InMemoryEventDoor.open(agentId = AGENT_ID, scope = scope)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        door.close()
    }

    @Test
    fun `in a diamond both roots start before either completes and the join starts after both`() = walking {
        val bothRoots = Meeting(2)
        val handed = CopyOnWriteArrayList<String>()

        val result = walk(step("a"), step("b"), step("join", "a", "b"), step("after", "join")) { step, context ->
            if (step.id == "a" || step.id == "b") bothRoots.arrive()
            // The second root ends first, and the join is still handed them in plan order.
            if (step.id == "a") delay(50)
            if (step.id == "join") handed += context.priorResults.map { it.id }
            done(step)
        }

        assertEquals(listOf("a", "b", "join", "after"), result.stepOutcomes.map { it.id }, "in plan order")
        assertEquals(listOf("a", "b"), handed)
        val pairs = pairs()
        assertEquals(setOf("start a", "start b"), pairs.take(2).toSet())
        assertTrue(pairs.indexOf("start join") > maxOf(pairs.indexOf("end a"), pairs.indexOf("end b")), "$pairs")
        assertTrue(pairs.indexOf("start after") > pairs.indexOf("end join"), "$pairs")
        assertIs<ExecutionOutcome.NoChanges.Success>(result.outcome)
    }

    @Test
    fun `no more than the limit run at once and starts are in plan order`() = walking {
        val running = AtomicInteger()
        val most = AtomicInteger()

        walk(*Array(6) { step("s$it") }, limit = 2) { step, _ ->
            most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            delay(20)
            running.decrementAndGet()
            done(step)
        }

        assertEquals(2, most.get())
        assertEquals(List(6) { "start s$it" }, pairs().filter { it.startsWith("start") })
    }

    @Test
    fun `two steps that may not overlap take turns and do not hold up one that may`() = walking {
        val busy = CompletableDeferred<Unit>()

        walk(
            step("a1"),
            step("a2"),
            step("b"),
            mayOverlap = { one, other -> one.id.first() != other.id.first() },
        ) { step, _ ->
            if (step.id == "a1") busy.await()
            if (step.id == "b") busy.complete(Unit)
            done(step)
        }

        val pairs = pairs()
        assertEquals(listOf("start a1", "start b"), pairs.take(2))
        assertTrue(pairs.indexOf("start a2") > pairs.indexOf("end a1"), "$pairs")
    }

    @Test
    fun `a critical failure starts nothing new and what is running finishes`() = walking {
        val both = Meeting(2)

        val result = walk(step("fails"), step("runs"), step("waits"), step("child", "runs"), limit = 2) { step, _ ->
            both.arrive()
            if (step.id == "fails") {
                StepResult.failure(description = "ran fails", error = "broke", isCritical = true)
            } else {
                delay(100)
                done(step)
            }
        }

        assertIs<StepOutcome.Failure>(result.stepOutcomes[0])
        assertIs<StepOutcome.Success>(result.stepOutcomes[1])
        result.stepOutcomes.drop(2).forEach {
            assertEquals("Skipped due to critical failure in step 1", assertIs<StepOutcome.Skipped>(it).reason)
            assertTrue(PlanExecutor.neverStarted(it))
        }
        assertEquals(setOf("start fails", "start runs", "end fails", "end runs"), pairs().toSet())
        assertEquals(
            listOf("fails", "runs"),
            result.context.priorResults.map { it.id },
            "a step never started leaves nothing behind",
        )
    }

    @Test
    fun `a step that names a later step or one the plan does not hold does not wait for it`() = walking {
        val result = walk(step("a", "b", "gone"), step("b", "a")) { step, _ -> done(step) }

        assertTrue(result.stepOutcomes.all { it is StepOutcome.Success })
        assertEquals(listOf("start a", "end a", "start b", "end b"), pairs())
    }

    @Test
    fun `a step that cannot say what it depends on waits for every step before it`() = walking {
        val change = { id: String ->
            Task.CodeChange(id = id, status = TaskStatus.Pending, description = "do $id")
        }

        walk(change("a"), change("b"), change("c")) { step, _ ->
            delay(10)
            done(step)
        }

        assertEquals(listOf("a", "b", "c").flatMap { listOf("start $it", "end $it") }, pairs())
    }

    @Test
    fun `a cancelled walk completes every step it started and starts no other`() = walking {
        val both = Meeting(2)
        val result = CompletableDeferred<PlanExecutionResult>()

        val job = scope.launch {
            result.complete(
                walk(step("a"), step("b"), step("c"), limit = 2) { _, _ ->
                    both.arrive()
                    awaitCancellation()
                },
            )
        }
        both.met.await()
        job.cancelAndJoin()

        val outcomes = result.await().stepOutcomes
        assertEquals(listOf("a", "b", "c"), outcomes.map { it.id })
        assertIs<StepOutcome.Failure>(outcomes[0])
        assertIs<StepOutcome.Failure>(outcomes[1])
        assertIs<StepOutcome.Skipped>(outcomes[2])
        assertEquals(setOf("start a", "start b", "end a", "end b"), pairs().toSet())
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
    private fun walking(test: suspend CoroutineScope.() -> Unit) = runBlocking<Unit>(Dispatchers.Default) {
        withTimeout(20.seconds) { test() }
    }

    private suspend fun walk(
        vararg steps: Task,
        limit: Int = 4,
        mayOverlap: (Task, Task) -> Boolean = { _, _ -> true },
        stepExecutor: suspend (Task, StepContext) -> StepResult,
    ): PlanExecutionResult = PlanExecutor(eventApi = door.api, runId = RUN_ID).execute(
        plan = Plan.ForTask(
            task = Task.Step(id = "goal", status = TaskStatus.Pending, description = "the goal"),
            tasks = steps.toList(),
        ),
        priorResults = emptyList(),
        stepIndices = steps.indices.toList(),
        totalSteps = steps.size,
        earlierStepOutcomes = emptyList(),
        maxConcurrentSteps = limit,
        mayOverlap = mayOverlap,
        stepExecutor = stepExecutor,
    )

    private fun step(id: String, vararg dependsOn: String): Task.Step =
        Task.Step(id = id, status = TaskStatus.Pending, description = "do $id", dependsOn = dependsOn.toList())

    private fun done(step: Task): StepResult = StepResult.success(description = "ran ${step.id}", details = "done")

    /** The record's step events in order, as `start <id>` and `end <id>`. */
    private fun pairs(): List<String> =
        door.database.eventStoreQueries.getEventsByRunId(RUN_ID).executeAsList()
            .map { DEFAULT_JSON.decodeFromString(Event.serializer(), it.payload) }
            .mapNotNull { event ->
                when (event) {
                    is PlanEvent.PlanStepStarted -> "start ${event.stepId}"
                    is PlanEvent.PlanStepCompleted -> "end ${event.stepId}"
                    else -> null
                }
            }

    private companion object {
        const val AGENT_ID = "plan-executor-ready-set-test"
        const val RUN_ID = "run-ready-set"
    }
}
