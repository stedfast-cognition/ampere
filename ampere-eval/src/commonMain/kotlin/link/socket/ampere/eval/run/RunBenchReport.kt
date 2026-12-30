package link.socket.ampere.eval.run

import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import link.socket.ampere.eval.meter.Reading
import link.socket.ampere.propel.RunStatus
import link.socket.ampere.trace.CallUsage
import link.socket.ampere.trace.RunUsage

/**
 * What one run did (AMPR-555).
 *
 * @property goalMet The case's own check. The score.
 * @property status How the run says it ended, or null when it threw first. Beside the score and
 *   never the score: a run can succeed at every step and answer wrongly.
 * @property usage The run's own account of its cost, LEARN included, or null when it could not be
 *   read or the run never opened.
 * @property budget [usage] against the bench's budget, or null when it was given none.
 * @property outputs What the check read, so a miss can be explained.
 * @property error What the run threw, or null.
 */
data class RunRecord(
    val key: RunKey,
    val goalMet: Boolean,
    val status: RunStatus?,
    val usage: RunUsage?,
    val budget: Reading? = null,
    val outputs: List<String> = emptyList(),
    val error: String? = null,
)

/**
 * One arm over its runs. Totals are the runs' own usage added together.
 *
 * @property bySeat Each seat's share of [total], by role, in the order the seats first called.
 * @property wallClock The runs' wall clocks added together; they did not overlap.
 * @property unknownUsage Runs whose usage could not be read. Above zero, every total is a floor.
 * @property unpricedRuns Runs that called a model nothing priced. Above zero, the USD is a floor.
 * @property overBudget Runs whose budget [Reading] did not pass.
 */
data class RunArmSummary(
    val armId: String,
    val runs: Int,
    val goalsMet: Int,
    val total: CallUsage,
    val bySeat: Map<String?, CallUsage>,
    val wallClock: Duration,
    val statuses: Map<RunStatus?, Int>,
    val unknownUsage: Int,
    val unpricedRuns: Int,
    val overBudget: Int,
) {
    /** What each goal met cost, the runs that met none included; null with none met or no price. */
    val usdPerGoalMet: Double?
        get() = total.estimatedUsd?.takeIf { goalsMet > 0 }?.div(goalsMet)
}

/** Every run of a bench, and the per-arm comparison over them. */
data class RunBenchReport(
    val armIds: List<String>,
    val records: List<RunRecord>,
) {
    /** One summary per arm, in the order the arms were given. */
    val arms: List<RunArmSummary>
        get() = armIds.map(::arm)

    fun arm(armId: String): RunArmSummary {
        require(armId in armIds) { "No arm '$armId' in this report; had $armIds" }
        val mine = records.filter { it.key.armId == armId }
        val usages = mine.mapNotNull { it.usage }
        return RunArmSummary(
            armId = armId,
            runs = mine.size,
            goalsMet = mine.count { it.goalMet },
            total = usages.map { it.total }.sum(),
            bySeat = usages.flatMap { it.byAgent }
                .groupBy(keySelector = { it.seat }, valueTransform = { it.usage })
                .mapValues { (_, spent) -> spent.sum() },
            wallClock = usages.sumOf { it.wallClockMs }.milliseconds,
            statuses = mine.groupingBy { it.status }.eachCount(),
            unknownUsage = mine.size - usages.size,
            unpricedRuns = usages.count { it.hasUnpricedCalls },
            overBudget = mine.count { it.budget?.passed == false },
        )
    }

    /** The comparison as Markdown: the arms, each arm's seats, and every goal that was missed. */
    fun render(): String = buildString {
        appendLine("| arm | goals met | model calls | tokens in | tokens out | USD | USD per goal met | wall clock |")
        appendLine("| -- | -- | -- | -- | -- | -- | -- | -- |")
        for (arm in arms) {
            appendLine(
                "| `${arm.armId}` | ${arm.goalsMet}/${arm.runs} | ${arm.total.modelCalls} " +
                    "| ${arm.total.inputTokens} | ${arm.total.outputTokens} | ${usd(arm.total.estimatedUsd)} " +
                    "| ${usd(arm.usdPerGoalMet)} | ${arm.wallClock} |",
            )
        }
        appendLine()
        appendLine("| arm | seat | model calls | tokens in | tokens out | USD |")
        appendLine("| -- | -- | -- | -- | -- | -- |")
        for (arm in arms) {
            for ((seat, spent) in arm.bySeat) {
                appendLine(
                    "| `${arm.armId}` | ${seat ?: "none"} | ${spent.modelCalls} | ${spent.inputTokens} " +
                        "| ${spent.outputTokens} | ${usd(spent.estimatedUsd)} |",
                )
            }
        }
        val notes = arms.flatMap { arm ->
            listOfNotNull(
                "`${arm.armId}`: ${arm.unknownUsage} run(s) of unknown usage; every total is a floor"
                    .takeIf { arm.unknownUsage > 0 },
                "`${arm.armId}`: ${arm.unpricedRuns} run(s) with an unpriced call; the USD is a floor"
                    .takeIf { arm.unpricedRuns > 0 },
                "`${arm.armId}`: ${arm.overBudget} run(s) over budget".takeIf { arm.overBudget > 0 },
            )
        } + records.filterNot { it.goalMet }.map { missed ->
            "not met: ${missed.key}, run ${missed.status ?: "threw"}" + missed.error?.let { " ($it)" }.orEmpty()
        }
        if (notes.isNotEmpty()) {
            appendLine()
            notes.forEach { appendLine("- $it") }
        }
    }

    /** Four places, written out: a small `Double` would print as `7.0E-4`. */
    private fun usd(amount: Double?): String {
        if (amount == null) return "unknown"
        val units = (amount * USD_UNITS).roundToLong()
        return "$${units / USD_UNITS}.${(units % USD_UNITS).toString().padStart(4, '0')}"
    }

    private companion object {
        const val USD_UNITS = 10_000L

        fun List<CallUsage>.sum(): CallUsage = fold(CallUsage(), CallUsage::plus)
    }
}
