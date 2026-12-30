package link.socket.ampere.eval.run

import kotlin.coroutines.cancellation.CancellationException
import link.socket.ampere.agents.domain.outcome.StepOutcome
import link.socket.ampere.agents.domain.status.TaskStatus
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.propel.HostedRun
import link.socket.ampere.propel.RunHost
import link.socket.ampere.propel.RunResult

/**
 * Runs the same goals as hosted runs under named [RunArm]s, and reports what each arm met and
 * what it cost (AMPR-555).
 *
 * `Bench` drives an Arc and calls no model; `DecisionBench` asks a decision client about a run
 * that already happened. This opens a real hosted run per case, arm and repeat, through the
 * [RunHost] a consumer would use.
 *
 * Runs go one after another. A run's wall clock is one of the things measured, and runs sharing
 * a machine and a rate limit would each be charged for the others.
 *
 * What a run cost is the run's own account of it, [HostedRun.usage], read after LEARN. Nothing
 * here counts a call.
 *
 * @param runHost Where runs are opened. Its event door is the caller's, and so is the clock that
 *   door stamps events with, which is what a run's wall clock is read off.
 * @param transports What stands between each seat and its transport: nothing by default, a
 *   [RunRecorder] to keep the calls, a [RunPlayback] to answer from kept ones.
 */
class RunBench(
    private val runHost: RunHost,
    private val transports: RunTransports = RunTransports.Declared,
) {

    /**
     * Opens every case on every arm [repeats] times.
     *
     * A run that throws is a [RunRecord] with the error on it, and the bench goes on.
     *
     * @param budget What each run may cost. Null sets no limit.
     * @param onRecord Called with each record as soon as it exists.
     * @throws StaleRunRecordingException when [transports] is a [RunPlayback] whose recording is
     *   not of these runs. No report is returned: part of a replay is not a measurement.
     */
    suspend fun run(
        cases: List<RunCase>,
        arms: List<RunArm>,
        repeats: Int = 1,
        budget: UsageBudget? = null,
        onRecord: ((RunRecord) -> Unit)? = null,
    ): RunBenchReport {
        require(repeats >= 1) { "A bench runs each case at least once; got repeats=$repeats" }
        require(cases.map { it.id }.toSet().size == cases.size) { "Case ids must be unique" }
        require(arms.map { it.id }.toSet().size == arms.size) { "Arm ids must be unique" }

        val records = arms.flatMap { arm ->
            (0 until repeats).flatMap { repeat ->
                cases.map { case -> runOnce(case, arm, repeat, budget).also { onRecord?.invoke(it) } }
            }
        }
        return RunBenchReport(armIds = arms.map { it.id }, records = records)
    }

    private suspend fun runOnce(case: RunCase, arm: RunArm, repeat: Int, budget: UsageBudget?): RunRecord {
        val key = RunKey(caseId = case.id, armId = arm.id, repeat = repeat)
        val tape = transports.begin(key)
        val seats = arm.seats.mapValues { (_, seat) -> seat.copy(upstreamLlmClient = tape.transportFor(seat)) }

        var run: HostedRun? = null
        var result: RunResult? = null
        var error: String? = null
        try {
            run = runHost.open(
                roster = arm.roster,
                seats = seats,
                goal = Task.Step(id = "goal-${case.id}", status = TaskStatus.Pending, description = case.goal),
                policy = arm.policy,
            )
            result = run.execute()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = "${failure::class.simpleName}: ${failure.message}"
        } finally {
            run?.close()
        }

        // First, and outside the `try`: a run absorbs a failed model call, so a stale recording
        // would otherwise read as an arm that did badly.
        tape.finish()

        val usage = run?.usage()?.getOrNull()
        val outputs = result?.stepOutcomes.orEmpty().mapNotNull(::outputOf)
        return RunRecord(
            key = key,
            goalMet = case.check.isMet(outputs),
            status = result?.status,
            usage = usage,
            budget = budget?.measure(usage),
            outputs = outputs,
            error = error,
        )
    }

    private fun outputOf(outcome: StepOutcome): String? = when (outcome) {
        is StepOutcome.Success -> outcome.details
        is StepOutcome.PartialSuccess -> outcome.details
        is StepOutcome.Failure, is StepOutcome.Held, is StepOutcome.Skipped -> null
    }
}
