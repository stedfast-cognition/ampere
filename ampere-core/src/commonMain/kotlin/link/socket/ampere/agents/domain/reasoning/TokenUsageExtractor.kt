package link.socket.ampere.agents.domain.reasoning

import ai.koog.prompt.message.ResponseMetaInfo
import com.aallam.openai.api.core.Usage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import link.socket.ampere.api.model.TokenUsage

/**
 * Maps provider-specific usage metadata into AMPERE's stable [TokenUsage] contract.
 *
 * Cost remains nullable because not every provider reports it. Provider-reported
 * values are preserved here and can be overridden later by bundled pricing when
 * AMPERE has a matching provider/model entry.
 */
internal object TokenUsageExtractor {

    fun fromOpenAiUsage(usage: Usage?): TokenUsage = usage?.let {
        TokenUsage(
            inputTokens = it.promptTokens,
            outputTokens = it.completionTokens,
        )
    } ?: TokenUsage()

    /**
     * The `usage` object of an OpenAI-shaped response, read from the raw
     * envelope (AMPR-521). The openai-client's own [Usage] drops
     * `prompt_tokens_details`, which is where the cache counts are.
     *
     * `prompt_tokens` already includes both cache counts, so nothing is added up.
     */
    fun fromOpenAiUsageObject(usage: JsonObject?): TokenUsage {
        if (usage == null) return TokenUsage()
        val promptDetails = usage["prompt_tokens_details"] as? JsonObject
        return TokenUsage(
            inputTokens = usage.count("prompt_tokens"),
            outputTokens = usage.count("completion_tokens"),
            cacheReadInputTokens = promptDetails?.count("cached_tokens"),
            cacheWriteInputTokens = promptDetails?.count("cache_write_tokens"),
        )
    }

    /**
     * [fromOpenAiUsageObject] over a whole response [envelope], or null when it
     * reports no cache count. Null leaves the caller on the completion's own
     * counts, so a provider without prompt caching is accounted for as before.
     */
    fun cachedUsageFromOpenAiEnvelope(envelope: JsonObject): TokenUsage? =
        fromOpenAiUsageObject(envelope["usage"] as? JsonObject).takeIf {
            it.cacheReadInputTokens != null || it.cacheWriteInputTokens != null
        }

    /**
     * The `usage` object of a reply from Anthropic's Messages API (AMPR-563).
     *
     * Its `input_tokens` leaves out what was read from and written to the prompt
     * cache, so both counts are added to it: [TokenUsage.inputTokens] is all input.
     */
    fun fromAnthropicUsageObject(usage: JsonObject): TokenUsage {
        val cacheRead = usage.count("cache_read_input_tokens")
        val cacheWrite = usage.count("cache_creation_input_tokens")
        return TokenUsage(
            inputTokens = usage.count("input_tokens")?.let { it + (cacheRead ?: 0) + (cacheWrite ?: 0) },
            outputTokens = usage.count("output_tokens"),
            cacheReadInputTokens = cacheRead,
            cacheWriteInputTokens = cacheWrite,
        )
    }

    fun fromResponseMetaInfo(metaInfo: ResponseMetaInfo?): TokenUsage = metaInfo?.let {
        TokenUsage(
            inputTokens = it.inputTokensCount,
            outputTokens = it.outputTokensCount,
            estimatedCost = extractEstimatedCost(it.metadata),
        )
    } ?: TokenUsage()

    private fun JsonObject.count(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }

    private fun extractEstimatedCost(metadata: JsonObject?): Double? {
        if (metadata == null) return null

        val candidateKeys = listOf(
            "estimatedCost",
            "estimated_cost",
            "costUsd",
            "cost_usd",
            "cost",
        )

        for (key in candidateKeys) {
            val value = metadata[key]?.jsonPrimitive?.doubleOrNull
            if (value != null) return value
        }

        return null
    }
}
