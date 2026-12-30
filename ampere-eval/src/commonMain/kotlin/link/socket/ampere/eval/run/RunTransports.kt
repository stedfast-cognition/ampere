package link.socket.ampere.eval.run

import com.aallam.openai.api.chat.ChatChoice
import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.core.FinishReason
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import link.socket.ampere.agents.domain.cognition.SystemPrompt
import link.socket.ampere.api.model.TokenUsage
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.llm.ServedBy
import link.socket.ampere.llm.UpstreamCompletion
import link.socket.ampere.llm.UpstreamLlmClient
import link.socket.ampere.llm.UpstreamRefusedException
import link.socket.ampere.propel.HostedAgent

/** What a [RunBench] puts between a run's seats and their transports. */
fun interface RunTransports {

    /** Called once per run, before it is opened. */
    fun begin(run: RunKey): RunTape

    companion object {
        /** Every seat keeps the transport its arm declared. */
        val Declared: RunTransports = RunTransports { RunTape { seat -> seat.upstreamLlmClient } }
    }
}

/** One run's worth of [RunTransports]. */
fun interface RunTape {

    /** What [seat]'s model calls go through in this run. */
    fun transportFor(seat: HostedAgent): UpstreamLlmClient

    /** Called once the run is closed. Throws when what the run did invalidates the bench. */
    fun finish() {}
}

/**
 * Passes every model call to the seat's own transport and keeps what came back.
 *
 * A call's latency and served model are settled here and handed on, so the run being recorded is
 * told exactly what its replay will be told. A call that fails is kept too, and reaches the run as
 * the exception [RunPlayback] will throw, because a failed step's text names the exception. A
 * refusal is kept typed when the transport threw an [UpstreamRefusedException].
 *
 * @param onCall Called with each call as soon as it is kept, so an interrupted recording can
 *   leave what it had.
 * @param timeSource What a call's latency is measured with when the transport does not report one.
 */
class RunRecorder(
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val onCall: (RecordedRunCall) -> Unit = {},
) : RunTransports {

    private val kept = mutableListOf<RecordedRunCall>()

    /** Every call so far, in the order they were made. */
    val calls: List<RecordedRunCall>
        get() = kept.toList()

    override fun begin(run: RunKey): RunTape = RunTape { seat ->
        seat.requireOnlyModelCalls("record")
        RecordingTransport(run, seat)
    }

    private inner class RecordingTransport(
        private val run: RunKey,
        private val seat: HostedAgent,
    ) : UpstreamLlmClient {

        private var made = 0

        override suspend fun call(request: ChatCompletionRequest, configuration: AIConfiguration): ChatCompletion =
            callDetailed(request, configuration).completion

        override suspend fun callDetailed(
            request: ChatCompletionRequest,
            configuration: AIConfiguration,
        ): UpstreamCompletion = recording(request, configuration) {
            seat.upstreamLlmClient.callDetailed(request, configuration)
        }

        override suspend fun callWithPromptBoundary(
            request: ChatCompletionRequest,
            configuration: AIConfiguration,
            systemPrompt: SystemPrompt,
        ): UpstreamCompletion = recording(request, configuration) {
            seat.upstreamLlmClient.callWithPromptBoundary(request, configuration, systemPrompt)
        }

        private suspend fun recording(
            request: ChatCompletionRequest,
            configuration: AIConfiguration,
            send: suspend () -> UpstreamCompletion,
        ): UpstreamCompletion {
            val started = timeSource.markNow()
            val blank = RecordedRunCall(
                caseId = run.caseId,
                armId = run.armId,
                repeat = run.repeat,
                seat = seat.role.value,
                index = made++,
                requestDigest = requestDigest(request),
            )
            val answered = try {
                send()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val call = blank.copy(
                    latencyMs = started.elapsedNow().inWholeMilliseconds,
                    error = failure.message ?: failure::class.simpleName ?: "unknown failure",
                    refusal = generateSequence<Throwable>(failure) { it.cause }
                        .take(MAX_CAUSE_DEPTH)
                        .firstNotNullOfOrNull { (it as? UpstreamRefusedException)?.refusal },
                )
                keep(call)
                throw call.failure(cause = failure)
            }
            val call = blank.answeredBy(answered, configuration, started.elapsedNow().inWholeMilliseconds)
            keep(call)
            return UpstreamCompletion(completion = answered.completion, served = call.served())
        }

        private fun keep(call: RecordedRunCall) {
            kept += call
            onCall(call)
        }
    }

    private companion object {
        /** An end for a cause chain that loops. */
        const val MAX_CAUSE_DEPTH = 8

        fun RecordedRunCall.answeredBy(
            answered: UpstreamCompletion,
            configuration: AIConfiguration,
            measuredMs: Long,
        ): RecordedRunCall {
            val served = answered.served
            val model = configuration.model
            return copy(
                reply = answered.completion.choices.firstOrNull()?.message?.content,
                finishReason = answered.completion.choices.firstOrNull()?.finishReason?.value,
                usage = served?.usage
                    ?: answered.completion.usage?.let { TokenUsage(it.promptTokens, it.completionTokens) }
                    ?: TokenUsage(),
                providerId = served?.providerId ?: model.makerId,
                modelId = served?.modelId ?: model.name,
                estimatedCostUsd = served?.estimatedCostUsd,
                routingReason = served?.routingReason,
                via = served?.via,
                latencyMs = served?.latencyMs ?: measuredMs,
            )
        }
    }
}

