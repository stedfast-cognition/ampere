package link.socket.ampere.eval.run

import com.aallam.openai.api.chat.ChatCompletionRequest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import link.socket.ampere.api.model.TokenUsage
import link.socket.ampere.domain.ai.provider.ProviderId
import link.socket.ampere.llm.UpstreamRefusal
import link.socket.ampere.llm.decide.stateDigest

/**
 * One model call of one bench run, and one line of a recording (AMPR-555).
 *
 * It holds the reply and never the request, only [requestDigest]. A recording is committed and
 * public, so the goals it answers are constructed ones.
 *
 * @property seat The role that called.
 * @property index The call's place among its seat's calls in that run, from 0.
 * @property requestDigest [requestDigest] of what was sent.
 * @property reply The reply's text, or null when the reply had none or the call failed.
 * @property finishReason Why the reply ended, as the transport said it. A run words a reply that was
 *   cut off differently from one it could not read, and that wording reaches later prompts.
 * @property modelId The model that answered, which need not be the one asked for.
 * @property estimatedCostUsd What the transport said the call cost. Null when it did not say; a
 *   replay then prices [usage] by the bundled catalogue as it stands, as the live run did.
 * @property error What a failed call said, or null for one that was answered.
 */
@Serializable
data class RecordedRunCall(
    val caseId: String,
    val armId: String,
    val repeat: Int,
    val seat: String,
    val index: Int,
    val requestDigest: String,
    val reply: String? = null,
    val finishReason: String? = null,
    val usage: TokenUsage = TokenUsage(),
    val providerId: ProviderId? = null,
    val modelId: String? = null,
    val estimatedCostUsd: Double? = null,
    val routingReason: String? = null,
    val via: ProviderId? = null,
    val latencyMs: Long = 0,
    val error: String? = null,
    val refusal: UpstreamRefusal? = null,
) {
    /** The run the call was made in. */
    val run: RunKey
        get() = RunKey(caseId = caseId, armId = armId, repeat = repeat)

    companion object {
        private val LineJson = Json { ignoreUnknownKeys = true }

        /** One call per line, each line ended. */
        fun encodeLines(calls: List<RecordedRunCall>): String =
            calls.joinToString(separator = "") { LineJson.encodeToString(serializer(), it) + "\n" }

        /** The inverse of [encodeLines]. Blank lines are skipped. */
        fun decodeLines(text: String): List<RecordedRunCall> = text
            .lineSequence()
            .filter { it.isNotBlank() }
            .map { LineJson.decodeFromString(serializer(), it) }
            .toList()
    }
}

/**
 * The SHA-256 of everything [request] sends: model, messages, output cap, effort, all of it.
 *
 * One thing is masked. The PERCEIVE prompt opens with the time it was built
 * (`PerceptionTextBuilder.timestamp`), which differs on every run and changes nothing asked.
 */
internal fun requestDigest(request: ChatCompletionRequest): String = stateDigest(
    Json.encodeToString(ChatCompletionRequest.serializer(), request).replace(BUILT_AT, "Generated at: <time>"),
)

private val BUILT_AT = Regex("""Generated at: \d{4}-\d{2}-\d{2}T[\d:.]+Z""")
