package link.socket.ampere.propel

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import link.socket.ampere.agents.config.AgentActionAutonomy
import link.socket.ampere.agents.definition.AgentId
import link.socket.ampere.agents.domain.RunId
import link.socket.ampere.agents.domain.event.DelegationEvent
import link.socket.ampere.agents.domain.event.EventId
import link.socket.ampere.agents.domain.event.EventSource
import link.socket.ampere.agents.domain.event.PlanEvent
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.agents.domain.outcome.StepOutcome
import link.socket.ampere.agents.domain.status.TaskStatus
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.agents.environment.workspace.ExecutionWorkspace
import link.socket.ampere.agents.events.api.AgentEventApi
import link.socket.ampere.agents.events.utils.generateUUID
import link.socket.ampere.agents.execution.dataBlock
import link.socket.ampere.agents.execution.detailText
import link.socket.ampere.agents.execution.request.ExecutionContext
import link.socket.ampere.agents.execution.request.ExecutionRequest
import link.socket.ampere.agents.execution.tools.FunctionTool
import link.socket.ampere.agents.execution.tools.Tool
import link.socket.ampere.agents.execution.tools.ToolId
import link.socket.ampere.agents.execution.truncateForPrompt
import link.socket.ampere.api.AmpereStableApi
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.Roster
import link.socket.ampere.trace.RunUsage

/**
 * What a coordinator hands over with the work: the whole of what the child run is told (AMPR-550).
 *
 * Structured rather than prose so that a brief with a part missing is a brief that was not
 * written, which a dispatch can refuse. A call of the [delegateTool] with any part absent opens
 * no run.
 *
 * @property problem What has to be solved, in the coordinator's words.
 * @property acceptanceCriteria How anyone could tell it is done. At least one.
 * @property contextSummary What the coordinator already knows that bears on it.
 * @property decisions What has been decided and is not to be reopened. May be empty, but the
 *   call has to say so.
 * @property handoffContract What to hand back, and in what form.
 */
@AmpereStableApi
@Serializable
data class CoordinatorDigest(
    val problem: String,
    val acceptanceCriteria: List<String>,
    val contextSummary: String,
    val decisions: List<String>,
    val handoffContract: String,
) {

    init {
        require(problem.isNotBlank()) { "a digest states the problem" }
        require(acceptanceCriteria.isNotEmpty() && acceptanceCriteria.none { it.isBlank() }) {
            "a digest states at least one acceptance criterion, and none of them blank"
        }
        require(contextSummary.isNotBlank()) { "a digest summarises the context" }
        require(decisions.none { it.isBlank() }) { "a decision in a digest says what was decided" }
        require(handoffContract.isNotBlank()) { "a digest says what to hand back" }
    }

    /** The digest as text for a prompt. Model-written, so a caller puts it in a data block. */
    internal fun asText(): String = buildString {
        appendLine("Problem: $problem")
        appendLine("Acceptance criteria:")
        acceptanceCriteria.forEach { appendLine("- $it") }
        appendLine("Context: $contextSummary")
        appendLine("Decisions already made:")
        if (decisions.isEmpty()) appendLine("- none") else decisions.forEach { appendLine("- $it") }
        append("Hand back: $handoffContract")
    }
}

/**
 * What a child run hands back (AMPR-550). Folded from its result and record; no model writes it.
 *
 * @property childRunId The run that did the work.
 * @property status How it ended.
 * @property done The steps that succeeded, by description.
 * @property found What the last step that succeeded produced, clipped; null when none did.
 * @property unresolved What did not get done and why: failed, held and skipped steps, whatever a
 *   verifier still found wrong, or why the run could not start.
 * @property evidence The ids of the `PlanStepCompleted` events of the steps in [done], on the
 *   child's record.
 * @property usage What the child cost, its LEARN included and any run *it* delegated to excluded.
 *   Null when its record could not be read.
 */
