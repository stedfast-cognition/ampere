package link.socket.ampere.agents.domain.reasoning

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import link.socket.ampere.agents.domain.RunId
import link.socket.ampere.agents.domain.Urgency
import link.socket.ampere.agents.domain.event.EventSource
import link.socket.ampere.agents.domain.event.PlanEvent
import link.socket.ampere.agents.domain.outcome.ContentOrigin
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.agents.domain.outcome.Outcome
import link.socket.ampere.agents.domain.outcome.StepOutcome
import link.socket.ampere.agents.domain.outcome.TrippedRule
import link.socket.ampere.agents.domain.outcome.originOfAll
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.agents.domain.task.TaskId
import link.socket.ampere.agents.domain.task.planStepDescription
import link.socket.ampere.agents.domain.task.planStepSeat
import link.socket.ampere.agents.events.api.AgentEventApi
import link.socket.ampere.agents.events.utils.generateUUID
import link.socket.ampere.agents.execution.executor.ExecutorId
import link.socket.ampere.llm.UpstreamRefusal

/**
 * Orchestrates the execution of multi-step plans.
 *
 * This component handles the "Operate" phase of the PROPEL cognitive loop,
 * managing the execution of plan steps with proper error handling,
 * step tracking, and outcome aggregation.
 *
 * Features:
 * - Sequential step execution with dependency tracking, and for a hosted run that asks
 *   for it, a ready-set walk that runs independent steps together (AMPR-549)
 * - Critical failure detection and early termination
 * - A held step — one waiting on a person — ends the walk too (AMPR-425)
 * - Step outcome collection for analysis
 * - Context passing between steps: the running chain of
 *   [StepContext.priorResults] (AMPR-408), plus whatever a step names in
 *   `StepResult.contextUpdates` (e.g., created issue IDs)
 *
 * Usage:
 * ```kotlin
 * val executor = PlanExecutor()
 * val result = executor.execute(plan, priorResults = emptyList()) { step, context ->
 *     when (step) {
 *         is PMTask.CreateIssues -> executeCreateIssues(step, context)
 *         is PMTask.AssignTask -> executeAssignTask(step, context)
 *         else -> StepResult.skip("Unknown step type")
 *     }
 * }
 * ```
 *
 * @property executorId What the plan's own summary outcome is attributed to: [PLAN_EXECUTOR_ID]
 *   unless a caller names something else. Not the agent (AMPR-443, F17) — a plan's summary
 *   was produced by the walk, not by any one executor, and each step's own outcome already
 *   names the executor that ran it. Callers used to pass the agent's id here.
 * @property eventApi The agent's event door (AMPR-389). With one, each executed step
 *   leaves a [PlanEvent.PlanStepStarted] / [PlanEvent.PlanStepCompleted] pair under
 *   [runId], so an Arc run's trace shows the steps Execute actually ran. Null keeps the
 *   silence this class had before — a plan executed outside a run, or by a caller with
 *   no door, publishes nothing.
 * @property runId The Arc run the plan belongs to. Goes on both events and on their
 *   envelope, which is what `ArcTraceProjection` joins on.
 */
