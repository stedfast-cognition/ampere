package link.socket.ampere.propel

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import link.socket.ampere.agents.domain.event.DelegationEvent
import link.socket.ampere.agents.domain.event.Event
import link.socket.ampere.agents.domain.event.TaskEvent
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.agents.domain.outcome.StepOutcome
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.agents.execution.request.ExecutionContext
import link.socket.ampere.agents.execution.request.ExecutionRequest
import link.socket.ampere.agents.execution.tools.FunctionTool
import link.socket.ampere.agents.execution.tools.Tool
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.llm.UpstreamLlmClient
import link.socket.ampere.llm.UpstreamRefusal
import link.socket.ampere.llm.UpstreamRefusedException
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.RosterConfig
import link.socket.ampere.roster.SeatTool

/**
 * AMPR-550: a seat with a delegate tool hands work to a run of its own.
 *
 * Driven through the production wiring, real doors onto one store behind counting transports,
 * because what matters is what each run's prompts and records hold. `runBlocking`, not `runTest`:
 * a door's publish hops to the IO dispatcher and a virtual clock walks straight past it.
 */
class DelegateToolTest {

    private lateinit var scope: CoroutineScope
    private lateinit var door: InMemoryEventDoor.Handle
    private lateinit var host: RunHost

    /** Requests the tools were dispatched with, by any run. */
    private val dispatched = CopyOnWriteArrayList<ExecutionRequest<*>>()

