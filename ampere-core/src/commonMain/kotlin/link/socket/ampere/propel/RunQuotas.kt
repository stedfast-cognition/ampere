package link.socket.ampere.propel

import kotlin.time.Duration
import link.socket.ampere.api.AmpereStableApi
import link.socket.ampere.field.Hardness
import link.socket.ampere.field.Rule
import link.socket.ampere.roster.RoleId

/**
 * The ceilings a consumer puts on one hosted run (AMPR-445, F14).
 *
 * Each quota is optional, and a run with none set — [None], the default — is capped by
 * nothing but [RunPolicy.cycles], exactly as before quotas existed. Every quota that is set
 * becomes one Hard `Rule.Quota` the Breaker admits each of the run's steps against, so a
 * reached quota stops a step the same way a denied permission does: the step fails with the
 * quota, its limit and the run's spend as its reason. Unlike an ordinary failure, which
 * skips only its dependents (AMPR-450), a failure once a quota is reached stops the walk:
 * the steps after it in that plan are skipped, and the run ends `Partial` if an earlier
 * step succeeded, `Failed` otherwise. A quota on one seat ([seats]) is the exception: it
 * stops that seat's steps and no others.
 *
 * **Checked before a step, never during one.** The Breaker reads the run's spend as each
 * step is admitted. A step admitted under its limit runs to the end, so a run can finish
 * over a quota by whatever its last admitted step spent; what a quota guarantees is that no
 * step *starts* once the limit is reached. A step at exactly the limit does not start.
 *
 * A step that loops over its seat's tools ([StepLoop.Bounded], AMPR-556) is checked inside
 * itself too: before each model turn after its first and before each tool call. So it can pass
 * a quota by one turn or one call rather than by the whole step, and a quota reached part-way
 * fails the step there.
 *
 * **It stops steps, not the loop.** Once a run-wide quota is reached no further step runs,
 * but the calls around the steps can still be made: the cycle's goal question and LEARN,
 * where the policy has them, and one PLAN call for each cycle left under
 * [RunPolicy.cycles], whose first step then fails on the quota. A run can pass its [tokens]
 * or [usd] by what those calls spend.
 *
 * **Read from the record.** Spend is never a counter the run keeps beside its events: every
 * quota is read from the events persisted under the run id, so a quota and the trace cannot
 * disagree. A step the Breaker could not read the record for fails closed. Tokens and USD
 * are added up by the fold behind [RunResult.usage] (`RunUsage.of`), which counts every
 * model call and every decision call once.
 *
 * @property tokens The most tokens the run may spend across every call filed under it, from
 *   PERCEIVE on: the sum of `inputTokens + outputTokens`. A call whose transport reported no
 *   counts adds nothing, so this caps only what was reported. A decision call counts too
 *   (AMPR-544), whether a decision endpoint or a model answered it. So does a coding harness's
 *   turn, by the tokens the harness reported for it (AMPR-562). A step on a harness that
 *   reports none is refused while this or that seat's [SeatQuota.tokens] is set, as that
 *   step's ordinary failure, unless its `HarnessPolicy.allowUnreportedSpend` says otherwise.
 * @property wallClock How long the run may go on: from its first persisted event to now,
 *   both read off the seat's door clock — the clock that stamps `recorded_at` — so a test
 *   that pins time pins this too.
 * @property steps The most plan steps the run may execute across all of its cycles: the
 *   run's `PlanStepCompleted` events. A step the Breaker stopped is on the record as a
 *   completed, failed step, and counts.
 * @property usd The most US dollars the run may spend (AMPR-544), over the same calls as
 *   [tokens]: the sum of the cost on each one's record, which for a model call is what its
 *   transport reported or, failing that, Ampere's bundled price for the model. A call with
 *   no cost on its record adds nothing, however many tokens it used, so a run that may make
 *   one wants a [tokens] quota beside this one. A harness that reports no cost is such a call,
 *   and is not refused on this quota's account.
 * @property seats Ceilings on single seats' spend (AMPR-544), at most one per role. Each is
 *   checked beside the run-wide quotas, before that seat's own steps only. `RunHost.open`
 *   refuses one for a role the roster does not have.
 */
