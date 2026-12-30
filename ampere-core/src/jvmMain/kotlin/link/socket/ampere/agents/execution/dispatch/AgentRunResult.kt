package link.socket.ampere.agents.execution.dispatch

import java.io.IOException
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import link.socket.ampere.api.model.TokenUsage

/**
 * What an agent said about its own run as it finished (AMPR-534).
 *
 * An observation for the operator's record, never evidence: a dispatch is settled by
 * the exit status, the forge and the repository's gates, and nothing here is consulted.
 *
 * @property usage Everything the run spent, subagents and helper models included, so
 *   the token counts and [TokenUsage.estimatedCost] describe the same calls.
 * @property finalMessage The agent's closing message, clipped to [MAX_MESSAGE_CHARS].
 *   Free text the agent wrote: it goes to a file on the supervisor host, never to the
 *   journal, an event or the work source.
 */
data class AgentRunResult(
    val turns: Int? = null,
    val usage: TokenUsage? = null,
    val durationMillis: Long? = null,
    val finalMessage: String? = null,
) {
    companion object {
        const val MAX_MESSAGE_CHARS: Int = 4_000
    }
}

/** Reads one run's [AgentRunResult] back from its output log, in the format its agent writes. */
fun interface AgentRunResultReader {

    /**
     * The result of the run whose output starts at byte [offset] of [log] — a repair
     * run appends to the first run's log — or null when it reported none that can be
     * read. Never throws for what the log holds, or for a log that is not there.
     */
    fun read(log: Path, offset: Long): AgentRunResult?
}

/**
 * Reads the `result` records of Claude Code's `stream-json` output.
 *
 * A run can print more than one: a session woken again after its first answer ends each
 * stretch with its own. Observed on 2.1.358, `total_cost_usd` and `modelUsage` count from
 * the start of the session, while `num_turns` and `duration_ms` cover one stretch. So
 * the spend and the message come from the last record, and turns and duration are summed.
 *
 * `modelUsage` is preferred to the record's own `usage`, which leaves out the calls made
 * by helper models that `total_cost_usd` does include.
 */
object ClaudeCodeResultReader : AgentRunResultReader {

    private val JSON = Json { ignoreUnknownKeys = true }

    override fun read(log: Path, offset: Long): AgentRunResult? {
        var last: JsonObject? = null
        var turns: Long? = null
        var duration: Long? = null
        try {
            Files.newByteChannel(log).use { channel ->
                channel.position(offset)
                // A decoder that replaces malformed bytes: a line cut inside a character
                // is one unreadable line, not an unreadable log.
                Channels.newInputStream(channel).bufferedReader().forEachLine { line ->
                    val record = resultRecord(line) ?: return@forEachLine
                    last = record
                    record.count("num_turns")?.let { turns = (turns ?: 0) + it }
                    record.count("duration_ms")?.let { duration = (duration ?: 0) + it }
                }
            }
        } catch (unreadable: IOException) {
            return null
        }
        val record = last ?: return null
        return AgentRunResult(
            turns = turns?.toCount(),
            usage = usage(record),
            durationMillis = duration,
            finalMessage = (record["result"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?.clip(AgentRunResult.MAX_MESSAGE_CHARS),
        )
    }

    private fun resultRecord(line: String): JsonObject? {
        // Most lines are messages and tool output, some of them megabytes long.
        if ("\"result\"" !in line) return null
        val record = runCatching { JSON.parseToJsonElement(line) }.getOrNull() as? JsonObject
        return record?.takeIf { (it["type"] as? JsonPrimitive)?.contentOrNull == "result" }
    }

    private fun usage(record: JsonObject): TokenUsage? {
        val models = (record["modelUsage"] as? JsonObject)?.values?.filterIsInstance<JsonObject>().orEmpty()
        val counts = if (models.isNotEmpty()) {
            tokens(models, "inputTokens", "outputTokens", "cacheReadInputTokens", "cacheCreationInputTokens")
        } else {
            tokens(
                listOfNotNull(record["usage"] as? JsonObject),
                "input_tokens",
                "output_tokens",
                "cache_read_input_tokens",
                "cache_creation_input_tokens",
            )
        }
        val cost = (record["total_cost_usd"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it >= 0 }
        return counts.copy(estimatedCost = cost).takeIf { it != TokenUsage() }
    }

    /** Both shapes report input without its cached part, and [TokenUsage.inputTokens] is all of it. */
    private fun tokens(
        sources: List<JsonObject>,
        input: String,
        output: String,
        cacheRead: String,
        cacheWrite: String,
    ): TokenUsage {
        fun total(key: String): Long? = sources.mapNotNull { it.count(key) }.takeIf { it.isNotEmpty() }?.sum()
        val read = total(cacheRead)
        val write = total(cacheWrite)
        return TokenUsage(
            inputTokens = total(input)?.let { it + (read ?: 0) + (write ?: 0) }?.toCount(),
            outputTokens = total(output)?.toCount(),
            cacheReadInputTokens = read?.toCount(),
            cacheWriteInputTokens = write?.toCount(),
        )
    }

    private fun JsonObject.count(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }

    private fun Long.toCount(): Int = coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /** The first [limit] characters, less one when that would cut a surrogate pair in half. */
    private fun String.clip(limit: Int): String = when {
        length <= limit -> this
        this[limit - 1].isHighSurrogate() -> take(limit - 1)
        else -> take(limit)
    }
}