class PlanExecutor(
    private val executorId: ExecutorId = PLAN_EXECUTOR_ID,
    private val eventApi: AgentEventApi? = null,
    private val runId: RunId? = null,
    private val stepEventApi: ((Task) -> AgentEventApi?)? = null,
) {

    /**
     * The door [step]'s pair leaves through: the one [stepEventApi] names for it,
     * else [eventApi].
     *
     * One plan, several publishers, because a roster-hosted run's steps run on
     * different seats and a seat's provenance *is* its door's identity (AMPR-393).
     * Without this the whole plan's pairs would be attributed to whoever walked it,
     * and the trace could not say which seat ran which step — only which seat the
     * step was assigned to, which is a different claim. A caller with one executor
     * passes no resolver and every pair leaves through [eventApi], as before.
     */
    private fun doorFor(step: Task): AgentEventApi? = stepEventApi?.invoke(step) ?: eventApi

    /**
     * Executes a plan step by step.
     *
     * @param plan The plan to execute
     * @param priorResults What already happened before this plan's first step — the
     *   results of the steps the caller has run, oldest first (AMPR-408). It seeds
     *   [StepContext.priorResults], so a step executor reads the whole chain from one
     *   place no matter how the plan reached it. The live Execute path matters here:
     *   since AMPR-396 it wraps each step of the Plan phase's output in its own
     *   one-step plan, so without a seed every step would see an empty chain. Required
     *   rather than defaulted for the same reason `generatePlan`'s `relevantKnowledge`
     *   is (AMPR-388): a caller with nothing to pass says `emptyList()` and says it on
     *   purpose.
     * @param stepExecutor Function to execute individual steps
     * @return PlanExecutionResult with overall outcome and step details
     */
    suspend fun execute(
        plan: Plan,
        priorResults: List<StepOutcome>,
        stepExecutor: suspend (Task, StepContext) -> StepResult,
    ): PlanExecutionResult = execute(
        plan = plan,
        priorResults = priorResults,
        firstStepIndex = 0,
        totalSteps = plan.tasks.size,
        earlierStepOutcomes = emptyList(),
        stepExecutor = stepExecutor,
    )

    /**
     * Executes the steps of [plan] that remain of a plan already part-walked (AMPR-431).
     *
     * The same walk as the overload above, for a caller that ran the plan's first steps
     * earlier — a hosted run carrying on after a hold, possibly in another process. A
     * separate overload rather than defaulted parameters, so a caller passing the step
     * executor positionally keeps compiling.
     *
     * @param plan The steps still to run, as a plan: the approved plan with the steps
     *   before [firstStepIndex] removed.
     * @param priorResults As above: everything that happened before [plan]'s first step.
     * @param firstStepIndex Where [plan]'s first step stood in the plan a person approved,
     *   counted from 0 (AMPR-431). A hosted run that resumes after a hold walks only the
     *   steps after the held one, and its `PlanStepStarted.stepIndex` and `totalSteps` are
     *   those of the approved plan, so a reader of the trace sees step 3 of 5 and not step
     *   0 of 2.
     * @param totalSteps How many steps the approved plan has.
     * @param earlierStepOutcomes What the approved plan's steps before [firstStepIndex]
     *   ended as, oldest first. Not walked and not published — they have been — but folded
     *   into the overall outcome beside the steps walked here, so a plan walked in two
     *   parts settles to the outcome it would have settled to in one. A walk of no steps
     *   with earlier outcomes folds those alone.
     * @param stepExecutor Function to execute individual steps
     * @return PlanExecutionResult with overall outcome and the details of the steps walked
     *   here — [earlierStepOutcomes] are not repeated in its `stepOutcomes`
     */
    suspend fun execute(
        plan: Plan,
        priorResults: List<StepOutcome>,
        firstStepIndex: Int,
        totalSteps: Int,
        earlierStepOutcomes: List<StepOutcome>,
        stepExecutor: suspend (Task, StepContext) -> StepResult,
    ): PlanExecutionResult = execute(
        plan = plan,
        priorResults = priorResults,
        stepIndices = plan.tasks.indices.map { firstStepIndex + it },
        totalSteps = totalSteps,
        earlierStepOutcomes = earlierStepOutcomes,
        stepExecutor = stepExecutor,
    )

    /**
     * The walk the other overloads are cases of, for a hosted run (AMPR-549): the steps of
     * [plan] may be any of the approved plan's, and may run together.
     *
     * With [maxConcurrentSteps] at 1 the steps run in plan order, each in the caller's own
     * coroutine. Above 1 it is a ready-set walk ([walkReadySteps]).
     *
     * @param stepIndices Where each of [plan]'s steps stood in the approved plan, counted from
     *   0. Not always a run of consecutive numbers: when steps overlap, the ones left after a
     *   hold are not only the ones after it.
     * @param maxConcurrentSteps The most steps running at once.
     * @param mayOverlap Whether two steps may run at the same time. Asked of a step that is
     *   ready against each one running, and only above a limit of 1.
     */
    internal suspend fun execute(
        plan: Plan,
        priorResults: List<StepOutcome>,
        stepIndices: List<Int>,
        totalSteps: Int,
        earlierStepOutcomes: List<StepOutcome>,
        maxConcurrentSteps: Int = 1,
        mayOverlap: (Task, Task) -> Boolean = { _, _ -> true },
        stepExecutor: suspend (Task, StepContext) -> StepResult,
    ): PlanExecutionResult {
        require(maxConcurrentSteps >= 1) { "a walk runs at least one step at a time; got $maxConcurrentSteps" }
        require(stepIndices.size == plan.tasks.size) {
            "every step has its place in the approved plan; got ${stepIndices.size} for ${plan.tasks.size} step(s)"
        }
        val startTime = Clock.System.now()

        // Handle empty or non-task plans
        if (plan !is Plan.ForTask || (plan.tasks.isEmpty() && earlierStepOutcomes.isEmpty())) {
            val taskId = if (plan is Plan.ForTask) plan.task.id else ""
            return PlanExecutionResult(
                // A plan emptied by a refusal did not get as far as having nothing to do (AMPR-520).
                outcome = plan.refusedOutcome()?.copy(executorId = executorId) ?: ExecutionOutcome.NoChanges.Success(
                    executorId = executorId,
                    ticketId = "",
                    taskId = taskId,
                    message = "Plan has no steps to execute",
                    executionStartTimestamp = startTime,
                    executionEndTimestamp = Clock.System.now(),
                    origin = ContentOrigin.Own,
                ),
                stepOutcomes = emptyList(),
                context = MutableStepContext(priorResults).toImmutable(),
            )
        }

        val walk = PlanSteps(plan, priorResults, stepIndices, totalSteps, stepExecutor)
        val (stepOutcomes, context) = if (maxConcurrentSteps == 1) {
            walkInOrder(walk)
        } else {
            walkReadySteps(walk, maxConcurrentSteps, mayOverlap)
        }

        // Build overall outcome
        val endTime = Clock.System.now()
        val folded = earlierStepOutcomes + stepOutcomes
        val summary = buildSummary(folded, context)
        val lesson = lessonOf(plan, folded)
        val hasFailures = folded.any { it is StepOutcome.Failure }
        val heldStep = folded.firstNotNullOfOrNull { it as? StepOutcome.Held }
        // AMPR-453: the fold's text quotes its steps — the summary lists their errors and
        // held reasons, and a one-step plan's message becomes the step's own report — so it
        // is the run's own only when every step was.
        val origin = originOfAll(folded.map { it.origin })
        // AMPR-520: the refusal a step failed on, for a reader of the fold alone. One no retry
        // can help comes first, because it is what the caller has to act on.
        val refusals = folded.mapNotNull { (it as? StepOutcome.Failure)?.refusal }
        val refusal = refusals.firstOrNull { !it.retryCanHelp } ?: refusals.firstOrNull()

        // A hold outranks an earlier non-critical failure: it is why the walk ended.
        val overallOutcome = when {
            heldStep != null -> ExecutionOutcome.Held(
                executorId = executorId,
                ticketId = "",
                taskId = plan.task.id,
                executionStartTimestamp = startTime,
                executionEndTimestamp = endTime,
                reason = heldStep.reason,
                reference = heldStep.reference,
                origin = origin,
            )
            hasFailures -> ExecutionOutcome.NoChanges.Failure(
                executorId = executorId,
                ticketId = "",
                taskId = plan.task.id,
                executionStartTimestamp = startTime,
                executionEndTimestamp = endTime,
                message = summary,
                origin = origin,
                refusal = refusal,
                lesson = lesson,
            )
            else -> ExecutionOutcome.NoChanges.Success(
                executorId = executorId,
                ticketId = "",
                taskId = plan.task.id,
                executionStartTimestamp = startTime,
                executionEndTimestamp = endTime,
                message = summary,
                origin = origin,
                lesson = lesson,
            )
        }

        return PlanExecutionResult(
            outcome = overallOutcome,
            stepOutcomes = stepOutcomes,
            context = context.toImmutable(),
        )
    }

    /** Runs the steps one at a time, in plan order, in the caller's own coroutine. */
    private suspend fun walkInOrder(walk: PlanSteps): WalkedPlan {
        val stepOutcomes = mutableListOf<StepOutcome>()
        val context = MutableStepContext(walk.priorResults)

        for (offset in walk.tasks.indices) {
            val startedAt = Clock.System.now()
            publishStepStarted(walk.plan, walk.tasks[offset], walk.stepIndices[offset], walk.totalSteps, startedAt)
            val settled = runStep(walk, offset, startedAt, context.toImmutable())
            stepOutcomes += settled.outcome
            context.take(settled)

            val stop = stopAfter(settled.outcome, walk.stepIndices[offset]) ?: continue
            walk.tasks.drop(offset + 1).mapTo(stepOutcomes) { it.neverStarted(stop) }
            break
        }
        return WalkedPlan(stepOutcomes, context)
    }

    /**
     * Runs independent steps together (AMPR-549).
     *
     * A step is ready once every step it depends on has ended, whatever it ended as: what a
     * failed parent costs is the step executor's decision, as it is in order. Ready steps
     * start in plan order, up to [maxConcurrentSteps] at once, and one that [mayOverlap] keeps
     * from starting beside what is running does not hold up the ready ones after it.
     *
     * A step depends on what its `Task.Step.dependsOn` names among the steps *before* it. One
     * the plan does not hold, or holds later, is no reason to wait, so a walk always has a step
     * it can start and cannot deadlock. A step of any other type cannot say what it depends on,
     * and waits for every step before it.
     *
     * A critical failure or a hold starts nothing new, and neither does a cancelled scope. The
     * steps running finish, and each leaves its completed pair; the ones never started are
     * skipped for the first stop there was. Outcomes, and what each step is handed, are in plan
     * order whatever order the steps ended in.
     *
     * One coroutine — this one — decides what starts and publishes each step's start, so starts
     * are on the record in the order they were made. The steps run on the caller's dispatcher.
     * They start [CoroutineStart.ATOMIC], because by then the start is on the record, and a
     * cancellation landing between the two would leave it without its completion.
     */
    @OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
    private suspend fun walkReadySteps(
        walk: PlanSteps,
        maxConcurrentSteps: Int,
        mayOverlap: (Task, Task) -> Boolean,
    ): WalkedPlan {
        val tasks = walk.tasks
        val parents = tasks.indices.map(walk::parentsOf)
        val settled = arrayOfNulls<SettledStep>(tasks.size)
        val finished = Channel<Int>(Channel.UNLIMITED)
        val waiting = tasks.indices.toMutableList()
        val running = mutableListOf<Int>()
        val ended = mutableSetOf<Int>()
        var stop: WalkStop? = null

        fun end(offset: Int) {
            running -= offset
            ended += offset
            if (stop == null) stop = settled[offset]?.let { stopAfter(it.outcome, walk.stepIndices[offset]) }
        }

        fun nextToStart(): Int? {
            if (stop != null || running.size >= maxConcurrentSteps) return null
            return waiting.firstOrNull { offset ->
                ended.containsAll(parents[offset]) && running.all { mayOverlap(tasks[it], tasks[offset]) }
            }
        }

        try {
            coroutineScope {
                while (true) {
                    // Everything already finished is read before anything starts, so a stop
                    // that has happened is seen by the next start and not by the one after.
                    while (true) end(finished.tryReceive().getOrNull() ?: break)

                    val offset = nextToStart()
                    if (offset == null) {
                        if (running.isEmpty()) break
                        end(finished.receive())
                        continue
                    }

                    ensureActive()
                    waiting -= offset
                    running += offset
                    val context = contextOver(walk, ended.sorted().mapNotNull { settled[it] }).toImmutable()
                    val startedAt = Clock.System.now()
                    publishStepStarted(walk.plan, tasks[offset], walk.stepIndices[offset], walk.totalSteps, startedAt)
                    launch(start = CoroutineStart.ATOMIC) {
                        settled[offset] = runStep(walk, offset, startedAt, context)
                        finished.trySend(offset)
                    }
                }
            }
        } catch (e: CancellationException) {
            // The caller's own cancellation is reported as it is in order: by what the steps it
            // reached ended as, with the caller left to notice its scope is dead.
            if (currentCoroutineContext().isActive) throw e
        }

        val stoppedBy = stop
            ?: tasks.indices.firstNotNullOfOrNull { offset ->
                settled[offset]?.let { stopAfter(it.outcome, walk.stepIndices[offset]) }
            }
            ?: WalkStop(reason = "Skipped: cancelled before it started", origin = ContentOrigin.Own)
        return WalkedPlan(
            stepOutcomes = tasks.mapIndexed { offset, step ->
                settled[offset]?.outcome ?: step.neverStarted(stoppedBy)
            },
            context = contextOver(walk, settled.filterNotNull()),
        )
    }

    /** What a step is handed when the steps before it that have ended are [settled], in plan order. */
    private fun contextOver(walk: PlanSteps, settled: List<SettledStep>): MutableStepContext =
        MutableStepContext(walk.priorResults).also { context -> settled.forEach { context.take(it) } }

    /**
     * Adds what a step that has run produced: its outcome to the running chain (AMPR-408), so
     * the next step's executor — and so the parameter prompt of whatever tool it nominates —
     * sees it, and any values it named.
     */
    private fun MutableStepContext.take(settled: SettledStep) {
        addResult(settled.outcome)
        settled.contextUpdates.forEach { (key, value) -> set(key, value) }
    }

    /**
     * Runs one step whose start is already on the record, and publishes its completion.
     *
     * The step runs with its plan in its context, which is how the admission
     * `dispatchPlanStep` records before the step runs names the plan (AMPR-472). What the
     * step executor returned is kept even when the walk was cancelled while it ran: leaving
     * `withContext` would otherwise swap that answer — a hosted run's "cancelled before
     * completing" — for the cancellation, and the record of where the walk stopped would read
     * differently than it did.
     */
    private suspend fun runStep(
        walk: PlanSteps,
        offset: Int,
        startedAt: Instant,
        context: StepContext,
    ): SettledStep {
        val step = walk.tasks[offset]
        var returned: StepResult? = null
        val stepResult = try {
            withContext(PlanWalk(walk.plan.id)) {
                walk.stepExecutor(step, context).also { returned = it }
            }
        } catch (e: Exception) {
            returned ?: StepResult.failure(
                description = "Execute step ${step.id}",
                error = "Exception during step execution: ${e.message}",
                isCritical = true,
            )
        }
        val outcome = stepResult.toStepOutcome(
            stepId = step.id,
            startTimestamp = startedAt,
            endTimestamp = Clock.System.now(),
        )
        publishStepCompleted(walk.plan, step, walk.stepIndices[offset], walk.totalSteps, outcome)
        return SettledStep(outcome, stepResult.contextUpdates)
    }

    /**
     * Why nothing starts after a step that ended as [outcome], or null when the walk goes on:
     * a critical failure, or a hold. A held step is waiting on a person, so the steps after it
     * would be handed an output that does not exist yet (AMPR-425). The stop is here rather
     * than in any one caller so that every walk of a plan obeys it.
     *
     * A skip inherits the origin of the step that caused it: a held reason is the tool's own
     * text and is quoted into the skip's (AMPR-453).
     */
    private fun stopAfter(outcome: StepOutcome, index: Int): WalkStop? = when {
        outcome is StepOutcome.Failure && outcome.isCritical ->
            WalkStop("Skipped due to critical failure in step ${index + 1}", outcome.origin)
        outcome is StepOutcome.Held ->
            WalkStop("Skipped: step ${index + 1} is held (${outcome.reason})", outcome.origin)
        else -> null
    }

    private fun Task.neverStarted(stop: WalkStop): StepOutcome.Skipped = StepOutcome.Skipped(
        id = id,
        stepDescription = neverStartedDescription(id),
        timestamp = Clock.System.now(),
        reason = stop.reason,
        origin = stop.origin,
    )

    /**
     * The step is about to run. Published before the step executor is called, so a step
     * that never returns still shows up in the trace as started-and-unfinished rather
     * than not at all.
     */
    private suspend fun publishStepStarted(
        plan: Plan.ForTask,
        step: Task,
        index: Int,
        totalSteps: Int,
        startedAt: Instant,
    ) {
        val door = doorFor(step) ?: return
        door.publishPlanEvent(
            PlanEvent.PlanStepStarted(
                eventId = generateUUID("plan-step-started", plan.id, step.id),
                planId = plan.id,
                stepId = step.id,
                stepDescription = step.describe(),
                stepIndex = index,
                totalSteps = totalSteps,
                eventSource = EventSource.Agent(door.agentId),
                timestamp = startedAt,
                runId = runId,
                assignedTo = step.planStepSeat,
            ),
        )
    }

    /**
     * The step has run and its outcome is known. The description comes off the outcome
     * rather than the task: that is what the step executor reported having done, where
     * `Task.describe` is only what the plan asked for.
     *
     * Internal rather than private for the one step whose outcome is known without a walk:
     * a held step a hosted run resumes, whose result the consumer reported (AMPR-431). Its
     * `PlanStepStarted` went out before it held; this is the completion it was owed.
     */
    internal suspend fun publishStepCompleted(
        plan: Plan.ForTask,
        step: Task,
        index: Int,
        totalSteps: Int,
        outcome: StepOutcome,
    ) {
        val door = doorFor(step) ?: return
        door.publishPlanEvent(
            PlanEvent.PlanStepCompleted(
                eventId = generateUUID("plan-step-completed", plan.id, step.id),
                planId = plan.id,
                stepId = step.id,
                stepDescription = outcome.stepDescription,
                stepIndex = index,
                totalSteps = totalSteps,
                outcome = outcome,
                eventSource = EventSource.Agent(door.agentId),
                timestamp = Clock.System.now(),
                urgency = if (outcome is StepOutcome.Failure) Urgency.MEDIUM else Urgency.LOW,
                runId = runId,
                assignedTo = step.planStepSeat,
            ),
        )
    }

    /**
     * Under [NonCancellable] for the same reason as the provider-call telemetry: the step
     * has already run by the time the completion row is written, and a cancellation landing
     * here would lose the record of work that happened. It also keeps [execute]'s control
     * flow what it was — the loop catches a step's own cancellation and reports it as a
     * critical failure, and a publish that threw instead would turn that into a throw.
     */
    private suspend fun AgentEventApi.publishPlanEvent(event: PlanEvent) {
        withContext(NonCancellable) {
            publish(event, runId = this@PlanExecutor.runId)
        }
    }

    /**
     * Builds a summary message from step outcomes.
     *
     * Every failure's own error is listed, not just how many there were (AMPR-405).
     * This string becomes the `message` of the [ExecutionOutcome.NoChanges.Failure]
     * the plan settles to, and it is the only thing a caller holding that outcome has
     * to go on — a count told it that something failed and nothing about what, so a
     * whole plan that could not run reported the same `✗ Failure: 3` whether the tools
     * errored, the permissions were denied, or the agent had no executor at all.
     */
    private fun buildSummary(
        stepOutcomes: List<StepOutcome>,
        context: MutableStepContext,
    ): String = buildString {
        val successCount = stepOutcomes.count { it is StepOutcome.Success }
        val partialCount = stepOutcomes.count { it is StepOutcome.PartialSuccess }
        val failures = stepOutcomes.filterIsInstance<StepOutcome.Failure>()
        val held = stepOutcomes.filterIsInstance<StepOutcome.Held>()
        val skippedCount = stepOutcomes.count { it is StepOutcome.Skipped }

        appendLine("Plan execution complete:")
        appendLine("  ✓ Success: $successCount")
        if (partialCount > 0) {
            appendLine("  ⚠ Partial: $partialCount")
        }
        if (failures.isNotEmpty()) {
            appendLine("  ✗ Failure: ${failures.size}")
            failures.forEach { failure ->
                appendLine("      ${failure.stepDescription}: ${failure.error}")
            }
        }
        held.forEach { step ->
            appendLine("  ⏸ Held: ${step.stepDescription}: ${step.reason}")
        }
        if (skippedCount > 0) {
            appendLine("  ⊘ Skipped: $skippedCount")
        }

        // Add context-specific summaries
        context.getAll().forEach { (key, value) ->
            when {
                key.startsWith("created_") && value is Map<*, *> -> {
                    appendLine()
                    appendLine("Created ${value.size} items")
                }
            }
        }
    }

    /**
     * What the walk taught, as a sentence a person can read (AMPR-531): which steps worked and
     * which did not, by what they were asked to do, with the first line of each failure's error.
     *
     * [buildSummary]'s counts are for whoever is watching the run. This is for LEARN, which
     * keeps it for the next run and for the person reading what was learned.
     */
    private fun lessonOf(plan: Plan.ForTask, stepOutcomes: List<StepOutcome>): String {
        val asked = plan.tasks.associate { it.id to it.planStepDescription }
        fun StepOutcome.name() = (asked[id] ?: stepDescription).trim().trimEnd('.')

        val worked = stepOutcomes.mapNotNull { outcome ->
            when (outcome) {
                is StepOutcome.Success -> outcome.name()
                is StepOutcome.PartialSuccess -> "${outcome.name()} (in part)"
                else -> null
            }
        }
        val failed = stepOutcomes.filterIsInstance<StepOutcome.Failure>().map { failure ->
            val error = failure.error.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            if (error == null) failure.name() else "${failure.name()} ($error)"
        }
        return listOfNotNull(
            worked.takeIf { it.isNotEmpty() }?.joinToString("; ", prefix = "This worked: ", postfix = "."),
            failed.takeIf { it.isNotEmpty() }?.joinToString("; ", prefix = "This did not work: ", postfix = "."),
        ).joinToString(" ").ifEmpty { "No step of this plan had anything to do." }
    }

    companion object {
        /**
         * The executor a plan's summary outcome names (AMPR-443): the walk itself. The same
         * shape as an Arc run's own outcome, which names the Arc rather than any one agent.
         */
        const val PLAN_EXECUTOR_ID: ExecutorId = "plan"

        private fun neverStartedDescription(stepId: TaskId): String = "Execute step $stepId"

        /**
         * Whether [outcome] is the skip a walk writes for a step it stopped before reaching,
         * rather than what a step that was dispatched ended as (AMPR-549). A hosted run that
         * resumes runs exactly these: when steps overlap, a step's place in the plan no longer
         * says whether it ran before the hold. Told by the description, which for a dispatched
         * step is the plan's own words, so it reads a record of any age.
         */
        internal fun neverStarted(outcome: StepOutcome): Boolean =
            outcome is StepOutcome.Skipped && outcome.stepDescription == neverStartedDescription(outcome.id)
    }
}