@AmpereStableApi
@Serializable
data class DelegationReport(
    val childRunId: RunId,
    val status: RunStatus,
    val done: List<String> = emptyList(),
    val found: String? = null,
    val unresolved: List<String> = emptyList(),
    val evidence: List<EventId> = emptyList(),
    val usage: RunUsage? = null,
) {

    /**
     * The report as the parent's later steps read it, in at most [MAX_CHARS] characters.
     *
     * Cut field by field rather than at the end, so what is unresolved and where the evidence is
     * arrive however long the rest is. `DelegationEvent.Returned` carries the report uncut.
     */
    fun render(): String {
        val fixed = buildList {
            add("Delegated run: ${status.name}")
            add("Unresolved: ${unresolved.clippedList(UNRESOLVED_CHARS)}")
            add("Evidence: run ${childRunId.clipped(RUN_ID_CHARS)}; events ${evidence.wholeIds(EVENT_IDS_CHARS)}")
            usage?.let { spent ->
                val tokens = spent.total.inputTokens + spent.total.outputTokens
                add("Usage: $tokens tokens" + (spent.total.estimatedUsd?.let { ", $it USD" } ?: ""))
            }
            add("Done: ${done.clippedList(DONE_CHARS)}")
        }.joinToString("\n")
        val room = MAX_CHARS - fixed.length - FOUND_LABEL.length
        return fixed + FOUND_LABEL + (found ?: "nothing").clipped(room)
    }

    companion object {

        /** The most characters [render] returns: short enough that no prompt clips it again. */
        const val MAX_CHARS: Int = 1100

        private const val UNRESOLVED_CHARS = 320
        private const val RUN_ID_CHARS = 120
        private const val EVENT_IDS_CHARS = 200
        private const val DONE_CHARS = 160
        private const val ITEM_CHARS = 140
        private const val FOUND_LABEL = "\nFound: "

        private fun String.clipped(limit: Int): String =
            if (length <= limit) this else take(limit - 1) + "…"

        /** As many whole items as fit, then how many were left out. The first is always there. */
        private fun List<String>.clippedList(limit: Int): String {
            if (isEmpty()) return "none"
            val kept = mutableListOf<String>()
            for (item in this) {
                val next = item.replace('\n', ' ').clipped(ITEM_CHARS)
                if (kept.isNotEmpty() && kept.sumOf { it.length + 2 } + next.length > limit) break
                kept += next
            }
            return kept.joinToString("; ") + leftOut(size - kept.size)
        }

        /** Ids are looked up, so one is there whole or not at all. */
        private fun List<EventId>.wholeIds(limit: Int): String {
            if (isEmpty()) return "none"
            var used = 0
            val kept = takeWhile { id ->
                used += id.length + 2
                used <= limit
            }
            val rest = size - kept.size
            return if (kept.isEmpty()) "$rest on its record" else kept.joinToString(", ") + leftOut(rest)
        }

        private fun leftOut(count: Int): String = if (count > 0) " (+$count more)" else ""
    }
}

/**
 * Everything about a child run that is the consumer's to decide (AMPR-550). The model supplies
 * the [CoordinatorDigest] and nothing else: it cannot name a seat, a tool or a limit.
 *
 * A child gets what is here and nothing more. The parent's seats, tools, consent, rules and
 * memory do not reach it unless this names them again.
 *
 * @property roster The child's roles and which of them hosts.
 * @property seats Who fills them. None may reuse an agent id of the parent run: a seat's id is
 *   its event door's identity, and two runs open at once through one door could not be told
 *   apart. A call that finds one opens no run.
 * @property policy The child's policy. No default, because its quotas are the decision to make.
 *   Each run-wide quota is lowered to what the parent has left when that is less; a quota left
 *   null here is still capped by the parent's.
 * @property maxChildren The most runs one run may open, counted over every delegate tool it has
 *   from the `Delegated` events on its record, so across its cycles and across a hold. No
 *   default.
 * @property tools What the child's seats may dispatch, as `RunHost.open` takes them.
 * @property maxDepth How many delegations deep a run may be opened. 1, the default, lets a run a
 *   consumer opened delegate and its children not. The lowest limit on the way down holds.
 * @property workspace The checkout the child works in, or null for the parent's.
 */
@AmpereStableApi
data class Delegation(
    val roster: Roster,
    val seats: Map<RoleId, HostedAgent>,
    val policy: RunPolicy,
    val maxChildren: Int,
    val tools: Set<Tool<*>> = emptySet(),
    val maxDepth: Int = 1,
    val workspace: ExecutionWorkspace? = null,
) {

    init {
        require(maxChildren >= 1) { "a delegation allows at least one child run; got $maxChildren" }
        require(maxDepth >= 1) { "a delegation goes at least one run deep; got $maxDepth" }
    }

    companion object {

        /**
         * A [Delegation] keyed by each seat's own [HostedAgent.role], for a caller that cannot
         * build a `Map<RoleId, …>`, as `RunHost.openSeats` is for `RunHost.open`.
         */
        fun of(
            roster: Roster,
            seats: List<HostedAgent>,
            policy: RunPolicy,
            maxChildren: Int,
            tools: Set<Tool<*>> = emptySet(),
            maxDepth: Int = 1,
            workspace: ExecutionWorkspace? = null,
        ): Delegation = Delegation(
            roster = roster,
            seats = seatsByRole(seats),
            policy = policy,
            maxChildren = maxChildren,
            tools = tools,
            maxDepth = maxDepth,
            workspace = workspace,
        )
    }
}

