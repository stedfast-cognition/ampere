package link.socket.ampere.eval.run

import com.aallam.openai.api.chat.ChatChoice
import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.core.FinishReason
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.datetime.Clock
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.api.model.TokenUsage
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.llm.ServedBy
import link.socket.ampere.llm.UpstreamCompletion
import link.socket.ampere.llm.UpstreamLlmClient
import link.socket.ampere.propel.RunHost
import link.socket.ampere.propel.rosterRunHost

/** A production run host over a fresh in-memory store, for the length of [block]. */
internal suspend fun <T> withRunHost(clock: Clock, block: suspend (RunHost) -> T): T {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val door = InMemoryEventDoor.open(agentId = "run-bench", scope = scope, clock = clock)
    return try {
        block(rosterRunHost(createEventApi = door::doorFor, agentScope = scope))
    } finally {
        scope.cancel()
        door.close()
    }
}

/**
 * A transport with a fixed price per model that moves [clock] by [LATENCY_MS] a call.
 *
 * [answer] is given the whole prompt and says what a step concludes. PERCEIVE and PLAN are
 * answered here: [steps] names the seat of each step of the one plan.
 */
internal class ScriptedTransport(
    private val clock: PlaybackClock,
    private val steps: (String) -> List<String>,
    private val perception: Pair<String, FinishReason> = PERCEPTION to FinishReason.Stop,
    private val answer: (String) -> String,
) : UpstreamLlmClient {

    /** The model each call asked for, in order. */
    val calls: MutableList<String> = CopyOnWriteArrayList()

    override suspend fun call(request: ChatCompletionRequest, configuration: AIConfiguration): ChatCompletion =
        callDetailed(request, configuration).completion

    override suspend fun callDetailed(
        request: ChatCompletionRequest,
        configuration: AIConfiguration,
    ): UpstreamCompletion {
        val model = configuration.model
        calls += model.name
        clock.advance(LATENCY_MS)
        val prompt = request.messages.joinToString("\n") { it.content.orEmpty() }
        val reply = when {
            "perception module" in prompt -> perception.first
            "planning module" in prompt -> plan(steps(prompt))
            else -> answer(prompt)
        }
        return UpstreamCompletion(
            completion = ChatCompletion(
                id = "scripted",
                created = 0L,
                model = request.model,
                choices = listOf(
                    ChatChoice(
                        index = 0,
                        message = ChatMessage(role = ChatRole.Assistant, content = reply),
                        finishReason = if (reply == perception.first) perception.second else FinishReason.Stop,
                    ),
                ),
            ),
            served = ServedBy(
                providerId = model.makerId,
                modelId = model.name,
                usage = if (model == RunArms.LARGE) LARGE_USAGE else SMALL_USAGE,
                latencyMs = LATENCY_MS,
            ).let { it.copy(estimatedCostUsd = it.usage?.estimatedCost) },
        )
    }

    companion object {
        const val LATENCY_MS: Long = 40
        val LARGE_USAGE: TokenUsage = TokenUsage(inputTokens = 1_000, outputTokens = 100, estimatedCost = 0.5)
        val SMALL_USAGE: TokenUsage = TokenUsage(inputTokens = 200, outputTokens = 20, estimatedCost = 0.125)

        private const val PERCEPTION =
            """[{"observation": "the goal is stated", "implication": "it can be planned", "confidence": "high"}]"""

        /** Which roster the planner was shown, told by a seat only one of them has. */
        fun seatsShownIn(prompt: String): List<String> =
            if ("- solver:" in prompt) listOf("solver", "checker") else listOf("solo")

        private fun plan(seats: List<String>): String {
            val steps = seats.withIndex().joinToString(",") { (index, seat) ->
                """{"description": "Part ${index + 1} by $seat", "toolToUse": null, "seat": "$seat",
                    "requiresPreviousStep": ${index > 0}}"""
            }
            return """{"steps": [$steps], "estimatedComplexity": 1, "requiresHumanInput": false}"""
        }
    }
}