/** The steps one walk is over, and how each is run. */
private class PlanSteps(
    val plan: Plan.ForTask,
    val priorResults: List<StepOutcome>,
    val stepIndices: List<Int>,
    val totalSteps: Int,
    val stepExecutor: suspend (Task, StepContext) -> StepResult,
) {
    val tasks: List<Task> get() = plan.tasks

    /** The offsets of the steps before [offset] that the step there has to wait for. */
    fun parentsOf(offset: Int): List<Int> {
        val before = 0 until offset
        val named = (tasks[offset] as? Task.Step)?.dependsOn ?: return before.toList()
        return before.filter { tasks[it].id in named }
    }
}

/** One step that has run: how it ended, and the values it named for the steps after it. */
private class SettledStep(val outcome: StepOutcome, val contextUpdates: Map<String, Any>)

/** Why a walk starts nothing more, as the steps it never started say it. */
private class WalkStop(val reason: String, val origin: ContentOrigin)

/** Every step's outcome in plan order, and the context the ones that ran left behind. */
private data class WalkedPlan(val stepOutcomes: List<StepOutcome>, val context: MutableStepContext)

/**
 * The plan [PlanExecutor] is walking, in the coroutine context of each step it hands its
 * step executor (AMPR-472).
 *
 * It is how `dispatchPlanStep` names the plan on the `PlanEvent.StepAdmitted` it publishes
 * before a step runs. The step executor is the caller's lambda, and both drivers' lambdas
 * hand the dispatcher the step and the results before it, never the plan; carrying the id
 * here, the way a hosted run is carried as a context element, keeps it out of every
 * signature in between. Read with `currentCoroutineContext()[PlanWalk]`. A step dispatched
 * outside a walk has none, and publishes no admission, the same way it has no
 * `PlanStepStarted` / `PlanStepCompleted` pair for one to sit between.
 */