/**
 * A tool that hands work to a run of its own (AMPR-550).
 *
 * Give it to `RunHost.open` with the run's other tools and name [id] in the
 * [RoleConfig.tools][link.socket.ampere.roster.RoleConfig.tools] of each seat that may delegate.
 * A step that names it opens a child run on [host] over [delegation], with a context and a quota
 * of its own, runs it to its end inside the step, and results in its bounded [DelegationReport].
 * None of the child's step results reach the parent.
 *
 * The step's arguments are a [CoordinatorDigest]. It fails, and opens no run, when a part of the
 * digest is missing, a child seat reuses one of the parent's agent ids, the parent is at
 * [Delegation.maxChildren] or [Delegation.maxDepth], or the parent has nothing left of a quota.
 *
 * How the child ends decides the step:
 *
 * - `Succeeded`: the step succeeds with the report.
 * - `Partial`, `Failed` or `Stopped`: the step fails with the report as its error. A refusal that
 *   ended the child does not end the parent.
 * - `Held`: the step holds, with the child's run id as its reference. Resume the child, then hand
 *   its result to [RunHost.settleDelegation] and the answer to [RunHost.resume] for the parent.
 * - Cancelling the parent cancels the child, which still closes.
 *
 * Not `concurrentSafe`: a child can hold, and the caps are counted one call at a time. It works
 * only in a hosted run's step.
 *
 * @param host Where the child opens. It has to write to the store the parent's does, or the
 *   parent's quotas cannot count what the child spends.
 */
@AmpereStableApi
fun delegateTool(
    id: ToolId,
    host: RunHost,
    delegation: Delegation,
): FunctionTool<ExecutionContext.NoChanges> = FunctionTool(
    id = id,
    name = "Delegate",
    description = "Hands a self-contained piece of work to a separate team " +
        "(${delegation.roster.all().joinToString { it.title }}) that sees only the brief you write, " +
        "and returns one short report. State the brief in full.",
    requiredAgentAutonomy = AgentActionAutonomy.FULLY_AUTONOMOUS,
    executionFunction = { request -> delegate(request, host, delegation) },
    argumentSchema = DIGEST_SCHEMA,
)

private const val PROBLEM = "problem"
private const val ACCEPTANCE_CRITERIA = "acceptanceCriteria"
private const val CONTEXT_SUMMARY = "contextSummary"
private const val DECISIONS = "decisions"
private const val HANDOFF_CONTRACT = "handoffContract"

private val DIGEST_SCHEMA: JsonObject = buildJsonObject {
    putJsonObject("properties") {
        fun argument(name: String, type: String, description: String) = putJsonObject(name) {
            put("type", type)
            put("description", description)
        }
        argument(PROBLEM, "string", "What has to be solved, in your own words, not the request repeated.")
        argument(ACCEPTANCE_CRITERIA, "array", "One or more strings: how to tell the work is done.")
        argument(CONTEXT_SUMMARY, "string", "What is already known that bears on it. Nothing else is passed on.")
        argument(DECISIONS, "array", "Strings: what is already decided. An empty array if nothing is.")
        argument(HANDOFF_CONTRACT, "string", "What to hand back, and in what form.")
    }
    putJsonArray("required") {
        add(PROBLEM)
        add(ACCEPTANCE_CRITERIA)
        add(CONTEXT_SUMMARY)
        add(DECISIONS)
        add(HANDOFF_CONTRACT)
    }
}

/**
 * The digest [arguments] state. The schema check has seen that each name is there and of its type;
 * what an array holds, and whether text is blank, it does not look at.
 */
