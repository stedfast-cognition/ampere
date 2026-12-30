package link.socket.ampere.eval.run

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import link.socket.ampere.trace.CallUsage
import link.socket.ampere.trace.ModelUsage
import link.socket.ampere.trace.RunUsage

/** AMPR-555 task 2. */
class UsageBudgetTest {

    private val usage = usageOf(
        CallUsage(
            modelCalls = 2,
            inputTokens = 900,
            outputTokens = 100,
            cacheReadInputTokens = 500,
            estimatedUsd = 0.5,
        ),
    )

    @Test
    fun `a run at its limits is within budget`() {
        val reading = UsageBudget(maxUsd = 0.5, maxTokens = 1_000, maxWallClock = 3.seconds).measure(usage)
        assertTrue(reading.passed)
        assertEquals(1.0, reading.score)
        assertEquals(emptyMap(), reading.detail)
    }

    @Test
    fun `every broken limit fails the reading and is named`() {
        val reading = UsageBudget(maxUsd = 0.4, maxTokens = 999, maxWallClock = 2.seconds).measure(usage)
        assertEquals(false, reading.passed)
        assertEquals(0.0, reading.score)
        assertEquals(setOf("usd", "tokens", "wallClock"), reading.detail.keys)
    }

    @Test
    fun `an unset limit is not read`() {
        assertTrue(UsageBudget(maxTokens = 1_000).measure(usage).passed)
    }

    @Test
    fun `usage nobody could read is not within budget`() {
        assertEquals(mapOf("usage" to "unknown"), UsageBudget(maxTokens = 1_000).measure(null).detail)
    }

    @Test
    fun `an unpriced call fails a USD limit and only that one`() {
        val partly = usageOf(CallUsage(modelCalls = 1, estimatedUsd = 0.1), CallUsage(modelCalls = 1))
        assertEquals(setOf("usd"), UsageBudget(maxUsd = 1.0).measure(partly).detail.keys)
        assertTrue(UsageBudget(maxTokens = 1_000).measure(partly).passed)
    }

    @Test
    fun `a run that called nothing cost nothing`() {
        assertTrue(UsageBudget(maxUsd = 0.0).measure(RunUsage()).passed)
    }

    @Test
    fun `a budget with no limit is refused`() {
        assertFailsWith<IllegalArgumentException> { UsageBudget() }
    }

    private fun usageOf(vararg models: CallUsage) = RunUsage(
        total = models.reduce(CallUsage::plus),
        byModel = models.mapIndexed { index, usage -> ModelUsage("maker", "model-$index", usage) },
        wallClockMs = 3_000,
    )
}
