@file:Suppress("ktlint:standard:max-line-length")

package link.socket.ampere.propel

import com.aallam.openai.api.chat.ChatChoice
import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.core.Usage
import com.aallam.openai.api.model.ModelId
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.Instant
import link.socket.ampere.agents.config.AgentActionAutonomy
import link.socket.ampere.agents.domain.event.PlanEvent
import link.socket.ampere.agents.domain.event.ProviderCallCompletedEvent
import link.socket.ampere.agents.domain.knowledge.KnowledgeRepositoryImpl
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.agents.domain.outcome.OutcomeMemoryRepositoryImpl
import link.socket.ampere.agents.domain.outcome.StepOutcome
import link.socket.ampere.agents.events.DecodedRows
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.agents.events.StoredEvent
import link.socket.ampere.agents.events.utils.generateUUID
import link.socket.ampere.agents.execution.request.ExecutionContext
import link.socket.ampere.agents.execution.request.ExecutionRequest
import link.socket.ampere.agents.execution.tools.FunctionTool
import link.socket.ampere.agents.execution.tools.Tool
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.goal.GoalBranch
import link.socket.ampere.llm.UpstreamLlmClient
import link.socket.ampere.llm.UpstreamRefusal
import link.socket.ampere.llm.UpstreamRefusedException
import link.socket.ampere.memory.MemoryStore
import link.socket.ampere.memory.memoryStoreOf
import link.socket.ampere.plug.permission.UserGrants
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.RosterConfig
import link.socket.ampere.roster.SeatTool
import link.socket.ampere.time.MutableClock
import link.socket.ampere.trace.ArcTraceProjection

/**
 * AMPR-538, throwaway: what a run opened from inside another run's tool call looks like today.
 * It asserts what was observed and prints the observation. Never merged.
 */
class ChildRunProbeTest {

    private lateinit var scope: CoroutineScope
    private lateinit var clock: MutableClock
    private lateinit var door: InMemoryEventDoor.Handle
    private lateinit var store: MemoryStore
    private lateinit var held: InMemoryHeldRunStore
    private lateinit var host: RunHost
    private val sent = CopyOnWriteArrayList<ExecutionRequest<*>>()