internal class PlanWalk(val planId: PlanId) : AbstractCoroutineContextElement(PlanWalk) {
    companion object Key : CoroutineContext.Key<PlanWalk>
}

/**
 * What the plan asked this step to do. Only the two plan-step types carry a
 * description; anything else is named by its id, matching the fallback
 * [PlanExecutor] already used when turning a thrown step into a
 * [StepResult.Failure].
 */
private fun Task.describe(): String = planStepDescription ?: "Execute step $id"

/**
 * Result of executing a single step.
 *
 * Every variant carries the [origin] of its text (AMPR-453), [ContentOrigin.External]
 * unless the step executor knows better — `SparkBasedAgent.executePlanStep` sets it from
 * the tool it ran, or from a reasoning step's inputs — and [toStepOutcome] carries it
 * onto the [StepOutcome] every later prompt labels.
 */
sealed class StepResult {
    abstract val description: String
    abstract val contextUpdates: Map<String, Any>

    /** Where this step's text came from. See [ContentOrigin]. */
    abstract val origin: ContentOrigin

    data class Success(
        override val description: String,
        val details: String? = null,
        override val contextUpdates: Map<String, Any> = emptyMap(),
        override val origin: ContentOrigin = ContentOrigin.External,
    ) : StepResult()

    data class PartialSuccess(
        override val description: String,
        val successCount: Int,
        val failureCount: Int,
        val details: String? = null,
        override val contextUpdates: Map<String, Any> = emptyMap(),
        override val origin: ContentOrigin = ContentOrigin.External,
    ) : StepResult()