private fun digestFrom(arguments: JsonObject?): CoordinatorDigest {
    fun text(name: String): String =
        requireNotNull((arguments?.get(name) as? JsonPrimitive)?.contentOrNull) { "the brief has no $name" }

    fun texts(name: String): List<String> =
        requireNotNull(arguments?.get(name) as? JsonArray) { "the brief has no $name" }.map { item ->
            requireNotNull((item as? JsonPrimitive)?.contentOrNull) { "every entry of $name is a string" }
        }

    return CoordinatorDigest(
        problem = text(PROBLEM),
        acceptanceCriteria = texts(ACCEPTANCE_CRITERIA),
        contextSummary = text(CONTEXT_SUMMARY),
        decisions = texts(DECISIONS),
        handoffContract = text(HANDOFF_CONTRACT),
    )
}

/**
 * What a hosted run's step tells a delegate tool about the run it is in (AMPR-550).
 *
 * Installed by [RosterHostedRun] around each step's dispatch. Internal, and not the run: a
 * consumer that wants [HostedRun] in the context still puts it there itself.
 *
 * @property lineage How deep this run is and what is above it.
 * @property agentIds The run's own seats.
 * @property readExternalContent Read when a child is about to be briefed, not when the step began.
 * @property quotasLeft What is left of the run's quotas and the seat's own. Throws when the record
 *   cannot be read, which refuses the child.
 */
internal class DelegationScope(
    val runId: RunId,
    val seat: RoleId,
    val door: AgentEventApi,
    val lineage: DelegationLineage,
    val agentIds: Set<AgentId>,
    val readExternalContent: () -> Boolean,
    val quotasLeft: suspend () -> QuotasLeft,
) : AbstractCoroutineContextElement(DelegationScope) {

    companion object Key : CoroutineContext.Key<DelegationScope>
}

/**
 * Where a run stands among delegations. [Root] for one a consumer opened.
 *
 * In the context only while a child is being opened, which is how [RosterRunHost] learns it
 * without `RunHost.open` taking a parameter no consumer should fill.
 *
 * @property depth How many delegations deep the run is.
 * @property maxDepth The deepest a run below it may be, or null while nothing has limited it.
 * @property agentIds The seats of every run above it.
 * @property readExternalContent What the run's own flag starts at.
 */
internal class DelegationLineage(
    val depth: Int,
    val maxDepth: Int?,
    val agentIds: Set<AgentId>,
    val readExternalContent: Boolean,
) : AbstractCoroutineContextElement(DelegationLineage) {

    companion object Key : CoroutineContext.Key<DelegationLineage> {
        val Root: DelegationLineage =
            DelegationLineage(depth = 0, maxDepth = null, agentIds = emptySet(), readExternalContent = false)
    }
}

/**
 * What a run has left to give a child, null where nothing limits it (AMPR-550): the tighter of the
 * run's own quota and the delegating seat's.
 */
internal class QuotasLeft(
    val tokens: Long? = null,
    val wallClock: Duration? = null,
    val steps: Int? = null,
    val usd: Double? = null,
) {

    /**
     * [asked] with each run-wide quota lowered to what is left. Throws when nothing is left of one,
     * since no quota can be zero and a child with nothing to spend has no reason to open.
     *
     * A quota on one of the child's seats is left as it is: the run-wide one is checked first, so a
     * seat can never spend past it.
     */
    fun carve(asked: RunQuotas): RunQuotas {
        val spent = buildList {
            if (tokens != null && tokens <= 0) add("tokens")
            if (wallClock != null && !wallClock.isPositive()) add("time")
            if (steps != null && steps <= 0) add("steps")
            if (usd != null && usd <= 0.0) add("USD")
        }
        if (spent.isNotEmpty()) {
            throw DelegationRefused("this run's quota leaves a child no ${spent.joinToString()} to spend")
        }
        return asked.copy(
            tokens = least(asked.tokens, tokens),
            wallClock = least(asked.wallClock, wallClock),
            steps = least(asked.steps, steps),
            usd = least(asked.usd, usd),
        )
    }
}

/** The smaller of two limits, where null is no limit. */
internal fun <T : Comparable<T>> least(a: T?, b: T?): T? = when {
    a == null -> b
    b == null -> a
    else -> minOf(a, b)
}

/** Thrown for a delegation that may not go ahead. Nothing was opened. */
private class DelegationRefused(message: String) : IllegalStateException(message)

