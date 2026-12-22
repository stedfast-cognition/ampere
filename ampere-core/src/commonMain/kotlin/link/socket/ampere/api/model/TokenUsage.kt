package link.socket.ampere.api.model

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/**
 * Per-call token accounting emitted through telemetry events.
 *
 * Values are nullable because custom or mocked providers may not expose
 * usage metadata for every invocation.
 *
 * ## Cached input
 *
 * [inputTokens] is every input token of the call, **including** the two cache
 * counts (AMPR-521). They say how many of those tokens were billed at a cached
 * rate; they are never added on top. That is how OpenAI-shaped responses
 * (`prompt_tokens`) report it. Anthropic's native API does not: its
 * `input_tokens` leaves out `cache_read_input_tokens` and
 * `cache_creation_input_tokens`, so a transport reading that shape has to add
 * both to its `input_tokens` before filling this in.
 *
 * A null cache count means the provider did not report one, which is not the
 * same as zero. Neither is encoded while null, so a call with no cache counts
 * is stored exactly as it was before the fields existed.
 *
 * @property inputTokens All input tokens, cached or not.
 * @property outputTokens All output tokens.
 * @property estimatedCost The call's cost in US dollars.
 * @property cacheReadInputTokens The part of [inputTokens] read from the
 *   provider's prompt cache.
 * @property cacheWriteInputTokens The part of [inputTokens] written to the
 *   provider's prompt cache.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class TokenUsage(
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val estimatedCost: Double? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val cacheReadInputTokens: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val cacheWriteInputTokens: Int? = null,
)
