package link.socket.ampere.llm

import com.aallam.openai.api.exception.OpenAIAPIException
import kotlinx.serialization.Serializable
import link.socket.ampere.api.AmpereStableApi

/**
 * A model call the transport refused, as data (AMPR-520): the call was answered, and the
 * answer was no.
 *
 * Carried on a refused step's outcome, on the plan a refused PLAN left, on a hosted run's
 * result and on the call's `ProviderCallCompletedEvent`, so a consumer knows why the work
 * stopped without reading an error's words. The provider's message is deliberately not
 * here: it is free text that can quote a request or a key, and it stays on the error that
 * already carries it.
 *
 * @property retryCanHelp Whether another call — this one again, or the run's next — may be
 *   accepted. False means the next call will be refused for the same reason: the account is
 *   out of credit, the credentials are not valid. That is what ends a hosted run; a refusal
 *   a retry can help is an ordinary failure with its reason typed.
 * @property code The transport's own code, unread by Ampere: `insufficient_credit`,
 *   `rate_limit_exceeded`. Null when it gave none.
 * @property status The HTTP status, or null for a transport that has none.
 */
@AmpereStableApi
@Serializable
data class UpstreamRefusal(
    val retryCanHelp: Boolean,
    val code: String? = null,
    val status: Int? = null,
) {

    /** The refusal in a few words, for a summary a person reads. */
    internal fun describe(): String =
        listOfNotNull(status?.let { "HTTP $it" }, code).joinToString(" ").ifEmpty { "no code given" }
}

/**
 * What an [UpstreamLlmClient] throws to say the call was refused, and whether another could
 * succeed (AMPR-520).
 *
 * Only the transport knows what its backend's answer means, so a consumer's proxy states it
 * here; any other exception it throws is a failed call with no refusal on it, as before.
 * Open, so a transport can keep an exception type of its own by extending this one. A
 * refusal wrapped in another exception is still found through its `cause`.
 *
 * ```kotlin
 * if (response.status == 402) {
 *     throw UpstreamRefusedException(
 *         refusal = UpstreamRefusal(retryCanHelp = false, code = body.code, status = 402),
 *         message = body.message,
 *     )
 * }
 * ```
 *
 * The transports Ampere ships need no wrapping: `OpenRouterUpstreamLlmClient` and
 * `AnthropicMessagesUpstreamLlmClient` throw this, and the API exceptions of the
 * openai-client behind [BundledUpstreamLlmClient]'s other routes are read by status.
 */
@AmpereStableApi
open class UpstreamRefusedException(
    val refusal: UpstreamRefusal,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * The refusal this failure of a model call states, or null when it is some other failure — a
 * timeout, a server error, an answer that could not be parsed.
 */
internal fun Throwable.upstreamRefusal(): UpstreamRefusal? =
    generateSequence(this) { it.cause }
        .take(MAX_CAUSE_DEPTH)
        .firstNotNullOfOrNull { failure ->
            when (failure) {
                is UpstreamRefusedException -> failure.refusal
                is OpenAIAPIException -> refusalForStatus(
                    status = failure.statusCode,
                    // Some compatible endpoints name the error in `type` and give no `code`.
                    code = failure.error.detail?.let { it.code ?: it.type },
                )
                else -> null
            }
        }

/**
 * What a provider's HTTP [status] and [code] say as a refusal, or null when the status is
 * not one.
 *
 * Only a status that speaks for the account rules out the next call: bad credentials (401),
 * no credit (402), and the 429 OpenAI answers when a quota is spent rather than a rate
 * exceeded. A 403 is a refusal of this request — a gateway answers it for flagged input — so
 * another call may pass. A 400 or a 404 is a fault in the request, not a refusal of it.
 */
internal fun refusalForStatus(status: Int, code: String?): UpstreamRefusal? = when (status) {
    401, 402 -> UpstreamRefusal(retryCanHelp = false, code = code, status = status)
    403 -> UpstreamRefusal(retryCanHelp = true, code = code, status = status)
    429 -> UpstreamRefusal(retryCanHelp = code != SPENT_QUOTA_CODE, code = code, status = status)
    else -> null
}

private const val SPENT_QUOTA_CODE = "insufficient_quota"

/** Enough for any real wrapping, and an end for a cause chain that loops. */
private const val MAX_CAUSE_DEPTH = 8