@AmpereStableApi
data class RunQuotas(
    val tokens: Long? = null,
    val wallClock: Duration? = null,
    val steps: Int? = null,
    val usd: Double? = null,
    val seats: List<SeatQuota> = emptyList(),
) {

    init {
        require(tokens == null || tokens > 0) { "a token quota allows at least one token; got $tokens" }
        require(wallClock == null || wallClock.isPositive()) {
            "a wall-clock quota allows some time; got $wallClock"
        }
        require(steps == null || steps > 0) { "a step quota allows at least one step; got $steps" }
        requireUsd(usd)
        val repeated = seats.groupingBy { it.role }.eachCount().filterValues { it > 1 }.keys
        require(repeated.isEmpty()) {
            "a seat has one quota, holding its tokens and its USD; repeated: ${repeated.joinToString { it.value }}"
        }
    }

    /**
     * The run-wide quotas as the Breaker's rules: one Hard `Rule.Quota` per quota set, in the
     * order tokens, time, steps, USD. Empty for [None]. [seats] are not among them: each
     * binds one seat's steps, and is that seat's [SeatQuota.asRules].
     */
    internal fun asRules(): List<Pair<Rule, Hardness>> = buildList {
        tokens?.let { add(Rule.Quota.Tokens(it) to Hardness.HARD) }
        wallClock?.let { add(Rule.Quota.Time(it) to Hardness.HARD) }
        steps?.let { add(Rule.Quota.Count(limit = it, of = STEPS) to Hardness.HARD) }
        usd?.let { add(Rule.Quota.Cost(it) to Hardness.HARD) }
    }

    companion object {

        /** No quota. The default: a run capped by its cycles alone. */
        val None: RunQuotas = RunQuotas()

        /**
         * The label a `Rule.Quota.Count` over a run's executed steps carries, and the only
         * one the Breaker can count today.
         */
        const val STEPS: String = "steps"
    }
}

/**
 * The ceilings on what one seat of a hosted run may spend (AMPR-544).
 *
 * Counted over the calls stamped with the seat, whichever phase made them, and checked
 * before each step the seat runs. On the host seat that includes PERCEIVE, PLAN and LEARN:
 * their spend counts, and only the host's steps are stopped by it.
 *
 * Reaching one is that step's ordinary failure, not the run's: the steps that depend on it
 * are skipped, other seats' steps go on, and each later step of the same seat fails in turn.
 * The step carries `Quota.Tokens:<role>` or `Quota.Cost:<role>` as its tripped rule.
 *
 * A list entry rather than a map value because Swift cannot build a map keyed by [RoleId].
 *
 * @property role The seat, by the role it fills.
 * @property tokens The most tokens its calls may spend, counted as [RunQuotas.tokens] is.
 * @property usd The most US dollars its calls may spend, counted as [RunQuotas.usd] is.
 */
@AmpereStableApi
data class SeatQuota(
    val role: RoleId,
    val tokens: Long? = null,
    val usd: Double? = null,
) {

    init {
        require(tokens == null || tokens > 0) {
            "a token quota allows at least one token; got $tokens for seat '${role.value}'"
        }
        requireUsd(usd)
    }

    /** The seat's quotas as Hard rules naming it, tokens first. Empty when neither is set. */
    internal fun asRules(): List<Pair<Rule, Hardness>> = buildList {
        tokens?.let { add(Rule.Quota.Tokens(limit = it, seat = role.value) to Hardness.HARD) }
        usd?.let { add(Rule.Quota.Cost(limitUsd = it, seat = role.value) to Hardness.HARD) }
    }
}

/** NaN and infinity are refused with the rest: neither is a ceiling anything can reach. */
private fun requireUsd(usd: Double?) {
    require(usd == null || (usd > 0.0 && usd.isFinite())) { "a USD quota allows some spend; got $usd" }
}
