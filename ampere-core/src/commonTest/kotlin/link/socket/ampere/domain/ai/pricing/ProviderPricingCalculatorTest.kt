package link.socket.ampere.domain.ai.pricing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ProviderPricingCalculatorTest {

    private val pricing = ProviderModelPricing(
        providerId = "google",
        modelId = "gemini-2.5-pro",
        tiers = listOf(
            TokenPricingTier(
                maxInputTokens = 200_000,
                inputUsdPerMillionTokens = 1.25,
                outputUsdPerMillionTokens = 10.0,
            ),
            TokenPricingTier(
                inputUsdPerMillionTokens = 2.5,
                outputUsdPerMillionTokens = 15.0,
            ),
        ),
    )

    @Test
    fun `calculates cost for known model token counts`() {
        val estimatedCost = ProviderPricingCalculator.estimateUsd(
            pricing = pricing,
            inputTokens = 1_000,
            outputTokens = 500,
        )

        assertEquals(0.00625, assertNotNull(estimatedCost), absoluteTolerance = 0.0000001)
    }

    @Test
    fun `uses higher tier pricing when input crosses threshold`() {
        val estimatedCost = ProviderPricingCalculator.estimateUsd(
            pricing = pricing,
            inputTokens = 250_000,
            outputTokens = 10_000,
        )

        assertEquals(0.775, assertNotNull(estimatedCost), absoluteTolerance = 0.0000001)
    }

    @Test
    fun `unknown model returns no estimate`() {
        val estimatedCost = ProviderPricingCalculator.estimateUsd(
            pricing = null,
            inputTokens = 1_000,
            outputTokens = 500,
        )

        assertNull(estimatedCost)
    }

    private val cachedPricing = ProviderModelPricing(
        providerId = "anthropic",
        modelId = "claude-opus-5-5",
        tiers = listOf(
            TokenPricingTier(
                inputUsdPerMillionTokens = 4.0,
                outputUsdPerMillionTokens = 20.0,
                cacheReadUsdPerMillionTokens = 0.2,
                cacheWriteUsdPerMillionTokens = 5.0,
            ),
        ),
    )

    @Test
    fun `cached input is taken out of the total and priced at its own rates`() {
        val estimatedCost = ProviderPricingCalculator.estimateUsd(
            pricing = cachedPricing,
            inputTokens = 10_000,
            outputTokens = 1_000,
            cacheReadInputTokens = 6_000,
            cacheWriteInputTokens = 3_000,
        )

        // 1000 at $4 + 6000 at $0.20 + 3000 at $5 + 1000 out at $20.
        assertEquals(0.0402, assertNotNull(estimatedCost), absoluteTolerance = 0.0000001)
    }

    @Test
    fun `cached input without a known rate costs the full input rate`() {
        val estimatedCost = ProviderPricingCalculator.estimateUsd(
            pricing = pricing,
            inputTokens = 1_000,
            outputTokens = 500,
            cacheReadInputTokens = 600,
            cacheWriteInputTokens = 300,
        )

        assertEquals(0.00625, assertNotNull(estimatedCost), absoluteTolerance = 0.0000001)
    }

    @Test
    fun `the tier is chosen on the whole input and not on its uncached part`() {
        val estimatedCost = ProviderPricingCalculator.estimateUsd(
            pricing = pricing,
            inputTokens = 250_000,
            outputTokens = 10_000,
            cacheReadInputTokens = 240_000,
        )

        assertEquals(0.775, assertNotNull(estimatedCost), absoluteTolerance = 0.0000001)
    }

    @Test
    fun `a call with no cache counts costs the same whether or not cache rates are known`() {
        val withoutRates = cachedPricing.copy(
            tiers = cachedPricing.tiers.map {
                it.copy(cacheReadUsdPerMillionTokens = null, cacheWriteUsdPerMillionTokens = null)
            },
        )

        assertEquals(
            ProviderPricingCalculator.estimateUsd(withoutRates, inputTokens = 1_247, outputTokens = 892),
            ProviderPricingCalculator.estimateUsd(cachedPricing, inputTokens = 1_247, outputTokens = 892),
        )
    }

    @Test
    fun `a negative cache count returns no estimate`() {
        assertNull(
            ProviderPricingCalculator.estimateUsd(
                pricing = cachedPricing,
                inputTokens = 1_000,
                outputTokens = 500,
                cacheReadInputTokens = -1,
            ),
        )
    }
}