    /**
     * @property tripped The rule that stopped the step before it ran (AMPR-472), carried
     *   onto [StepOutcome.Failure.tripped]. Null for every failure a rule did not cause.
     * @property refusal The transport's refusal of a model call the step needed (AMPR-520),
     *   carried onto [StepOutcome.Failure.refusal]. Null for every other failure.
     */
    data class Failure(
        override val description: String,
        val error: String,
        val isCritical: Boolean = false,
        override val contextUpdates: Map<String, Any> = emptyMap(),
        override val origin: ContentOrigin = ContentOrigin.External,
        val tripped: TrippedRule? = null,
        val refusal: UpstreamRefusal? = null,
    ) : StepResult()

    data class Skipped(
        override val description: String,
        val reason: String,
        override val contextUpdates: Map<String, Any> = emptyMap(),
        override val origin: ContentOrigin = ContentOrigin.External,
    ) : StepResult()

    /**
     * The step's tool is waiting on a person (AMPR-425). Neither a success nor a failure;
     * [PlanExecutor] stops the walk on it.
     *
     * @property reason What is being waited on, for a person to read
     * @property reference The tool's opaque handle for the hold, carried and never read
     */
    data class Held(
        override val description: String,
        val reason: String,
        val reference: String? = null,
        override val contextUpdates: Map<String, Any> = emptyMap(),
        override val origin: ContentOrigin = ContentOrigin.External,
    ) : StepResult()

