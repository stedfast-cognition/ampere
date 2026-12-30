package link.socket.ampere.trace

import kotlinx.serialization.Serializable
import link.socket.ampere.agents.definition.AgentId
import link.socket.ampere.agents.domain.cognition.sparks.CognitivePhase
import link.socket.ampere.agents.domain.event.CognitiveEvent
import link.socket.ampere.agents.domain.event.ProviderCallCompletedEvent
import link.socket.ampere.agents.domain.reasoning.ConfidenceSource
import link.socket.ampere.agents.events.StoredEvent
import link.socket.ampere.api.AmpereStableApi
import link.socket.ampere.api.model.TokenUsage
import link.socket.ampere.domain.ai.provider.ProviderId

/**
 * What one run cost: its model calls, tokens, USD and time, in total and broken down by
 * agent, phase and model (AMPR-543).
 *
 * Folded from the run's recorded events by [of], and by nothing else: `RunResult.usage`,
 * `HostedRun.usage` and [ArcRunTrace.usage] are the same function over the same rows. Each
 * breakdown covers every call once, so each one adds up to [total].
 *
 * Two kinds of call are counted. Every `ProviderCallCompletedEvent` is a model call, a failed
 * one included. A decision-endpoint call leaves no such event; its usage is on the
 * `JudgmentRecorded` rows it produced, which repeat it once per judgment, so it is read once
 * per `callId`. A coding harness's turn is one model call here, however many it made, with the
 * tokens and cost the harness reported (AMPR-562); one that reported nothing is not counted.
 *
 * @property byAgent One row per agent and the seat it filled, in the order each first called.
 * @property byPhase One row per phase, in PROPEL order, calls that named no phase last.
 * @property byModel One row per model that answered, in the order each was first called.
 * @property wallClockMs From the run's first recorded event to its last. Not the sum of the
 *   calls' latencies: it covers tools too, overlapping calls count once, and a run that was
 *   held and resumed includes the wait.
 */
@AmpereStableApi
@Serializable
data class RunUsage(
    val total: CallUsage = CallUsage(),
    val byAgent: List<AgentUsage> = emptyList(),
    val byPhase: List<PhaseUsage> = emptyList(),
    val byModel: List<ModelUsage> = emptyList(),
    val wallClockMs: Long = 0,
) {
    companion object {

        /** Folds [events], one run's record in the order it was stored, into what the run cost. */
        fun of(events: List<StoredEvent>): RunUsage {
            val decisionsSeen = mutableSetOf<String>()
            val calls = events.mapNotNull { stored ->
                when (val event = stored.event) {
                    is ProviderCallCompletedEvent -> event.toCall()
                    is CognitiveEvent.JudgmentRecorded -> event.takeIf { decisionsSeen.add(it.callId) }?.toCall()
                    else -> null
                }
            }
            // A call recorded without its seat, by a consumer-built service that was not told
            // it or by an older build, belongs to the one seat its agent is known to fill.
            val seatsByAgent = calls.filter { it.seat != null }
                .groupBy(keySelector = { it.agentId }, valueTransform = { it.seat })
                .mapValues { (_, seats) -> seats.distinct().singleOrNull() }

            return RunUsage(
                total = calls.total(),
                byAgent = calls.groupBy { it.agentId to (it.seat ?: seatsByAgent[it.agentId]) }
                    .map { (who, made) -> AgentUsage(agentId = who.first, seat = who.second, usage = made.total()) },
                byPhase = calls.groupBy { it.phase }
                    .map { (phase, made) -> PhaseUsage(phase = phase, usage = made.total()) }
                    .sortedBy { it.phase?.ordinal ?: Int.MAX_VALUE },
                byModel = calls.groupBy { it.providerId to it.modelId }
                    .map { (model, made) ->
                        ModelUsage(providerId = model.first, modelId = model.second, usage = made.total())
                    },
                wallClockMs = if (events.isEmpty()) {
                    0
                } else {
                    (events.maxOf { it.recordedAt } - events.minOf { it.recordedAt }).inWholeMilliseconds
                },
            )
        }

        private fun List<Call>.total(): CallUsage = fold(CallUsage()) { total, call -> total + call.usage }

        private fun ProviderCallCompletedEvent.toCall(): Call = Call(
            agentId = agentId,
            seat = seat,
            phase = cognitivePhase,
            // A transport-routed call nothing served names a placeholder, not a model (AMPR-503).
            providerId = providerId.takeUnless { transportChoosesModel },
            modelId = modelId.takeUnless { transportChoosesModel },
            usage = usage.toCallUsage(latencyMs).copy(modelCalls = 1),
        )

        private fun CognitiveEvent.JudgmentRecorded.toCall(): Call {
            // `ModelBackedDecisionClient` asks through model calls, each on the record as one
            // with its own tokens and latency. Its judgments carry no usage for that reason,
            // and the time they repeat is left out for the same one.
            val bookedAsModelCalls = source == ConfidenceSource.SELF_REPORTED && usage == TokenUsage()
            return Call(
                agentId = agentId,
                seat = seat,
                phase = cognitivePhase,
                providerId = modelSnapshot.providerId,
                modelId = modelSnapshot.modelId,
                usage = usage.toCallUsage(if (bookedAsModelCalls) 0 else latencyMs).copy(decisionCalls = 1),
            )
        }

        private fun TokenUsage.toCallUsage(latencyMs: Long): CallUsage = CallUsage(
            inputTokens = (inputTokens ?: 0).toLong(),
            outputTokens = (outputTokens ?: 0).toLong(),
            cacheReadInputTokens = (cacheReadInputTokens ?: 0).toLong(),
            cacheWriteInputTokens = (cacheWriteInputTokens ?: 0).toLong(),
            estimatedUsd = estimatedCost,
            latencyMs = latencyMs,
        )
    }

    /** One call, by everything it is broken down on. */
    private class Call(
        val agentId: AgentId,
        val seat: String?,
        val phase: CognitivePhase?,
        val providerId: ProviderId?,
        val modelId: String?,
        val usage: CallUsage,
    )
}

