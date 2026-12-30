package link.socket.ampere.agents.execution.executor.acp

import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import link.socket.ampere.agents.domain.status.ExecutionStatus
import link.socket.ampere.agents.environment.EnvironmentFileOperation
import link.socket.ampere.agents.execution.executor.ExecutorId

/**
 * Bookkeeping for one prompt turn (AMPR-492): turns the agent's `session/update`
 * notifications into non-terminal [ExecutionStatus]es and keeps what the agent reported
 * doing, for the outcome.
 *
 * A `plan` update becomes a `Planning` status. A tool call that edits, deletes or moves
 * files, or that carries a diff, becomes one `Writing` status per path not seen before.
 * Any other new tool call becomes an `Analyzing` status with its title. Message chunks
 * produce no status; the ones after the last tool call are the [finalMessage].
 *
 * The paths recorded here are what the agent *said* it touched. They are the fallback for
 * the outcome's changed files when the workspace cannot be observed, and the source of each
 * file's operation when it can. They are not the fence: an unreported write is caught by the
 * post-turn audit.
 */
class HarnessTurn(
    private val executorId: ExecutorId,
    private val fence: HarnessFence,
    private val now: () -> Instant = { Clock.System.now() },
) {

    private class CallState(var kind: String?, var title: String?)

    /** What the agent has said since its latest tool call. */
    private val sinceLastCall = StringBuilder()

    /** The latest non-blank text the agent said before a tool call. */
    private var beforeLastCall = ""
    private val calls = mutableMapOf<String, CallState>()
    private val edited = linkedMapOf<String, EnvironmentFileOperation>()
    private val served = linkedSetOf<String>()
    private val recorded = mutableListOf<Refusal>()

    /** The turn's `token_usage` updates added up, one per model call; null until one arrives. */
    private var streamedSpend: TokenSpend? = null
    private val streamedModels = mutableSetOf<String?>()
    private var responseSpend: TokenSpend? = null

    /** What a refused permission request was refused for, so the outcome can say which error it is. */
    enum class RefusalKind {
        /** A path outside the workspace or the spark's file access scope. */
        PATH,

        /** A shell command the harness policy denies. */
        SHELL,

        /** No answer the client accepts was offered, such as no `allow_once`. */
        PROTOCOL,
    }

    /** One refused permission request: why, and of which kind. */
    data class Refusal(val reason: String, val kind: RefusalKind)

    /**
     * The message the agent closed the turn with, trimmed: what it said after its last tool
     * call, or, when it said nothing after it, the last thing it said before it (AMPR-541).
     * The commentary between earlier calls is dropped, because later steps are shown only so
     * much of a result and it would crowd the summary out.
     */
    val finalMessage: String
        get() = sinceLastCall.toString().trim().ifEmpty { beforeLastCall }

    /** Paths the agent reported editing (workspace-relative when inside it), with the operation. */
    val reportedEdits: Map<String, EnvironmentFileOperation>
        get() = edited

    /** Paths written on the agent's behalf through `fs/write_text_file`, workspace-relative. */
    val servedWrites: Set<String>
        get() = served

    /** The permission requests this turn refused, each with its reason. */
    val refusedRequests: List<String>
        get() = refusals.map { it.reason }

    /** The permission requests this turn refused, each with its reason and kind. */
    val refusals: List<Refusal>
        get() = recorded

    /**
     * The tokens the turn spent, or null when the agent reported none (AMPR-562). A turn that
     * streamed `token_usage` is counted from those updates and otherwise from the response:
     * both describe the same calls, so they are never added.
     */
    val spend: TokenSpend?
        get() = streamedSpend ?: responseSpend

    /** The one model every counted call named, or null when none did or they differ. */
    val model: String?
        get() = streamedModels.singleOrNull()

    /** The latest cumulative cost of the whole session in US dollars, or null when none was reported. */
    var sessionCostUsd: Double? = null
        private set

    /** What the prompt's response says the turn spent. */
    fun recordResult(result: PromptResult) {
        responseSpend = result.reportedUsage?.spend()
    }

    /** The operation the agent reported for [relativePath], or null when it reported none. */
    fun operationFor(relativePath: String): EnvironmentFileOperation? = edited[relativePath]

    fun recordServedWrite(relativePath: String, operation: EnvironmentFileOperation) {
        served += relativePath
        if (relativePath !in edited) edited[relativePath] = operation
    }

    fun recordRefusal(reason: String, kind: RefusalKind) {
        recorded += Refusal(reason, kind)
    }

    /** The statuses [update] produces, in order; often none. */
    fun collect(update: SessionUpdate): List<ExecutionStatus> = when (update) {
        is SessionUpdate.AgentMessageChunk -> {
            update.content.text?.let { sinceLastCall.append(it) }
            emptyList()
        }
        is SessionUpdate.Plan -> listOf(
            ExecutionStatus.Planning(
                executorId = executorId,
                timestamp = now(),
                strategy = update.entries.joinToString("; ") { entry ->
                    listOfNotNull(entry.status?.let { "[$it]" }, entry.content).joinToString(" ")
                }.ifBlank { "plan" },
            ),
        )
        is SessionUpdate.ToolCall -> {
            endMessage()
            val state = CallState(kind = update.kind, title = update.title)
            calls[update.toolCallId] = state
            statusesFor(state, update.locations, update.content, isNew = true)
        }
        is SessionUpdate.ToolCallUpdate -> {
            // Progress on a call already seen may arrive while the agent is talking, so only an
            // update that is the first word of its call ends the message before it.
            val state = calls.getOrPut(update.toolCallId) {
                endMessage()
                CallState(kind = null, title = null)
            }
            update.kind?.let { state.kind = it }
            update.title?.let { state.title = it }
            statusesFor(state, update.locations.orEmpty(), update.content.orEmpty(), isNew = false)
        }
        is SessionUpdate.TokenUsage -> {
            update.usage.spend()?.let { spent ->
                streamedSpend = streamedSpend?.plus(spent) ?: spent
                streamedModels += update.model?.takeIf { it.isNotBlank() }
            }
            emptyList()
        }
        is SessionUpdate.UsageUpdate -> {
            update.cost?.takeIf { it.currency.equals(USD, ignoreCase = true) && it.amount.isFinite() }
                ?.let { sessionCostUsd = it.amount }
            emptyList()
        }
        is SessionUpdate.Other -> emptyList()
    }

    /** A tool call begins: what was said up to it is no longer the closing message. */
    private fun endMessage() {
        val said = sinceLastCall.toString().trim()
        if (said.isNotEmpty()) beforeLastCall = said
        sinceLastCall.clear()
    }

    private fun statusesFor(
        state: CallState,
        locations: List<ToolCallLocation>,
        content: List<ToolCallContent>,
        isNew: Boolean,
    ): List<ExecutionStatus> {
        val kind = state.kind
        val writing = kind != null && kind in ToolKind.WRITING
        val fromDiffs = content
            .filter { it.type == ToolCallContent.DIFF }
            .mapNotNull { diff ->
                diff.path?.let { path ->
                    val operation =
                        if (diff.oldText == null) EnvironmentFileOperation.CREATE else EnvironmentFileOperation.MODIFY
                    path to operation
                }
            }
        val fromLocations = if (writing) locations.map { it.path to operationOf(kind) } else emptyList()

        val statuses = mutableListOf<ExecutionStatus>()
        for ((path, operation) in fromDiffs + fromLocations) {
            val relative = fence.relativize(path) ?: path
            if (relative in edited) continue
            edited[relative] = operation
            statuses += ExecutionStatus.Writing(
                executorId = executorId,
                timestamp = now(),
                filePath = relative,
                operation = operation,
            )
        }
        if (statuses.isEmpty() && isNew) {
            statuses += ExecutionStatus.Analyzing(
                executorId = executorId,
                timestamp = now(),
                description = state.title ?: state.kind ?: "tool call",
            )
        }
        return statuses
    }

    private fun operationOf(kind: String?): EnvironmentFileOperation = when (kind) {
        ToolKind.DELETE -> EnvironmentFileOperation.DELETE
        ToolKind.MOVE -> EnvironmentFileOperation.RENAME
        else -> EnvironmentFileOperation.MODIFY
    }

    private companion object {
        const val USD = "USD"
    }
}
