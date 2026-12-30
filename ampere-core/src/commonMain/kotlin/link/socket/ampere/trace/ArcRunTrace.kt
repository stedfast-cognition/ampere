package link.socket.ampere.trace

import kotlinx.datetime.Instant
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import link.socket.ampere.agents.domain.RunId
import link.socket.ampere.agents.environment.EnvironmentFileOperation
import link.socket.ampere.domain.arc.CompletionRecord

/** The identity of one Arc execution. Alias of [RunId] (see AMPR-240) — same value, trace-package name. */
typealias ArcRunId = RunId

/** The Arc *configuration* identity (e.g. `"startup-saas"`) — distinct from a run instance. */
typealias ArcId = String

/**
 * The projection of one [ReplayWindow] — in v1 always an Arc run, so [runId] identifies it.
 *
 * @property completion What a run that did not close its loop — cancelled, or failed — left in
 *   place of a `Knowledge` entry: its persisted completion manifest (AMPR-359). `null` for a run
 *   that completed, and for one whose manifest was never written.
 * @property undecodedEventCount How many stored event rows in this window this build could not
 *   decode and therefore dropped (AMPR-363). The projection stays tolerant — an unknown `Event`
 *   discriminator must not fail a whole run's trace — but it no longer drops *silently*: a
 *   non-zero count is how a reader knows the trace it is holding is shorter than the run was.
 *   Zero for a window this build read completely.
 * @property usage What the run cost, in total and per agent, phase and model: the same fold a
 *   hosted run reports on its result (AMPR-543). It leaves out what an undecoded row spent, so
 *   read it beside [undecodedEventCount]. Null, and not encoded, only on a trace stored before
 *   the field existed.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ArcRunTrace(
    val runId: ArcRunId,
    val arcId: ArcId,
    val startedAt: Instant,
    val endedAt: Instant? = null,
    val phases: List<PropelPhase> = emptyList(),
    val completion: CompletionRecord? = null,
    val undecodedEventCount: Int = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val usage: RunUsage? = null,
) {
    /** The window this trace covers. Derived from [runId]; not part of the serialized form. */
    val window: ReplayWindow get() = ReplayWindow.ArcRun(runId)
}

@Serializable
data class PropelPhase(
    val name: String,
    val startedAt: Instant,
    val endedAt: Instant? = null,
    val events: List<TraceEvent> = emptyList(),
    val modelInvocations: List<ModelInvocationTrace> = emptyList(),
    val memoryWrites: List<MemoryWriteTrace> = emptyList(),
    val toolCalls: List<ToolCallTrace> = emptyList(),
    val wattCost: WattCost = WattCost(),
)

@Serializable
data class TraceEvent(
    val eventId: String,
    val eventType: String,
    val timestamp: Instant,
    val sourceId: String,
    val summary: String,
    val payload: String? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ModelInvocationTrace(
    val eventId: String,
    val agentId: String,
    val phaseName: String,
    val providerId: String,
    val modelId: String,
    val startedAt: Instant,
    val endedAt: Instant? = null,
    val routingReason: String? = null,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val estimatedUsd: Double? = null,
    val latencyMs: Long? = null,
    val success: Boolean? = null,
    val errorType: String? = null,
    val wattCost: WattCost = WattCost(),
    /**
     * The route the call travelled when that was not its maker's own endpoint — a
     * gateway such as `openrouter` (AMPR-436); [providerId] is the maker. Null means
     * direct or not stated, and is not encoded, so a direct call's row is unchanged.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val via: String? = null,
    /**
     * The part of [inputTokens] read from the provider's prompt cache (AMPR-543). Null means
     * the provider reported no count, and is not encoded, so such a row is unchanged.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val cacheReadInputTokens: Int? = null,
    /** The part of [inputTokens] written to the provider's prompt cache; null as above. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val cacheWriteInputTokens: Int? = null,
    /** The hosted run's seat that made the call (AMPR-543). Null, and not encoded, for none. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val seat: String? = null,
    /**
     * The coding harness whose whole turn this is (AMPR-562); [providerId] and [modelId] are then
     * the harness's own id when it named no model. Null, and not encoded, for the agent's own call.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val executorId: String? = null,
    /** The [ToolCallTrace.invocationId] the harness turn ran under. Null, and not encoded, as above. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val invocationId: String? = null,
)

@Serializable
data class MemoryWriteTrace(
    val id: String,
    val phaseName: String,
    val timestamp: Instant,
    val memoryType: String,
    val sourceId: String? = null,
    val taskType: String? = null,
    val tags: List<String> = emptyList(),
    val approach: String? = null,
    val learnings: String? = null,
)

/**
 * One tool call: a `ToolExecutionStarted` joined to its `ToolExecutionCompleted` by
 * [invocationId], or a start alone while the call is in flight.
 *
 * @property progress What the call was doing in between, in order: one entry per
 *   `ToolExecutionProgress` under the same [invocationId] (AMPR-495) — for a coding harness,
 *   its plan, each file it wrote and each other tool it ran. Empty for a call whose executor
 *   reported nothing between the pair, and then not encoded, so a trace stored before the
 *   field existed decodes and re-encodes unchanged.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ToolCallTrace(
    val invocationId: String,
    val phaseName: String,
    val toolId: String,
    val toolName: String,
    val startedAt: Instant,
    val endedAt: Instant? = null,
    val durationMs: Long? = null,
    val success: Boolean? = null,
    val errorMessage: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val progress: List<ToolCallProgress> = emptyList(),
)

/**
 * One `ToolExecutionProgress` inside a [ToolCallTrace]: the status [kind] the executor
 * reported, what it said, and — for a `Writing` — the path and the operation.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ToolCallProgress(
    val kind: String,
    val detail: String,
    val timestamp: Instant,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val filePath: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val operation: EnvironmentFileOperation? = null,
)

/**
 * What one call, or one phase's calls, cost.
 *
 * @property cacheReadInputTokens The part of [inputTokens] read from a provider's prompt cache,
 *   never added on top of it (AMPR-543). [watts] does not discount it. Not encoded while zero,
 *   so a cost with no cached tokens is stored as it was before the field existed.
 * @property cacheWriteInputTokens The part of [inputTokens] written to a prompt cache; the same.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class WattCost(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val estimatedUsd: Double? = null,
    val watts: Double = 0.0,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val cacheReadInputTokens: Int = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val cacheWriteInputTokens: Int = 0,
) {
    fun plus(other: WattCost): WattCost {
        return WattCost(
            inputTokens = inputTokens + other.inputTokens,
            outputTokens = outputTokens + other.outputTokens,
            estimatedUsd = estimatedUsd.plusNullable(other.estimatedUsd),
            watts = watts + other.watts,
            cacheReadInputTokens = cacheReadInputTokens + other.cacheReadInputTokens,
            cacheWriteInputTokens = cacheWriteInputTokens + other.cacheWriteInputTokens,
        )
    }
}

internal fun Double?.plusNullable(other: Double?): Double? = when {
    this == null -> other
    other == null -> this
    else -> this + other
}
