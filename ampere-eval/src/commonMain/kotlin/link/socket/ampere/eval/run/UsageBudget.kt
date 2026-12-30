package link.socket.ampere.eval.run

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import link.socket.ampere.eval.meter.Reading
import link.socket.ampere.trace.CallUsage
import link.socket.ampere.trace.RunUsage

/**
 * What one run may cost, as a [Reading] (AMPR-555).
 *
 * A `Meter` reads an eval `Trace`, which holds no cost; this reads a run's [RunUsage] and answers
 * in the same terms, so a run over budget fails as a run off its golden trace does.
 *
 * A limit the usage cannot answer fails: usage that could not be read, or a USD limit over a call
 * nothing priced. A cost nobody knows is not a cost within budget.
 *
 * @property maxUsd The most the run's calls may cost.
 * @property maxTokens The most input and output tokens together, cached input included.
 * @property maxWallClock The longest the run may take, from its first event to its last.
 */
data class UsageBudget(
    val maxUsd: Double? = null,
    val maxTokens: Long? = null,
    val maxWallClock: Duration? = null,
) {
    init {
        require(maxUsd != null || maxTokens != null || maxWallClock != null) { "A budget limits something" }
        require(maxUsd == null || maxUsd >= 0.0) { "maxUsd is not negative; got $maxUsd" }
        require(maxTokens == null || maxTokens >= 0) { "maxTokens is not negative; got $maxTokens" }
        require(maxWallClock == null || !maxWallClock.isNegative()) {
            "maxWallClock is not negative; got $maxWallClock"
        }
    }

    /**
     * [usage] against every limit set. Scores 1 within all of them and 0 otherwise, and the
     * detail names each limit that was broken.
     */
    fun measure(usage: RunUsage?): Reading {
        val broken = if (usage == null) mapOf("usage" to "unknown") else limitsBrokenBy(usage)
        return Reading(
            score = if (broken.isEmpty()) 1.0 else 0.0,
            passed = broken.isEmpty(),
            meterId = METER_ID,
            detail = broken,
        )
    }

    private fun limitsBrokenBy(usage: RunUsage): Map<String, String> = buildMap {
        maxUsd?.let { limit ->
            val spent = usage.total.estimatedUsd ?: 0.0
            when {
                spent > limit -> put("usd", "$spent over $limit")
                usage.hasUnpricedCalls -> put("usd", "unknown: a model call has no price")
            }
        }
        maxTokens?.let { limit ->
            val spent = usage.total.tokens
            if (spent > limit) put("tokens", "$spent over $limit")
        }
        maxWallClock?.let { limit ->
            val taken = usage.wallClockMs.milliseconds
            if (taken > limit) put("wallClock", "$taken over $limit")
        }
    }

    companion object {
        const val METER_ID: String = "usage-budget"
    }
}

/** Input and output together. The cache counts are part of the input and are not added again. */
internal val CallUsage.tokens: Long
    get() = inputTokens + outputTokens

/** Whether a model this run called has no USD at all, which makes the run's total a floor. */
internal val RunUsage.hasUnpricedCalls: Boolean
    get() = byModel.any { it.usage.modelCalls > 0 && it.usage.estimatedUsd == null }