    /** This result, with its text attributed to [origin] (AMPR-453). */
    fun withOrigin(origin: ContentOrigin): StepResult = when (this) {
        is Success -> copy(origin = origin)
        is PartialSuccess -> copy(origin = origin)
        is Failure -> copy(origin = origin)
        is Skipped -> copy(origin = origin)
        is Held -> copy(origin = origin)
    }

    /**
     * Converts this result to a StepOutcome with timestamps.
     */
    fun toStepOutcome(
        stepId: String,
        startTimestamp: kotlinx.datetime.Instant,
        endTimestamp: kotlinx.datetime.Instant,
    ): StepOutcome {
        return when (this) {
            is Success -> StepOutcome.Success(
                id = stepId,
                stepDescription = description,
                startTimestamp = startTimestamp,
                endTimestamp = endTimestamp,
                details = details ?: "",
                origin = origin,
            )
            is PartialSuccess -> StepOutcome.PartialSuccess(
                id = stepId,
                stepDescription = description,
                startTimestamp = startTimestamp,
                endTimestamp = endTimestamp,
                successCount = successCount,
                failureCount = failureCount,
                details = details ?: "",
                origin = origin,
            )
            is Failure -> StepOutcome.Failure(
                id = stepId,
                stepDescription = description,
                startTimestamp = startTimestamp,
                endTimestamp = endTimestamp,
                error = error,
                isCritical = isCritical,
                origin = origin,
                tripped = tripped,
                refusal = refusal,
            )
            is Skipped -> StepOutcome.Skipped(
                id = stepId,
                stepDescription = description,
                timestamp = startTimestamp,
                reason = reason,
                origin = origin,
            )
            is Held -> StepOutcome.Held(
                id = stepId,
                stepDescription = description,
                startTimestamp = startTimestamp,
                endTimestamp = endTimestamp,
                reason = reason,
                reference = reference,
                origin = origin,
            )
        }
    }