    @BeforeTest
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        clock = MutableClock(Instant.parse("2026-12-29T12:00:00Z"))
        door = InMemoryEventDoor.open(agentId = "child-run-probe-sdk", scope = scope, clock = clock)
        store = memoryStoreOf(
            knowledge = KnowledgeRepositoryImpl(door.database, door.driver),
            outcomes = OutcomeMemoryRepositoryImpl(door.database),
        )
        held = InMemoryHeldRunStore()
        host = newHost()
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        door.close()
    }

    @Test
    fun `P1 link and trace with a fresh child id nothing names`() = runBlocking<Unit> {
        val seen = delegateOnce(childId = null, report = { "child finished" })
        say(
            "P1",
            "parent status=${seen.result.status} stepOutcomes=${seen.result.stepOutcomes.size}; child status=${seen.child.status}",
        )
        say("P1", "parent events=${counts(seen.result.runId)}")
        say("P1", "child events=${counts(seen.child.runId)}")
        val parentRows = raw(seen.result.runId)
        val childRows = raw(seen.child.runId)
        say(
            "P1",
            "parent rows naming child=${parentRows.count { seen.child.runId in it }} child rows naming parent=${childRows.count { seen.result.runId in it }}",
        )
        say(
            "P1",
            "child rows caused by a parent event=${causes(seen.child.runId).count { it in ids(seen.result.runId) }}",
        )
        say("P1", "project(parent): ${trace(seen.result.runId)}")
        say("P1", "project(child): ${trace(seen.child.runId)}")
        assertEquals(0, parentRows.count { seen.child.runId in it })
    }

    @Test
    fun `P2 trace when the tool result names the child`() = runBlocking<Unit> {
        val seen = delegateOnce(childId = null, report = { "child ${it.runId} finished" })
        say("P2", "parent rows naming child=${raw(seen.result.runId).count { seen.child.runId in it }}")
        say("P2", "exact child rows=${raw(seen.child.runId).size}; project(child): ${trace(seen.child.runId)}")
        say("P2", "exact parent rows=${raw(seen.result.runId).size}; project(parent): ${trace(seen.result.runId)}")
    }

    @Test
    fun `P3 trace when the child id is derived from the parent id`() = runBlocking<Unit> {
        val seen = delegateOnce(parentId = "run-a", childId = "run-a/child-1", report = { "child finished" })
        say("P3", "exact parent rows=${raw("run-a").size} exact child rows=${raw("run-a/child-1").size}")
        say("P3", "project(parent): ${trace(seen.result.runId)}")
    }

    @Test
    fun `P4 parent quotas do not see the child's spend and its clock does`() = runBlocking<Unit> {
        val seen = delegateOnce(
            policy = RunPolicy(quotas = RunQuotas(tokens = 600)),
            after = 1,
            report = { "child finished" },
        )
        val parent = record(seen.result.runId)
        val child = record(seen.child.runId)
        say(
            "P4",
            "parent quota=600 tokens; parent status=${seen.result.status}; parent record=${tokens(parent)} child record=${tokens(
                child,
            )} total=${tokens(parent) + tokens(child)}",
        )
        say("P4", "steps completed: parent=${steps(parent)} child=${steps(child)}")

        val alone = breaker(seen.result.runId) { door.repository.getEventsByRunId(it) }
        val joined = breaker(seen.result.runId) { id ->
            runCatching {
                val rows = listOf(id, seen.child.runId).map { door.repository.getEventsByRunId(it).getOrThrow() }
                DecodedRows(rows.flatten(), rows.flatMap { it.undecodable })
            }
        }
        val rules = RunQuotas(tokens = 600).asRules()
        say("P4", "Breaker over parent record: ${alone.admit(null, rules).getOrThrow()}")
        say("P4", "Breaker over parent+child record: ${joined.admit(null, rules).getOrThrow()}")
        assertEquals(RunStatus.Succeeded, seen.result.status)

        val timed = delegateOnce(
            policy = RunPolicy(quotas = RunQuotas(wallClock = 10.minutes)),
            after = 1,
            onChildStep = { clock.advance(10.minutes) },
            report = { "child finished" },
        )
        say("P4", "wall clock 10m, child took 10m: parent status=${timed.result.status} ${describe(timed.result)}")
    }

    @Test
    fun `P5 a hold in the child the tool does not report is invisible to the parent`() = runBlocking<Unit> {
        val seen = delegateOnce(childHolds = true, after = 1, report = { "child ended ${it.status}" })
        say(
            "P5",
            "child=${seen.child.status} resumable=${seen.child.resumable}; parent=${seen.result.status} ${describe(
                seen.result,
            )}",
        )
        say(
            "P5",
            "held records=${held.list().getOrThrow().map { it.heldStepId }.size} (child only=${held.get(
                seen.child.runId,
            ).getOrThrow() != null && held.get(seen.result.runId).getOrThrow() == null})",
        )
        assertEquals(RunStatus.Held, seen.child.status)
        assertEquals(RunStatus.Succeeded, seen.result.status)
    }

    @Test
    fun `P6 a hold passed on holds both and resumes child first`() = runBlocking<Unit> {
        val seen = delegateOnce(childHolds = true, passHold = true, after = 1, report = { "unused" })
        val records = held.list().getOrThrow()
        say("P6", "child=${seen.child.status} parent=${seen.result.status} ${describe(seen.result)}")
        say(
            "P6",
            "records=${records.size}; parent record's reference is the child's run id=${records.single { it.runId == seen.result.runId }.reference == seen.child.runId}",
        )
        val before = seen.delegations.get()

        // A second host over the same store: neither run is open here, as after a restart.
        val other = newHost()
        val child = other.resume(
            runId = seen.child.runId,
            roster = childRoster(),
            seats = childSeats(seen.childTransport),
            resolution = HoldResolution.Completed("sent"),
            tools = setOf(holding(SEND)),
            policy = RunPolicy(),
        )
        val childResult = child.execute()
        child.close()
        val parent = other.resume(
            runId = seen.result.runId,
            roster = parentRoster(),
            seats = parentSeats(seen.parentTransport),
            resolution = HoldResolution.Completed("child report: ${childResult.status}"),
            tools = setOf(seen.tool),
            policy = RunPolicy(),
        )
        val parentResult = parent.execute()
        parent.close()
        say(
            "P6",
            "after resume: child=${childResult.status} parent=${parentResult.status} ${describe(parentResult)}; delegate tool ran again=${seen.delegations.get() - before} times; records left=${held.list().getOrThrow().size}",
        )
        assertEquals(RunStatus.Succeeded, parentResult.status)
    }

    @Test
    fun `P7 cancelling the parent reaches the child`() = runBlocking<Unit> {
        for (closes in listOf(true, false)) {
            val localHost = newHost()
            val reached = CompletableDeferred<Unit>()
            var childOpened: HostedRun? = null
            var childThrew: Throwable? = null
            var childStatus: RunStatus? = null
            val transport = Metered(childPlan(false), onStep = { reached.complete(Unit); awaitCancellation() })
            val tool = tool(DELEGATE) { request ->
                val child = localHost.open(
                    childRoster(),
                    childSeats(transport),
                    goal("Look into it"),
                    setOf(holding(SEND)),
                )
                childOpened = child
                try {
                    childStatus = child.execute().status
                } catch (e: Throwable) {
                    childThrew = e
                    throw e
                } finally {
                    if (closes) child.close()
                }
                success(request, "child finished")
            }
            val run = localHost.open(parentRoster(), parentSeats(Metered(parentPlan(1))), goal("Parent"), setOf(tool))
            var parentThrew: Throwable? = null
            val job = scope.launch {
                try {
                    run.execute()
                } catch (e: Throwable) {
                    parentThrew = e
                    throw e
                } finally {
                    run.close()
                }
            }
            withTimeout(20.seconds) { reached.await() }
            job.cancelAndJoin()
            val childId = assertNotNull(childOpened).runId
            say(
                "P7",
                "tool closes in finally=$closes: parent threw=${parentThrew?.let { it::class.simpleName }} child threw=${childThrew?.let { it::class.simpleName }} child status=$childStatus",
            )
            say("P7", "  child tail=${types(childId).takeLast(3)}; parent tail=${types(run.runId).takeLast(4)}")
            val again = runCatching {
                localHost.open(
                    childRoster(),
                    childSeats(Metered(childPlan(false))),
                    goal("Again"),
                    setOf(holding(SEND)),
                    runId = childId,
                )
            }
            say("P7", "  child id can be opened again=${again.isSuccess} ${again.exceptionOrNull()?.message.orEmpty()}")
            again.getOrNull()?.close()
        }
    }

    @Test
    fun `P8 a final refusal in the child`() = runBlocking<Unit> {
        for (passes in listOf(true, false)) {
            val final = UpstreamRefusal(retryCanHelp = false, code = "insufficient_credit", status = 402)
            val parentTransport = Metered(parentPlan(0))
            val tool = tool(DELEGATE) { request ->
                val transport = Metered(childPlan(false), onStep = { throw UpstreamRefusedException(final, "refused") })
                val child = host.open(childRoster(), childSeats(transport), goal("Look into it"), setOf(holding(SEND)))
                val result = child.execute()
                child.close()
                failure(request, "child ended ${result.status}", result.refusal.takeIf { passes })
            }
            val run = host.open(
                parentRoster(),
                parentSeats(parentTransport),
                goal("Parent"),
                setOf(tool),
                RunPolicy(cycles = 3),
            )
            val result = run.execute()
            run.close()
            say(
                "P8",
                "tool passes the refusal on=$passes: parent=${result.status} refusal=${result.refusal?.code} cyclesUsed=${result.cyclesUsed} steps=${result.stepOutcomes.size}",
            )
        }
    }

    @Test
    fun `P9 what the tool can read about its own run`() = runBlocking<Unit> {
        for (installed in listOf(false, true)) {
            var inContext: String? = null
            var requestRunId: String? = null
            var childStarts: Boolean? = null
            var parentFlag: Boolean? = null
            val delegate = tool(DELEGATE) { request ->
                val around = currentCoroutineContext()[HostedRun]
                inContext = around?.runId
                requestRunId = request.runId
                parentFlag = around?.readExternalContent
                // The brief is drawn from the external result the step before returned.
                val brief = request.priorResults.joinToString { it.toString() }
                val child = host.open(
                    childRoster(),
                    childSeats(Metered(childPlan(false))),
                    goal("Look into: $brief"),
                    setOf(holding(SEND)),
                )
                childStarts = child.readExternalContent
                child.execute()
                child.close()
                success(request, "child finished")
            }
            val lookup = tool(LOOKUP) { success(it, "text from outside") }
            val plan = planJson(
                planStep("Look it up", SeatTool(HOST_ROLE, LOOKUP).id, HOST_ROLE.value),
                planStep("Delegate it", SeatTool(HOST_ROLE, DELEGATE).id, HOST_ROLE.value),
            )
            val run = host.open(
                parentRoster(LOOKUP),
                parentSeats(Metered(plan)),
                goal("Parent"),
                setOf(delegate, lookup),
            )
            if (installed) withContext(run) { run.execute() } else run.execute()
            run.close()
            say(
                "P9",
                "consumer wraps in withContext(run)=$installed: HostedRun in tool=${inContext != null} request.runId is parent's=${requestRunId == run.runId} parent flag=$parentFlag child flag at start with an external brief=$childStarts",
            )
        }
    }

    @Test
    fun `P10 ids and seat identity`() = runBlocking<Unit> {
        var sameId: Throwable? = null
        var sameIdOtherHost: Throwable? = null
        val transport = Metered(childPlan(false))
        val tool = tool(DELEGATE) { request ->
            val id = request.runId
            sameId = runCatching {
                host.open(childRoster(), childSeats(transport), goal("Child"), setOf(holding(SEND)), runId = id)
            }.exceptionOrNull()
            val elsewhere = runCatching {
                newHost().open(childRoster(), childSeats(transport), goal("Child"), setOf(holding(SEND)), runId = id)
            }
            sameIdOtherHost = elsewhere.exceptionOrNull()
            elsewhere.getOrNull()?.close()
            val child = host.open(
                childRoster(),
                childSeats(transport, id = HOST_ID),
                goal("Child"),
                setOf(holding(SEND)),
            )
            child.execute()
            child.close()
            success(request, "child finished with the parent's agent id")
        }
        val run = host.open(parentRoster(), parentSeats(Metered(parentPlan(0))), goal("Parent"), setOf(tool))
        val result = run.execute()
        run.close()
        say(
            "P10",
            "child under the parent's run id, same host: ${sameId?.let { it::class.simpleName + ": " + it.message } ?: "accepted"}",
        )
        say("P10", "child under the parent's run id, second host: ${sameIdOtherHost?.message ?: "accepted"}")
        say("P10", "child reusing the parent seat's agent id: accepted, parent=${result.status}")
    }

    @Test
    fun `P11 goals and LEARN`() = runBlocking<Unit> {
        val seen = delegateOnce(report = { "child finished" })
        for ((who, id) in listOf("parent" to seen.result.runId, "child" to seen.child.runId)) {
            val outcomes = door.database.outcomeMemoryStoreQueries.getOutcomesByRunId(id).executeAsList().size
            val knowledge = door.database.knowledgeStoreQueries.findKnowledgeByRunId(id).executeAsList().size
            val tree = GoalBranch.over(door.database, door.doorFor(HOST_ID)).tree(id)
            say("P11", "$who: outcome rows=$outcomes knowledge rows=$knowledge goal tree=${tree.toString().take(200)}")
        }
    }

    @Test
    fun `P12 a long report is clipped before the next step reads it`() = runBlocking<Unit> {
        for (size in listOf(1000, 1100, 2000)) {
            val seen = delegateOnce(after = 1, report = { "HEAD " + "x".repeat(size - 10) + " TAIL" })
            val next = seen.parentTransport.prompts.last { "HEAD " in it && MARKER in it }
            say("P12", "report of $size chars: next step sees its head=${"HEAD " in next} tail=${" TAIL" in next}")
        }
    }

    @Test
    fun `P13 nothing bounds depth and siblings can overlap`() = runBlocking<Unit> {
        var deepest = 0
        fun nested(depth: Int): Tool<*> = tool(DELEGATE) { request ->
            deepest = maxOf(deepest, depth)
            if (depth < 5) {
                val child = host.open(
                    parentRoster(),
                    parentSeats(Metered(parentPlan(0)), "seat-$depth"),
                    goal("Level $depth"),
                    setOf(nested(depth + 1)),
                )
                child.execute()
                child.close()
            }
            success(request, "level $depth done")
        }
        val run = host.open(parentRoster(), parentSeats(Metered(parentPlan(0))), goal("Parent"), setOf(nested(1)))
        val result = run.execute()
        run.close()
        say("P13", "nested delegation reached depth $deepest, parent=${result.status}")

        val bothIn = CompletableDeferred<Unit>()
        val inFlight = java.util.concurrent.atomic.AtomicInteger()
        val fan = tool(DELEGATE) { request ->
            val results = coroutineScope {
                (1..2).map { n ->
                    async {
                        val transport = Metered(childPlan(false), onStep = {
                            if (inFlight.incrementAndGet() == 2) bothIn.complete(Unit)
                            withTimeout(20.seconds) { bothIn.await() }
                        })
                        val child = host.open(
                            childRoster(),
                            childSeats(transport, "seat-child-$n"),
                            goal("Part $n"),
                            setOf(holding(SEND)),
                        )
                        child.execute().also { child.close() }
                    }
                }.awaitAll()
            }
            success(request, results.joinToString { it.status.toString() })
        }
        val fanned = host.open(parentRoster(), parentSeats(Metered(parentPlan(0))), goal("Parent"), setOf(fan))
        val fannedResult = fanned.execute()
        fanned.close()
        say("P13", "two children in flight at once=${bothIn.isCompleted}, ${describe(fannedResult)}")
        assertTrue(bothIn.isCompleted)
    }

    // ---- fixture ----

    private class Seen(
        val result: RunResult,
        val child: RunResult,
        val tool: Tool<*>,
        val parentTransport: Metered,
        val childTransport: Metered,
        val delegations: java.util.concurrent.atomic.AtomicInteger,
    )

    private suspend fun delegateOnce(
        parentId: String? = null,
        childId: String? = null,
        policy: RunPolicy = RunPolicy(),
        after: Int = 0,
        childHolds: Boolean = false,
        passHold: Boolean = false,
        onChildStep: suspend () -> Unit = {},
        report: (RunResult) -> String,
    ): Seen {
        val parentTransport = Metered(parentPlan(after))
        val childTransport = Metered(childPlan(childHolds), onChildStep)
        val delegations = java.util.concurrent.atomic.AtomicInteger()
        var childResult: RunResult? = null
        val tool = tool(DELEGATE) { request ->
            delegations.incrementAndGet()
            val child = host.open(
                roster = childRoster(),
                seats = childSeats(childTransport),
                goal = goal("Look into it", id = "child-goal"),
                tools = setOf(holding(SEND)),
                runId = childId,
            )
            val result = try {
                child.execute()
            } finally {
                child.close()
            }
            childResult = result
            if (passHold && result.status == RunStatus.Held) {
                heldOutcome(request, "the delegated work is waiting", result.runId)
            } else {
                success(request, report(result))
            }
        }
        val run = host.open(
            roster = parentRoster(),
            seats = parentSeats(parentTransport),
            goal = goal("Parent goal"),
            tools = setOf(tool),
            policy = policy,
            runId = parentId,
        )
        val result = run.execute()
        run.close()
        return Seen(result, assertNotNull(childResult), tool, parentTransport, childTransport, delegations)
    }

    private fun newHost(): RunHost = rosterRunHost(
        createEventApi = door::doorFor,
        agentScope = scope,
        heldRuns = held,
        goalBranch = { seatDoor -> GoalBranch.over(door.database, seatDoor) },
    )

    /** Reports 500 tokens for every reasoning step and nothing for PERCEIVE or PLAN. */
    private class Metered(
        private val plan: String,
        private val onStep: suspend () -> Unit = {},
    ) : UpstreamLlmClient {
        val prompts = CopyOnWriteArrayList<String>()

        override suspend fun call(request: ChatCompletionRequest, configuration: AIConfiguration): ChatCompletion {
            val prompt = request.messages.joinToString("\n") { it.content.orEmpty() }
            prompts += prompt
            val isStep = MARKER in prompt
            if (isStep) onStep()
            val answer = when {
                "perception module" in prompt -> PERCEPTION_JSON
                isStep -> "a conclusion"
                else -> plan
            }
            return ChatCompletion(
                id = generateUUID("probe-completion"),
                created = 0L,
                model = ModelId(configuration.model.name),
                choices = listOf(
                    ChatChoice(index = 0, message = ChatMessage(role = ChatRole.Assistant, content = answer)),
                ),
                usage = if (isStep) Usage(promptTokens = 400, completionTokens = 100, totalTokens = 500) else null,
            )
        }
    }

    private fun parentPlan(after: Int): String = planJson(
        planStep("Delegate it", SeatTool(HOST_ROLE, DELEGATE).id, HOST_ROLE.value),
        *(1..after).map { planStep("Weigh the report $it", null, HOST_ROLE.value) }.toTypedArray(),
    )

    private fun childPlan(holds: Boolean): String = if (holds) {
        planJson(planStep("Send it", SeatTool(HOST_ROLE, SEND).id, HOST_ROLE.value))
    } else {
        planJson(
            planStep("Think about it", null, HOST_ROLE.value),
            planStep("Think again", null, HOST_ROLE.value),
        )
    }

    private fun roster(vararg tools: String) = RosterConfig(
        host = HOST_ROLE,
        roles = listOf(RoleConfig(id = HOST_ROLE, title = "Host", instructions = PROMPT, tools = tools.toSet())),
    )

    private fun parentRoster(vararg more: String) = roster(DELEGATE, *more)
    private fun childRoster() = roster(SEND)

    private fun seat(id: String, transport: UpstreamLlmClient) = mapOf(
        HOST_ROLE to HostedAgent(
            id = id,
            role = HOST_ROLE,
            charter = "You are the host of this run.",
            aiConfiguration = AIConfiguration_Default(AIProvider_Anthropic, AIModel_Claude.Sonnet_5),
            upstreamLlmClient = transport,
            memory = store,
        ),
    )

    private fun parentSeats(transport: UpstreamLlmClient, id: String = HOST_ID) = seat(id, transport)
    private fun childSeats(transport: UpstreamLlmClient, id: String = "seat-child") = seat(id, transport)

    private fun tool(
        id: String,
        run: suspend (ExecutionRequest<ExecutionContext.NoChanges>) -> ExecutionOutcome,
    ): FunctionTool<ExecutionContext.NoChanges> = FunctionTool(
        id = id,
        name = id,
        description = "probe tool $id",
        requiredAgentAutonomy = AgentActionAutonomy.FULLY_AUTONOMOUS,
        executionFunction = run,
    )

    private fun holding(id: String) = tool(id) {
        sent += it
        heldOutcome(it, "waiting for approval", "decision-1")
    }

    private fun success(r: ExecutionRequest<*>, message: String) = ExecutionOutcome.NoChanges.Success(
        r.context.executorId,
        r.context.ticket.id,
        r.context.task.id,
        clock.now(),
        clock.now(),
        message,
    )

    private fun failure(r: ExecutionRequest<*>, message: String, refusal: UpstreamRefusal?) =
        ExecutionOutcome.NoChanges.Failure(
            executorId = r.context.executorId,
            ticketId = r.context.ticket.id,
            taskId = r.context.task.id,
            executionStartTimestamp = clock.now(),
            executionEndTimestamp = clock.now(),
            message = message,
            refusal = refusal,
        )

    private fun heldOutcome(r: ExecutionRequest<*>, reason: String, reference: String) = ExecutionOutcome.Held(
        executorId = r.context.executorId,
        ticketId = r.context.ticket.id,
        taskId = r.context.task.id,
        executionStartTimestamp = clock.now(),
        executionEndTimestamp = clock.now(),
        reason = reason,
        reference = reference,
    )

    private fun breaker(id: String, read: suspend (String) -> Result<DecodedRows<StoredEvent>>) =
        Breaker(userGrants = { UserGrants() }, actorId = HOST_ID, runId = id, runEvents = read, clock = clock)

    private suspend fun record(id: String): List<StoredEvent> = door.repository.getEventsByRunId(id).getOrThrow()

    private fun rows(id: String) = door.database.eventStoreQueries.getEventsByRunId(id).executeAsList()
    private fun raw(id: String) = rows(id).map { it.payload }
    private fun ids(id: String) = rows(id).map { it.event_id }.toSet()
    private fun causes(id: String) = rows(id).mapNotNull { it.caused_by }
    private suspend fun types(id: String) = record(id).map { it.event::class.simpleName }
    private suspend fun counts(id: String) = types(id).groupingBy { it }.eachCount()

    private fun tokens(events: List<StoredEvent>) = events
        .mapNotNull { (it.event as? ProviderCallCompletedEvent)?.usage }
        .sumOf { (it.inputTokens ?: 0) + (it.outputTokens ?: 0) }

    private fun steps(events: List<StoredEvent>) = events.count { it.event is PlanEvent.PlanStepCompleted }

    private suspend fun trace(id: String): String {
        val trace = ArcTraceProjection(door.database).project(id).getOrThrow()
        return "events=${trace.phases.sumOf { it.events.size }} modelCalls=${trace.phases.sumOf { it.modelInvocations.size }} " +
            "toolCalls=${trace.phases.sumOf { it.toolCalls.size }} memoryWrites=${trace.phases.sumOf { it.memoryWrites.size }}"
    }

    private fun describe(result: RunResult) = result.stepOutcomes.map {
        when (it) {
            is StepOutcome.Failure -> "Failure(${it.error.take(140)})"
            is StepOutcome.Held -> "Held(${it.reason})"
            is StepOutcome.Skipped -> "Skipped(${it.reason})"
            is StepOutcome.Success -> "Success(${it.details.take(90)})"
            else -> it.toString().take(90)
        }
    }

    /** Raw stdout: CI's Gradle hides a test's System.out, and forwards the worker's own stream. */
    private fun say(probe: String, line: String) {
        FileOutputStream(FileDescriptor.out).apply {
            write("\nPROBE $probe | $line\n".toByteArray())
            flush()
        }
    }

    private companion object {
        const val HOST_ID = "seat-host"
        const val DELEGATE = "delegate"
        const val LOOKUP = "lookup"
        const val SEND = "send"
        const val MARKER = "You are carrying out one step of a plan"
        val HOST_ROLE = RoleId("planner")
        val PROMPT = PromptRef(id = "test-prompt", version = 1)
    }
}
