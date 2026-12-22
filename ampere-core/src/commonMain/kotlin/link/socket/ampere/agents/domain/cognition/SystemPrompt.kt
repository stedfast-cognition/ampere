package link.socket.ampere.agents.domain.cognition

import link.socket.ampere.api.AmpereStableApi

/**
 * A system prompt that says where the part of it that lasts the run ends (AMPR-525).
 *
 * A provider caches a prompt only up to the first byte that differs from an earlier one, and
 * some cache only at a breakpoint the request names. [SparkStack] knows where that is while it
 * renders; this carries it to the transport, which would otherwise have to find it by matching
 * the stack's headings.
 *
 * [text] is the prompt, and the boundary is a hint about it: a reader that ignores the boundary
 * and sends [text] sends the whole prompt. The separator between the two parts belongs to one of
 * them, so nothing has to be put between them and neither may be trimmed on its own.
 *
 * @property stable The text expected to be the same bytes on the agent's next call. Empty when
 *   whoever built the prompt had nothing to promise, which is no boundary at all: there is
 *   nothing to cache ahead of [changing].
 * @property changing Everything behind it: what was recalled, the phase's and the task's own
 *   text, and the call site's system message. Empty when there is none.
 */
@AmpereStableApi
data class SystemPrompt(
    val stable: String,
    val changing: String,
) {
    /** The whole prompt: [stable] then [changing], with nothing between them. */
    val text: String get() = stable + changing
}