    companion object {
        fun success(description: String, details: String? = null) =
            Success(description, details)

        fun success(
            description: String,
            details: String? = null,
            contextUpdates: Map<String, Any>,
        ) = Success(description, details, contextUpdates)

        fun partial(
            description: String,
            successCount: Int,
            failureCount: Int,
            details: String? = null,
        ) = PartialSuccess(description, successCount, failureCount, details)

        fun failure(
            description: String,
            error: String,
            isCritical: Boolean = false,
            tripped: TrippedRule? = null,
            refusal: UpstreamRefusal? = null,
        ) = Failure(description, error, isCritical, tripped = tripped, refusal = refusal)

        fun skip(description: String, reason: String) =
            Skipped(description, reason)

        fun held(description: String, reason: String, reference: String? = null) =
            Held(description, reason, reference)
    }
}

/**
 * Immutable context passed between steps.
 */
interface StepContext {
    fun <T> get(key: String): T?
    fun <T> getOrDefault(key: String, default: T): T
    fun contains(key: String): Boolean

    /**
     * What the steps before this one produced, oldest first (AMPR-408) — seeded with
     * whatever the caller had already run, then one entry appended per step this plan
     * executes.
     *
     * This is the typed channel for passing results forward, as against
     * [get]/[set][MutableStepContext.set], which carry only what a step chose to name
     * in `StepResult.contextUpdates`. A step executor that ignores it cannot dispatch
     * a step that depends on an earlier one: the parameter prompt of the tool it
     * nominates is built from the request it hands over, and nothing else carries the
     * chain.
     */
    val priorResults: List<StepOutcome>
}