/**
 * The sum of some of a run's calls.
 *
 * A count a transport did not report adds nothing, so a zero is "none reported".
 *
 * @property modelCalls Completed provider calls, failed ones included. A harness turn is one.
 * @property decisionCalls Calls of the Decide kind, once each however many questions they asked.
 *   One a model answered (`ModelBackedDecisionClient`) is also in [modelCalls], once per
 *   question, and its tokens, USD and latency are counted there alone.
 * @property inputTokens Every input token, the two cache counts included.
 * @property cacheReadInputTokens The part of [inputTokens] read from a prompt cache.
 * @property cacheWriteInputTokens The part of [inputTokens] written to a prompt cache.
 * @property estimatedUsd What the calls that reported a cost add up to; null when none did,
 *   which is not the same as free.
 * @property latencyMs The calls' latencies added together, not the time they took side by side.
 */
@AmpereStableApi
@Serializable
data class CallUsage(
    val modelCalls: Int = 0,
    val decisionCalls: Int = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadInputTokens: Long = 0,
    val cacheWriteInputTokens: Long = 0,
    val estimatedUsd: Double? = null,
    val latencyMs: Long = 0,
) {
    operator fun plus(other: CallUsage): CallUsage = CallUsage(
        modelCalls = modelCalls + other.modelCalls,
        decisionCalls = decisionCalls + other.decisionCalls,
        inputTokens = inputTokens + other.inputTokens,
        outputTokens = outputTokens + other.outputTokens,
        cacheReadInputTokens = cacheReadInputTokens + other.cacheReadInputTokens,
        cacheWriteInputTokens = cacheWriteInputTokens + other.cacheWriteInputTokens,
        estimatedUsd = estimatedUsd.plusNullable(other.estimatedUsd),
        latencyMs = latencyMs + other.latencyMs,
    )
}

/** What one agent's calls cost. [seat] is the roster role it filled, null outside a hosted run. */
@AmpereStableApi
@Serializable
data class AgentUsage(
    val agentId: AgentId,
    val seat: String? = null,
    val usage: CallUsage,
)

/** What one phase's calls cost. [phase] is null for calls that named none. */
@AmpereStableApi
@Serializable
data class PhaseUsage(
    val phase: CognitivePhase? = null,
    val usage: CallUsage,
)

/**
 * What one model's calls cost. [providerId] is the model's maker, never a gateway. Both ids are
 * null for calls whose transport picks the model and never said which one it was.
 */
@AmpereStableApi
@Serializable
data class ModelUsage(
    val providerId: ProviderId? = null,
    val modelId: String? = null,
    val usage: CallUsage,
)