private suspend fun delegate(
    request: ExecutionRequest<ExecutionContext.NoChanges>,
    host: RunHost,
    delegation: Delegation,
): ExecutionOutcome {
    val scope = coroutineContext[DelegationScope]
        ?: return request.failed("Nothing was delegated: this tool opens a run only from a step of a hosted run")

    val childRunId = generateUUID("hosted-run", delegation.roster.host.value)
    val brief = try {
        brief(request, scope, delegation, childRunId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return request.failed("Nothing was delegated: ${e.message}")
    }

    val report = try {
        val result = runChild(request, host, delegation, childRunId, brief)
        if (result.status == RunStatus.Held) return request.held(childRunId, result)
        withContext(NonCancellable) { reportOf(result, scope.door) }
    } catch (e: Exception) {
        // The parent was cancelled, and the child with it: it closed in its `finally`, and what
        // it left undone nobody is waiting to read. A cancellation of the child's own, such as a
        // transport's timeout, is a child that failed.
        if (e is CancellationException) coroutineContext.ensureActive()
        DelegationReport(
            childRunId = childRunId,
            status = RunStatus.Failed,
            unresolved = listOf("the run did not finish: ${e.message ?: e::class.simpleName}"),
        )
    }
    withContext(NonCancellable) { scope.door.publishReturned(scope.runId, report) }

    val rendered = report.render()
    return if (report.status == RunStatus.Succeeded) request.succeeded(rendered) else request.failed(rendered)
}

/** What a child is opened with, once nothing stands in its way. */
private class Brief(val digest: CoordinatorDigest, val policy: RunPolicy, val lineage: DelegationLineage)

/**
 * Checks everything that can refuse the child, then puts `Delegated` on the record. Throws, with
 * nothing opened, for a refusal and for a record that could not be read or written: the caps and
 * the parent's quotas are counted from that event, so no child opens without it.
 */
private suspend fun brief(
    request: ExecutionRequest<ExecutionContext.NoChanges>,
    scope: DelegationScope,
    delegation: Delegation,
    childRunId: RunId,
): Brief {
    val digest = digestFrom(request.arguments)

    val depth = scope.lineage.depth + 1
    val maxDepth = minOf(scope.lineage.maxDepth ?: delegation.maxDepth, delegation.maxDepth)
    if (depth > maxDepth) {
        throw DelegationRefused("this run is ${scope.lineage.depth} deep and the depth limit is $maxDepth")
    }

    val above = scope.lineage.agentIds + scope.agentIds
    val reused = delegation.seats.values.map { it.id }.filter { it in above }
    if (reused.isNotEmpty()) {
        throw DelegationRefused("the child's seats reuse agent ids of the run above it: ${reused.joinToString()}")
    }

    val rows = scope.door.getRunEvents(scope.runId).getOrThrow()
    check(rows.undecodable.isEmpty()) { "the record of run '${scope.runId}' cannot be read whole" }
    val opened = rows.count { it.event is DelegationEvent.Delegated }
    if (opened >= delegation.maxChildren) {
        throw DelegationRefused("this run has opened $opened of the ${delegation.maxChildren} runs it may")
    }

    val quotas = scope.quotasLeft().carve(delegation.policy.quotas)
    val readExternal = scope.readExternalContent()
    val door = scope.door
    door.publish(
        DelegationEvent.Delegated(
            eventId = generateUUID("delegated", door.agentId),
            childRunId = childRunId,
            runId = scope.runId,
            digest = digest,
            seat = scope.seat.value,
            depth = depth,
            maxDepth = maxDepth,
            readExternalContent = readExternal,
            eventSource = EventSource.Agent(door.agentId),
            timestamp = door.clock.now(),
        ),
        runId = scope.runId,
    ).getOrThrow()

    val policy = delegation.policy
    return Brief(
        digest = digest,
        // The goal wraps the digest in instructions, which are nothing to search memory for.
        policy = policy.copy(
            quotas = quotas,
            recall = policy.recall.copy(query = policy.recall.query ?: digest.problem),
        ),
        lineage = DelegationLineage(depth, maxDepth, above, readExternal),
    )
}

private suspend fun runChild(
    request: ExecutionRequest<ExecutionContext.NoChanges>,
    host: RunHost,
    delegation: Delegation,
    childRunId: RunId,
    brief: Brief,
): RunResult {
    val run = withContext(brief.lineage) {
        host.open(
            roster = delegation.roster,
            seats = delegation.seats,
            goal = Task.Step(
                id = generateUUID("delegated-goal"),
                status = TaskStatus.Pending,
                description = "Carry out the work described in the brief below, meet every one of its " +
                    "acceptance criteria, and hand back what it asks for.\n" + dataBlock(brief.digest.asText()),
            ),
            tools = delegation.tools,
            policy = brief.policy,
            runId = childRunId,
            workspace = delegation.workspace ?: request.workspace,
        )
    }
    // Carrying the child, so a tool of its own that looks up the run finds it and not the parent.
    return withContext(run) {
        try {
            run.execute()
        } finally {
            run.close()
        }
    }
}

/** [result] as its report, with the evidence and the final cost read from the run's record. */
internal suspend fun reportOf(result: RunResult, door: AgentEventApi): DelegationReport {
    val finished = result.stepOutcomes.filter { it is StepOutcome.Success || it is StepOutcome.PartialSuccess }
    val record = door.getRunEvents(result.runId).getOrNull()?.takeIf { it.undecodable.isEmpty() }
    val finishedIds = finished.mapTo(mutableSetOf()) { it.id }

    val unresolved = result.stepOutcomes.mapNotNull { step ->
        when (step) {
            is StepOutcome.Success -> null
            is StepOutcome.PartialSuccess -> "${step.stepDescription}: ${step.failureCount} part(s) failed"
            is StepOutcome.Failure -> "${step.stepDescription}: ${step.error}"
            is StepOutcome.Held -> "${step.stepDescription}: waiting, ${step.reason}"
            is StepOutcome.Skipped -> "${step.stepDescription}: ${step.reason}"
        }
    } + result.violations.map { "check ${it.probeId.value} still fails: ${it.verdict.reason}" }

    return DelegationReport(
        childRunId = result.runId,
        status = result.status,
        done = finished.map { it.stepDescription },
        found = finished.lastOrNull()?.detailText()?.truncateForPrompt(),
        unresolved = unresolved.ifEmpty {
            if (result.status == RunStatus.Succeeded) {
                emptyList()
            } else {
                listOf(
                    result.refusal?.let { "the model provider refused: ${it.describe()}" }
                        ?: "no step says why the run ended so",
                )
            }
        },
        evidence = record.orEmpty()
            .mapNotNull { it.event as? PlanEvent.PlanStepCompleted }
            .filter { it.stepId in finishedIds && it.outcome.isFinished() }
            .map { it.eventId },
        usage = record?.let { RunUsage.of(it) } ?: result.usage,
    )
}

private fun StepOutcome.isFinished(): Boolean = this is StepOutcome.Success || this is StepOutcome.PartialSuccess

/** Puts [report] on the parent's record. A publish the store refused is reported by the door. */
internal suspend fun AgentEventApi.publishReturned(parentRunId: RunId, report: DelegationReport) {
    publish(
        DelegationEvent.Returned(
            eventId = generateUUID("returned", agentId),
            childRunId = report.childRunId,
            runId = parentRunId,
            report = report,
            eventSource = EventSource.Agent(agentId),
            timestamp = clock.now(),
        ),
        runId = parentRunId,
    )
}

private fun ExecutionRequest<ExecutionContext.NoChanges>.succeeded(message: String): ExecutionOutcome {
    val now = Clock.System.now()
    return ExecutionOutcome.NoChanges.Success(
        executorId = context.executorId,
        ticketId = context.ticket.id,
        taskId = context.task.id,
        executionStartTimestamp = now,
        executionEndTimestamp = now,
        message = message,
    )
}

/** Never carries a `refusal`: one that ended the child says nothing about the parent's own calls. */
private fun ExecutionRequest<ExecutionContext.NoChanges>.failed(message: String): ExecutionOutcome {
    val now = Clock.System.now()
    return ExecutionOutcome.NoChanges.Failure(
        executorId = context.executorId,
        ticketId = context.ticket.id,
        taskId = context.task.id,
        executionStartTimestamp = now,
        executionEndTimestamp = now,
        message = message,
    )
}

private fun ExecutionRequest<ExecutionContext.NoChanges>.held(childRunId: RunId, result: RunResult): ExecutionOutcome {
    val now = Clock.System.now()
    val waitingOn = result.stepOutcomes.firstNotNullOfOrNull { it as? StepOutcome.Held }?.reason
    return ExecutionOutcome.Held(
        executorId = context.executorId,
        ticketId = context.ticket.id,
        taskId = context.task.id,
        executionStartTimestamp = now,
        executionEndTimestamp = now,
        reason = "the delegated run is held" + (waitingOn?.let { ": $it" } ?: ""),
        reference = childRunId,
    )
}