/**
 * Mutable context that accumulates data during plan execution.
 */
class MutableStepContext(priorResults: List<StepOutcome> = emptyList()) : StepContext {
    private val data = mutableMapOf<String, Any>()
    private val results = priorResults.toMutableList()

    fun set(key: String, value: Any) {
        data[key] = value
    }

    /** Appends the outcome of a step that has just run to the running chain. */
    fun addResult(result: StepOutcome) {
        results += result
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T> get(key: String): T? = data[key] as? T

    override fun <T> getOrDefault(key: String, default: T): T = get(key) ?: default

    override fun contains(key: String): Boolean = data.containsKey(key)

    override val priorResults: List<StepOutcome>
        get() = results.toList()

    fun getAll(): Map<String, Any> = data.toMap()

    fun toImmutable(): StepContext = ImmutableStepContext(data.toMap(), results.toList())
}

/**
 * Immutable snapshot of step context.
 */
private class ImmutableStepContext(
    private val data: Map<String, Any>,
    override val priorResults: List<StepOutcome>,
) : StepContext {
    @Suppress("UNCHECKED_CAST")
    override fun <T> get(key: String): T? = data[key] as? T

    override fun <T> getOrDefault(key: String, default: T): T = get(key) ?: default

    override fun contains(key: String): Boolean = data.containsKey(key)
}

/**
 * Result of executing an entire plan.
 */
data class PlanExecutionResult(
    val outcome: Outcome,
    val stepOutcomes: List<StepOutcome>,
    val context: StepContext,
) {
    val isSuccess: Boolean
        get() = outcome is Outcome.Success

    val hasFailures: Boolean
        get() = stepOutcomes.any { it is StepOutcome.Failure }

    val completedSteps: Int
        get() = stepOutcomes.count { it is StepOutcome.Success || it is StepOutcome.PartialSuccess }

    val totalSteps: Int
        get() = stepOutcomes.size
}