    @BeforeTest
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        door = InMemoryEventDoor.open(agentId = "delegate-tool-test-sdk", scope = scope)
        host = rosterRunHost(createEventApi = door::doorFor, agentScope = scope, heldRuns = InMemoryHeldRunStore())
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        door.close()
    }

    // ========================================================================
    // The report, and nothing else
    // ========================================================================

    @Test
    fun `the parent's later steps read one bounded report and none of the child's step results`() =
        runBlocking<Unit> {
            val parent = transport { planJson(delegateStep(), thinkStep("Write it up")) }
            val child = transport {
                planJson(toolStep("Search", CHILD_LEAD, SEARCH), toolStep("Conclude", CHILD_LEAD, CONCLUDE))
            }
            val tools: Set<Tool<*>> = setOf(
                recordingTool(SEARCH, CHILD_SECRET, dispatched),
                recordingTool(CONCLUDE, CHILD_ANSWER + "x".repeat(5_000), dispatched),
            )

            val result = run(parent, delegation(child, tools))

            assertEquals(RunStatus.Succeeded, result.status)
            assertEquals(2, dispatched.size, "both of the child's steps ran")
            val writeUp = parent.prompts.last()
            assertTrue(CHILD_ANSWER in writeUp, "the last result is what the child found")
            assertTrue("Delegated run: Succeeded" in writeUp)
            assertTrue(parent.prompts.none { CHILD_SECRET in it }, "no parent prompt holds a child's step result")

            val delegated = delegated(result.runId).single()
            val returned = returned(result.runId).single()
            assertEquals(delegated.childRunId, returned.childRunId)
            assertEquals(listOf("Search", "Conclude"), returned.report.done)
            assertEquals(2, returned.report.evidence.size)
            assertTrue(returned.report.evidence.all { id -> events(delegated.childRunId).any { it.eventId == id } })
            assertEquals(PARENT_HOST_ID, delegated.eventSource.getIdentifier())
            assertTrue(result.runId !in delegated.childRunId, "the child's id is its own")
            assertTrue(events(delegated.childRunId).none { it is DelegationEvent })
            assertTrue(sequenceOf(result.runId, delegated) < firstSequence(delegated.childRunId))
            assertTrue(sequenceOf(result.runId, returned) > lastSequence(delegated.childRunId))
        }

    @Test
    fun `the child is told the digest inside a data block and nothing of the parent's goal`() = runBlocking<Unit> {
        val parent = transport { planJson(delegateStep()) }
        val child = transport { planJson(thinkStep("Look")) }

        run(parent, delegation(child))

        val planning = child.prompts.first { "\"steps\"" in it }
        val block = planning.substringAfter("<<<BEGIN DATA>>>\nProblem:").substringBefore("<<<END DATA>>>")
        listOf(PROBLEM, "names the limit", "the client retries", "keep the client", "one paragraph")
            .forEach { assertTrue(it in block, "$it is in the block: $block") }
        assertTrue(child.prompts.none { PARENT_GOAL in it })
    }

    @Test
    fun `a long report is cut to its bound and keeps what is unresolved and its evidence`() {
        val report = DelegationReport(
            childRunId = "child-run",
            status = RunStatus.Partial,
            done = List(40) { "a step that was done, number $it " + "d".repeat(100) },
            found = "f".repeat(1_200),
            unresolved = List(40) { "unresolved $it: " + "u".repeat(300) },
            evidence = List(40) { "event-$it-" + "e".repeat(60) },
        )

        val rendered = report.render()

        assertTrue(rendered.length <= DelegationReport.MAX_CHARS, "${rendered.length} characters")
        assertTrue("unresolved 0:" in rendered)
        assertTrue("run child-run" in rendered)
        assertTrue(report.evidence.first() in rendered, "an id is whole or absent")
        assertTrue("fff" in rendered)
    }

    @Test
    fun `a looping step delegates by calling the tool and is told when the cap is reached`() = runBlocking<Unit> {
        val call = "${PARENT_HOST.value}_$DELEGATE" to digestJson()
        val parent = ScriptedTurnsClient(listOf(callTools(call), callTools(call), say("Written up."))) { prompt ->
            if ("perception module" in prompt) PERCEPTION_JSON else planJson(thinkStep("Work it out"))
        }
        val child = transport { planJson(toolStep("Conclude", CHILD_LEAD, CONCLUDE)) }

        val result = run(
            parent,
            delegation(child, setOf(recordingTool(CONCLUDE, CHILD_ANSWER, dispatched))),
            policy = RunPolicy(stepLoop = StepLoop.Bounded(maxTokens = 200_000)),
        )

        assertEquals(RunStatus.Succeeded, result.status, result.stepOutcomes.toString())
        val (report, refusal) = parent.requests.last().toolMessages().map { it.content.orEmpty() }
        assertTrue(CHILD_ANSWER in report, report)
        assertTrue("1 of the 1 runs" in refusal, refusal)
        assertEquals(1, dispatched.size)
        assertEquals(1, delegated(result.runId).size)
        assertEquals(1, returned(result.runId).size)
    }

    // ========================================================================
    // Refused before anything opens
    // ========================================================================

    @Test
    fun `a call with no acceptance criteria fails and opens no run`() = runBlocking<Unit> {
        listOf(
            """{"problem": "p", "contextSummary": "c", "decisions": [], "handoffContract": "h"}""",
            digestJson(criteria = "[]"),
            digestJson(criteria = """[" "]"""),
            digestJson(criteria = """[{"not": "text"}]"""),
        ).forEach { arguments ->
            val child = transport { planJson(thinkStep("Look")) }

            val result = run(transport { planJson(delegateStep(arguments)) }, delegation(child))

            assertIs<StepOutcome.Failure>(result.stepOutcomes.single(), arguments)
            assertEquals(0, child.callCount, arguments)
            assertTrue(delegated(result.runId).isEmpty(), arguments)
        }
    }

    @Test
    fun `a child seat that reuses an agent id of the parent opens no run`() = runBlocking<Unit> {
        val child = transport { planJson(thinkStep("Look")) }

        val result = run(
            transport { planJson(delegateStep()) },
            delegation(child, childId = PARENT_HELPER_ID),
        )

        val failure = assertIs<StepOutcome.Failure>(result.stepOutcomes.single())
        assertTrue(PARENT_HELPER_ID in failure.error, failure.error)
        assertEquals(0, child.callCount)
        assertTrue(delegated(result.runId).isEmpty())
    }

    @Test
    fun `at a cap of one a second call opens no run in the same cycle`() = runBlocking<Unit> {
        val child = transport { planJson(thinkStep("Look")) }

        val result = run(transport { planJson(delegateStep(), delegateStep()) }, delegation(child))

        assertIs<StepOutcome.Success>(result.stepOutcomes[0])
        val refused = assertIs<StepOutcome.Failure>(result.stepOutcomes[1])
        assertTrue("1 of the 1 runs" in refused.error, refused.error)
        assertEquals(1, delegated(result.runId).size)
    }

    @Test
    fun `at a cap of one a second call opens no run in a later cycle`() = runBlocking<Unit> {
        val child = transport { planJson(thinkStep("Look")) }

        val result = run(
            transport { planJson(delegateStep()) },
            delegation(child),
            policy = RunPolicy(cycles = 2),
        )

        assertEquals(2, result.cyclesUsed)
        assertIs<StepOutcome.Success>(result.stepOutcomes[0])
        assertIs<StepOutcome.Failure>(result.stepOutcomes[1])
        assertEquals(1, delegated(result.runId).size)
    }

    @Test
    fun `a child at the depth limit cannot delegate again`() = runBlocking<Unit> {
        val grandchild = transport { planJson(thinkStep("Look")) }
        // The inner limit is looser than the outer one, and the outer one holds.
        val inner = delegation(grandchild, childId = "grandchild-lead").copy(maxDepth = 5)

        val result = run(transport { planJson(delegateStep()) }, delegatingChild(inner, maxDepth = 1))

        assertEquals(0, grandchild.callCount)
        val childRun = delegated(result.runId).single().childRunId
        assertTrue(delegated(childRun).isEmpty())
        val report = returned(result.runId).single().report
        assertEquals(RunStatus.Failed, report.status)
        assertTrue("depth limit is 1" in report.unresolved.single(), report.unresolved.single())
    }

    @Test
    fun `a depth limit of two lets a child delegate once more`() = runBlocking<Unit> {
        val grandchild = transport { planJson(thinkStep("Look")) }
        val inner = delegation(grandchild, childId = "grandchild-lead").copy(maxDepth = 2)

        val result = run(transport { planJson(delegateStep()) }, delegatingChild(inner, maxDepth = 2))

        assertEquals(RunStatus.Succeeded, result.status)
        val childRun = delegated(result.runId).single().childRunId
        assertEquals(2, delegated(childRun).single().depth)
    }

    // ========================================================================
    // What the child starts with
    // ========================================================================

    @Test
    fun `a child starts with the outside-content flag its parent had when it was briefed`() = runBlocking<Unit> {
        val flags = CopyOnWriteArrayList<Boolean>()
        val runs = CopyOnWriteArrayList<String>()
        val probe = tool("probe") {
            val current = assertNotNull(currentCoroutineContext()[HostedRun], "the child is the run its tools find")
            flags += current.readExternalContent
            runs += current.runId
            succeeded(it, "probed")
        }
        fun child() = delegation(transport { planJson(toolStep("Probe", CHILD_LEAD, "probe")) }, setOf(probe))

        val clean = run(transport { planJson(delegateStep()) }, child())
        val read = run(
            transport { planJson(toolStep("Search", PARENT_HOST, SEARCH), delegateStep()) },
            child(),
            tools = setOf(recordingTool(SEARCH, "from outside", dispatched)),
        )

        assertEquals(listOf(false, true), flags)
        assertEquals(delegated(clean.runId).single().childRunId, runs[0])
        assertFalse(delegated(clean.runId).single().readExternalContent)
        assertTrue(delegated(read.runId).single().readExternalContent)
    }

    // ========================================================================
    // How the child ends
    // ========================================================================

    @Test
    fun `a child that did only part of the work fails the step with its report`() = runBlocking<Unit> {
        val child = transport {
            planJson(toolStep("Search", CHILD_LEAD, SEARCH), toolStep("Send", CHILD_LEAD, "send"))
        }
        val tools: Set<Tool<*>> =
            setOf(recordingTool(SEARCH, "found", dispatched), failingTool("send", "mailbox full", dispatched))

        val result = run(transport { planJson(delegateStep(), thinkStep("Go on")) }, delegation(child, tools))

        val failure = assertIs<StepOutcome.Failure>(result.stepOutcomes[0])
        assertTrue("Delegated run: Partial" in failure.error, failure.error)
        assertTrue("mailbox full" in failure.error, failure.error)
        assertIs<StepOutcome.Success>(result.stepOutcomes[1], "an ordinary failure: the parent walks on")
    }

    @Test
    fun `a final refusal in the child does not end the parent`() = runBlocking<Unit> {
        val child = CountingUpstreamLlmClient {
            throw UpstreamRefusedException(UpstreamRefusal(retryCanHelp = false, status = 402), "refused")
        }

        val result = run(transport { planJson(delegateStep(), thinkStep("Go on")) }, delegation(child))

        assertNull(result.refusal)
        assertNull(assertIs<StepOutcome.Failure>(result.stepOutcomes[0]).refusal)
        assertIs<StepOutcome.Success>(result.stepOutcomes[1])
        assertEquals(RunStatus.Partial, result.status)
    }

    @Test
    fun `cancelling the parent cancels the child and closes it`() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val stuck = tool("stuck") {
            started.complete(Unit)
            awaitCancellation()
        }
        val parent = open(
            transport { planJson(delegateStep()) },
            delegation(transport { planJson(toolStep("Wait", CHILD_LEAD, "stuck")) }, setOf(stuck)),
        )

        val executing = async(Dispatchers.Default) { parent.execute() }
        started.await()
        executing.cancelAndJoin()
        parent.close()

        assertFailsWith<CancellationException> { executing.await() }
        assertTrue(host.openRunSeats().isEmpty(), "neither run is left open")
        val child = delegated(parent.runId).single().childRunId
        assertEquals(1, events(child).count { it is TaskEvent.TaskFailed }, "the child ended its task")
        assertTrue(returned(parent.runId).isEmpty(), "nobody was left to read a report")
    }

    @Test
    fun `a held child holds its parent and settles it once it has finished`() = runBlocking<Unit> {
        val parentPlan = transport { planJson(delegateStep(), thinkStep("Write it up")) }
        val child = transport { planJson(toolStep("Send", CHILD_LEAD, "send"), thinkStep("Conclude")) }
        val delegation = delegation(child, setOf(holdingTool))

        val held = run(parentPlan, delegation)
        assertEquals(RunStatus.Held, held.status)
        assertTrue(held.resumable)
        val childRunId = delegated(held.runId).single().childRunId
        val waiting = assertIs<StepOutcome.Held>(held.stepOutcomes[0])
        assertEquals(childRunId, waiting.reference)
        assertTrue("waiting for approval" in waiting.reason)
        assertTrue(returned(held.runId).isEmpty())

        val finished = resumeChild(childRunId, delegation, HoldResolution.Completed("sent"))
        assertEquals(RunStatus.Succeeded, finished.status)
        val resolution = host.settleDelegation(held.runId, finished)
        assertEquals(resolution, host.settleDelegation(held.runId, finished), "asking twice changes nothing")
        assertIs<HoldResolution.Completed>(resolution)

        val result = resumeParent(held.runId, parentPlan, delegation, resolution)

        assertEquals(RunStatus.Succeeded, result.status)
        assertEquals(1, delegated(held.runId).size, "the delegate tool ran once")
        val returned = returned(held.runId).single()
        assertEquals(PARENT_HOST_ID, returned.eventSource.getIdentifier())
        assertEquals(listOf("Send", "Conclude"), returned.report.done)
        assertTrue("Delegated run: Succeeded" in parentPlan.prompts.last())
    }

    @Test
    fun `a held child that finishes without succeeding is not reported as done`() = runBlocking<Unit> {
        val parentPlan = transport { planJson(delegateStep(), thinkStep("Write it up")) }
        val delegation =
            delegation(transport { planJson(toolStep("Send", CHILD_LEAD, "send")) }, setOf(holdingTool))
        val held = run(parentPlan, delegation)
        val childRunId = delegated(held.runId).single().childRunId

        val finished = resumeChild(childRunId, delegation, HoldResolution.Declined("not now"))
        val resolution = assertIs<HoldResolution.Declined>(host.settleDelegation(held.runId, finished))

        assertTrue("not now" in resolution.reason)
        assertEquals(RunStatus.Failed, resumeParent(held.runId, parentPlan, delegation, resolution).status)
    }

    @Test
    fun `only the child a run is held on settles it and only once it has finished`() = runBlocking<Unit> {
        val delegation =
            delegation(transport { planJson(toolStep("Send", CHILD_LEAD, "send")) }, setOf(holdingTool))
        val held = run(transport { planJson(delegateStep()) }, delegation)
        val childRunId = delegated(held.runId).single().childRunId

        assertFailsWith<IllegalArgumentException> {
            host.settleDelegation(held.runId, RunResult("another-run", RunStatus.Succeeded, cyclesUsed = 1))
        }
        assertFailsWith<IllegalArgumentException> {
            host.settleDelegation(held.runId, RunResult(childRunId, RunStatus.Held, cyclesUsed = 1))
        }
        assertTrue(returned(held.runId).isEmpty())
    }

    @Test
    fun `a resumed child keeps its depth`() = runBlocking<Unit> {
        val grandchild = transport { planJson(thinkStep("Look")) }
        val inner = delegation(grandchild, childId = "grandchild-lead").copy(maxDepth = 5)
        val child = transport { planJson(toolStep("Send", CHILD_LEAD, "send"), delegateStep(seat = CHILD_LEAD)) }
        val delegation = delegatingChild(inner, maxDepth = 1, child = child, tools = setOf(holdingTool))
        val held = run(transport { planJson(delegateStep()) }, delegation)

        val finished = resumeChild(
            delegated(held.runId).single().childRunId,
            delegation,
            HoldResolution.Completed("sent"),
        )

        val refused = assertIs<StepOutcome.Failure>(finished.stepOutcomes[1])
        assertTrue("depth limit is 1" in refused.error, refused.error)
        assertEquals(0, grandchild.callCount)
    }

    // ========================================================================
    // Fixture
    // ========================================================================

    private fun transport(plan: () -> String): CountingUpstreamLlmClient = CountingUpstreamLlmClient { prompt ->
        when {
            "You are carrying out one step of a plan" in prompt -> "a conclusion"
            "perception module" in prompt -> PERCEPTION_JSON
            else -> plan()
        }
    }

    private fun seat(id: String, role: RoleId, transport: UpstreamLlmClient) = HostedAgent(
        id = id,
        role = role,
        charter = "You are the ${role.value} of this run.",
        aiConfiguration = AIConfiguration_Default(
            provider = AIProvider_Anthropic,
            model = AIModel_Claude.Sonnet_5,
        ),
        upstreamLlmClient = transport,
    )

    private fun delegation(
        child: CountingUpstreamLlmClient,
        tools: Set<Tool<*>> = emptySet(),
        childId: String = "child-lead",
    ) = Delegation.of(
        roster = RosterConfig(
            host = CHILD_LEAD,
            roles = listOf(
                RoleConfig(
                    id = CHILD_LEAD,
                    title = "Lead",
                    instructions = PROMPT,
                    tools = tools.mapTo(mutableSetOf()) { it.id },
                ),
            ),
        ),
        seats = listOf(seat(childId, CHILD_LEAD, child)),
        policy = RunPolicy(),
        maxChildren = 1,
        tools = tools,
    )

    /** A child whose own plan delegates over [inner]. */
    private fun delegatingChild(
        inner: Delegation,
        maxDepth: Int,
        child: CountingUpstreamLlmClient = transport { planJson(delegateStep(seat = CHILD_LEAD)) },
        tools: Set<Tool<*>> = emptySet(),
    ): Delegation =
        delegation(child, tools + delegateTool(DELEGATE, host, inner)).copy(maxDepth = maxDepth)

    private val parentRoster = RosterConfig(
        host = PARENT_HOST,
        roles = listOf(
            RoleConfig(PARENT_HOST, title = "Host", instructions = PROMPT, tools = setOf(DELEGATE, SEARCH)),
            RoleConfig(PARENT_HELPER, title = "Helper", instructions = PROMPT),
        ),
    )

    private fun parentSeats(transport: UpstreamLlmClient) = mapOf(
        PARENT_HOST to seat(PARENT_HOST_ID, PARENT_HOST, transport),
        PARENT_HELPER to seat(PARENT_HELPER_ID, PARENT_HELPER, CountingUpstreamLlmClient { "unused" }),
    )

    private suspend fun open(
        parent: UpstreamLlmClient,
        delegation: Delegation,
        policy: RunPolicy = RunPolicy(),
        tools: Set<Tool<*>> = emptySet(),
    ): HostedRun = host.open(
        roster = parentRoster,
        seats = parentSeats(parent),
        goal = goal(PARENT_GOAL),
        tools = tools + delegateTool(DELEGATE, host, delegation),
        policy = policy,
    )

    private suspend fun run(
        parent: UpstreamLlmClient,
        delegation: Delegation,
        policy: RunPolicy = RunPolicy(),
        tools: Set<Tool<*>> = emptySet(),
    ): RunResult = open(parent, delegation, policy, tools).finish()

    private suspend fun resumeChild(id: String, delegation: Delegation, resolution: HoldResolution): RunResult =
        host.resume(id, delegation.roster, delegation.seats, resolution, delegation.tools, delegation.policy).finish()

    private suspend fun resumeParent(
        id: String,
        parent: CountingUpstreamLlmClient,
        delegation: Delegation,
        resolution: HoldResolution,
    ): RunResult = host.resume(
        runId = id,
        roster = parentRoster,
        seats = parentSeats(parent),
        resolution = resolution,
        tools = setOf(delegateTool(DELEGATE, host, delegation)),
    ).finish()

    private suspend fun HostedRun.finish(): RunResult = try {
        execute()
    } finally {
        close()
    }

    private fun tool(
        id: String,
        run: suspend (ExecutionRequest<ExecutionContext.NoChanges>) -> ExecutionOutcome,
    ): FunctionTool<ExecutionContext.NoChanges> =
        recordingTool(id, "unused", dispatched).copy(executionFunction = run)

    private val holdingTool = tool("send") { request ->
        val now = Clock.System.now()
        ExecutionOutcome.Held(
            executorId = request.context.executorId,
            ticketId = request.context.ticket.id,
            taskId = request.context.task.id,
            executionStartTimestamp = now,
            executionEndTimestamp = now,
            reason = "waiting for approval",
        )
    }

    private fun succeeded(request: ExecutionRequest<ExecutionContext.NoChanges>, message: String): ExecutionOutcome {
        val now = Clock.System.now()
        return ExecutionOutcome.NoChanges.Success(
            executorId = request.context.executorId,
            ticketId = request.context.ticket.id,
            taskId = request.context.task.id,
            executionStartTimestamp = now,
            executionEndTimestamp = now,
            message = message,
        )
    }

    private suspend fun rows(runId: String) = door.repository.getEventsByRunId(runId).getOrThrow()

    private suspend fun events(runId: String): List<Event> = rows(runId).map { it.event }

    private suspend fun delegated(runId: String) = events(runId).filterIsInstance<DelegationEvent.Delegated>()

    private suspend fun returned(runId: String) = events(runId).filterIsInstance<DelegationEvent.Returned>()

    private suspend fun sequenceOf(runId: String, event: Event): Long =
        rows(runId).single { it.event.eventId == event.eventId }.sequence

    private suspend fun firstSequence(runId: String): Long = rows(runId).minOf { it.sequence }

    private suspend fun lastSequence(runId: String): Long = rows(runId).maxOf { it.sequence }

    private companion object {
        const val DELEGATE = "delegate"
        const val SEARCH = "search"
        const val CONCLUDE = "conclude"
        const val PARENT_HOST_ID = "parent-host"
        const val PARENT_HELPER_ID = "parent-helper"
        const val PARENT_GOAL = "Decide on a retry policy"
        const val PROBLEM = "find the rate limit"
        const val CHILD_SECRET = "an intermediate result only the child should see"
        const val CHILD_ANSWER = "the limit is sixty a minute"

        val PARENT_HOST = RoleId("planner")
        val PARENT_HELPER = RoleId("helper")
        val CHILD_LEAD = RoleId("lead")
        val PROMPT = PromptRef(id = "test-prompt", version = 1)

        fun delegateStep(arguments: String = digestJson(), seat: RoleId = PARENT_HOST): String =
            toolStep("Hand it over", seat, DELEGATE).dropLast(1) + ", \"arguments\": $arguments}"

        fun digestJson(criteria: String = """["names the limit"]"""): String =
            """{"problem": "$PROBLEM", "acceptanceCriteria": $criteria, "contextSummary": "the client retries",
               "decisions": ["keep the client"], "handoffContract": "one paragraph"}"""

        fun toolStep(description: String, seat: RoleId, tool: String): String =
            planStep(description, SeatTool(seat, tool).id, seat.value)

        fun thinkStep(description: String): String = planStep(description, toolToUse = null, seat = null)
    }
}