/**
 * Answers every model call from a recording, offline.
 *
 * A call is found by case, arm, repeat, seat and its place among that seat's calls, and its
 * request must still digest to what was recorded. One that does not, one with no recording, and a
 * recorded call the run never made all end the bench with a [StaleRunRecordingException].
 *
 * @param clock Moves on by each call's recorded latency. Give the same clock to the event door
 *   under the bench's run host, or a replay's wall clock is the time the replay took.
 */
class RunPlayback(
    calls: List<RecordedRunCall>,
    private val clock: PlaybackClock,
) : RunTransports {

    private val byRun: Map<RunKey, Map<Pair<String, Int>, RecordedRunCall>> = calls
        .groupBy { it.run }
        .mapValues { (run, made) ->
            val byPlace = made.associateBy { it.seat to it.index }
            require(byPlace.size == made.size) { "Two recorded calls share a seat and an index for $run" }
            byPlace
        }

    override fun begin(run: RunKey): RunTape = Tape(run, byRun[run].orEmpty())

    private inner class Tape(
        private val run: RunKey,
        recorded: Map<Pair<String, Int>, RecordedRunCall>,
    ) : RunTape {

        private val unplayed = recorded.toMutableMap()
        private var stale: StaleRunRecordingException? = null

        override fun transportFor(seat: HostedAgent): UpstreamLlmClient {
            seat.requireOnlyModelCalls("replay")
            return PlaybackTransport(seat.role.value)
        }

        override fun finish() {
            stale?.let { throw it }
            unplayed.values.firstOrNull()?.let {
                throw StaleRunRecordingException(
                    "$run: ${unplayed.size} recorded call(s) were never made, " +
                        "the first being call ${it.index} of seat '${it.seat}'",
                )
            }
        }

        private inner class PlaybackTransport(private val seat: String) : UpstreamLlmClient {

            private var made = 0

            override suspend fun call(
                request: ChatCompletionRequest,
                configuration: AIConfiguration,
            ): ChatCompletion = callDetailed(request, configuration).completion

            override suspend fun callDetailed(
                request: ChatCompletionRequest,
                configuration: AIConfiguration,
            ): UpstreamCompletion {
                // Once stale the run has left the recording, and later calls prove nothing more.
                stale?.let { throw it }
                val index = made++
                val call = unplayed.remove(seat to index)
                    ?: goStale("$run: seat '$seat' made call $index, which was not recorded")
                val digest = requestDigest(request)
                if (digest != call.requestDigest) {
                    goStale(
                        "$run: call $index of seat '$seat' sent a request with digest $digest; " +
                            "${call.requestDigest} was recorded",
                    )
                }
                clock.advance(call.latencyMs)
                if (call.error != null) throw call.failure()
                return UpstreamCompletion(
                    completion = ChatCompletion(
                        id = "playback-${call.seat}-${call.index}",
                        created = 0L,
                        model = request.model,
                        choices = listOf(
                            ChatChoice(
                                index = 0,
                                message = ChatMessage(role = ChatRole.Assistant, content = call.reply),
                                finishReason = call.finishReason?.let(::FinishReason),
                            ),
                        ),
                    ),
                    served = call.served(),
                )
            }

            private fun goStale(message: String): Nothing =
                throw StaleRunRecordingException(message).also { stale = it }
        }
    }
}

/**
 * The runs being replayed are not the runs that were recorded: a prompt, a model, a roster or the
 * loop itself changed. Record again; there is no reading an old recording against new runs.
 */
class StaleRunRecordingException(message: String) :
    IllegalStateException("Stale run recording. $message. Record it again.")

/** A model call that failed, as both a recording and its replay throw it. */
class RecordedCallException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** A clock that stands still between [advance]s. */
class PlaybackClock(private var current: Instant = Instant.fromEpochMilliseconds(0)) : Clock {

    override fun now(): Instant = current

    fun advance(byMs: Long) {
        current += byMs.milliseconds
    }
}

private fun RecordedRunCall.served(): ServedBy = ServedBy(
    providerId = checkNotNull(providerId) { "A recorded reply names the provider that gave it" },
    modelId = checkNotNull(modelId) { "A recorded reply names the model that gave it" },
    usage = usage,
    estimatedCostUsd = estimatedCostUsd,
    routingReason = routingReason,
    latencyMs = latencyMs,
    via = via,
)

private fun RecordedRunCall.failure(cause: Throwable? = null): Exception {
    val message = error.orEmpty()
    return refusal?.let { UpstreamRefusedException(refusal = it, message = message, cause = cause) }
        ?: RecordedCallException(message, cause)
}

/** A decision call goes out on its own transport, which a recording does not hold. */
private fun HostedAgent.requireOnlyModelCalls(verb: String) {
    require(upstreamDecisionClient == null) {
        "Cannot $verb seat '${role.value}': it has a decision transport, and a recording holds model calls only"
    }
}
