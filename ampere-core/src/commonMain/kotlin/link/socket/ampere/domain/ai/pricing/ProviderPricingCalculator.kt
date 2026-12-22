package link.socket.ampere.domain.ai.pricing

/**
 * Prices a call's tokens from a model's published rates.
 *
 * `inputTokens` includes the cache counts, as
 * [TokenUsage][link.socket.ampere.api.model.TokenUsage] defines them, so the
 * tier is chosen on the whole prompt and the cached parts are taken out of it
 * before the rest is charged at the full input rate. A cached part whose rate
 * the tier does not know is charged at the full input rate too.
 */
internal object ProviderPricingCalculator {
    suspend fun estimateUsd(
        providerId: String,
        modelId: String,
        inputTokens: Int?,
        outputTokens: Int?,
        cacheReadInputTokens: Int? = null,
        cacheWriteInputTokens: Int? = null,
    ): Double? {
        val pricing = BundledProviderPricingCatalog.find(
            providerId = providerId,
            modelId = modelId,
        )

        return estimateUsd(
            pricing = pricing,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            cacheReadInputTokens = cacheReadInputTokens,
            cacheWriteInputTokens = cacheWriteInputTokens,
        )
    }

    fun estimateUsd(
        pricing: ProviderModelPricing?,
        inputTokens: Int?,
        outputTokens: Int?,
        cacheReadInputTokens: Int? = null,
        cacheWriteInputTokens: Int? = null,
    ): Double? {
        if (inputTokens == null || outputTokens == null) return null
        if (inputTokens < 0 || outputTokens < 0) return null
        val cacheRead = cacheReadInputTokens ?: 0
        val cacheWrite = cacheWriteInputTokens ?: 0
        if (cacheRead < 0 || cacheWrite < 0) return null

        val tier = pricing?.tiers?.firstOrNull { candidate ->
            candidate.maxInputTokens == null || inputTokens <= candidate.maxInputTokens
        } ?: return null

        val inputRate = tier.inputUsdPerMillionTokens
        val uncached = (inputTokens - cacheRead - cacheWrite).coerceAtLeast(0)

        return inputRate.costFor(uncached) +
            (tier.cacheReadUsdPerMillionTokens ?: inputRate).costFor(cacheRead) +
            (tier.cacheWriteUsdPerMillionTokens ?: inputRate).costFor(cacheWrite) +
            tier.outputUsdPerMillionTokens.costFor(outputTokens)
    }

    private fun Double.costFor(tokens: Int): Double = this * tokens.toDouble() / ONE_MILLION_TOKENS

    private const val ONE_MILLION_TOKENS = 1_000_000.0
}
