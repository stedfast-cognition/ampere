package link.socket.ampere.llm

import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import kotlinx.coroutines.withContext
import link.socket.ampere.agents.domain.cognition.SystemPrompt
import link.socket.ampere.api.AmpereStableApi
import link.socket.ampere.api.model.TokenUsage
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.domain.ai.provider.AIProvider_OpenAI
import link.socket.ampere.domain.ai.provider.ProviderId

/**
 * Public injection seam for outbound LLM calls.
 *
 * `UpstreamLlmClient` is the call-origination boundary between Ampere's
 * reasoning layer and the actual network round-trip to an LLM provider.
 * Embedded consumers (e.g. the Socket client) implement this to route LLM
 * calls through their own backend proxy instead of calling the provider
 * directly.
 *
 * ## Relationship to existing seams
 *
 * Ampere already exposes two LLM-related injection points:
 *
 * - [link.socket.ampere.domain.llm.LlmProvider] (`suspend (String) -> String`) —
 *   prompt-in / text-out. Drops below the message/role boundary and is meant
 *   for testing or simple prompt interception. When set on
 *   [link.socket.ampere.agents.config.AgentConfiguration], it short-circuits
 *   the call before `UpstreamLlmClient` ever runs.
 * - [link.socket.ampere.agents.domain.routing.CognitiveRelay] — selects which
 *   [AIConfiguration] should handle a given routing context. Runs *before*
 *   `UpstreamLlmClient` and is unaffected by it.
 *
 * `UpstreamLlmClient` sits below those: after the relay has picked the
 * config and Ampere has materialized a full
 * [ChatCompletionRequest][com.aallam.openai.api.chat.ChatCompletionRequest],
 * the request is handed to this client to perform the actual call. This is
 * the natural seam for Socket's backend proxy: same request shape, same
 * response shape, just a different network endpoint.
 *
 * ## No implicit default
 *
 * There is deliberately no default implementation. A configuration that
 * reaches [link.socket.ampere.agents.domain.reasoning.AgentLLMService] without
 * a client fails with [MissingUpstreamLlmClientException] rather than falling
 * back to the direct-provider path — a transport is something a caller opts
 * into, never something it inherits by omission (AMPR-236). Callers that do
 * want the direct per-provider call name [BundledUpstreamLlmClient]
 * explicitly.
 *
 * ## Saying what served the call
 *
 * [call] returns a [ChatCompletion] and nothing else, so Ampere can only
 * attribute the call to the configuration it resolved. A proxy that routes
 * server-side knows better, and [callDetailed] is where it says so — see
 * [ServedBy]. It has a default body, so implementing [call] alone remains
 * complete.
 *
 * ## Caching the system prompt
 *
 * A provider that caches only at a breakpoint the request names needs to be
 * told where the system prompt stops being the same from call to call.
 * [callWithPromptBoundary] carries that, also with a default body. Ampere
 * never sets a cache marker itself: how one is written is the endpoint's
 * affair, and [ChatCompletionRequest] has nowhere to put it.
 *
 * ## Streaming
 *
 * This seam is intentionally non-streaming. Ampere's reasoning surface today
 * is non-streaming (`AgentLLMService.call` returns full strings), which
 * matches the MVP shape Socket's proxy targets. A streaming variant will be
 * added in a follow-up ticket once both sides require it.
 *
 * ## Errors
 *
 * Implementations should let underlying transport errors propagate;
 * [link.socket.ampere.agents.domain.reasoning.AgentLLMService] emits failure
 * telemetry from the catch site.
 *
 * A call the backend *refused* — out of credit, not authorised, rate limited — is thrown as
 * an [UpstreamRefusedException] (AMPR-520), because only the transport knows that and
 * whether another call could pass. Ampere then carries the [UpstreamRefusal] typed to the
 * step, the plan and the run, and makes no further call after one no retry can help. Any
 * other exception is a failed call and nothing more.
 */
@AmpereStableApi
interface UpstreamLlmClient {

    /**
     * Execute a single chat completion request against the upstream LLM.
     *
     * @param request The fully materialized request (model, messages,
     *   temperature, max tokens). Ampere has already applied any
     *   [CognitiveRelay][link.socket.ampere.agents.domain.routing.CognitiveRelay]
     *   routing and active-prompt-provider injection before this call.
     * @param configuration The [AIConfiguration] that produced [request].
     *   Implementations may use it to select a network endpoint, attach
     *   authentication, or annotate logs — Ampere passes it through so the
     *   client can honor relay decisions without re-deriving them.
     * @return The raw [ChatCompletion] response. The first choice's
     *   `message.content` is what Ampere returns to the caller.
     */
    suspend fun call(
        request: ChatCompletionRequest,
        configuration: AIConfiguration,
    ): ChatCompletion

    /**
     * [call], plus the chance to say what actually served it (AMPR-391).
     *
     * A proxy routes server-side — on a quality tier, a subscription, a
     * failover order — so the model that answers need not be the one
     * [request] named. Returning a [ServedBy] is how an implementation tells
     * Ampere that, and Ampere's own telemetry, cost record and
     * [LlmCallResult][link.socket.ampere.agents.domain.reasoning.LlmCallResult]
     * then name the served provider and model instead of the requested ones.
     * Without it a consumer has to publish a second `ProviderCall*` pair from
     * its own response to record the truth, while Ampere's own pair names a
     * model that did not answer.
     *
     * The default body wraps [call] and reports nothing, so **every existing
     * implementation keeps working unchanged** and a transport that does not
     * override this sees no behaviour difference at all (AMPR-236 stands: a
     * transport is opted into, never inherited). Override it only when the
     * transport knows something [call]'s [ChatCompletion] does not carry.
     *
     * @param request As [call].
     * @param configuration As [call] — still the configuration the relay
     *   *resolved*, which is what the request was built from. It is not a
     *   statement about what will serve it.
     * @return The completion, and [ServedBy] when the transport can attribute
     *   it.
     */
    @AmpereStableApi
    suspend fun callDetailed(
        request: ChatCompletionRequest,
        configuration: AIConfiguration,
    ): UpstreamCompletion = UpstreamCompletion(
        completion = call(request, configuration),
        served = null,
    )

    /**
     * [callDetailed], plus where the stable part of the system prompt ends
     * (AMPR-525). This is the method
     * [AgentLLMService][link.socket.ampere.agents.domain.reasoning.AgentLLMService]
     * calls.
     *
     * The boundary is a hint. [request] is complete without it, and
     * [SystemPrompt.text] is exactly the content of [request]'s system
     * message, so the default body drops the hint and calls [callDetailed]:
     * **every existing implementation sends what it sent before.** Override it
     * to mark the end of [SystemPrompt.stable] in the provider's own terms,
     * sending [SystemPrompt.stable] and [SystemPrompt.changing] untrimmed in
     * place of the system message.
     *
     * [SystemPrompt.stable] is empty when nothing about the prompt is known to
     * last, as for a call with no spark stack behind it. There is no
     * breakpoint to set then.
     *
     * A client that wraps another has to override this and pass
     * [systemPrompt] on, or the client inside it is never told. One written
     * with `by` delegation has the opposite trouble: the inner client's method
     * is the one that runs, past whatever the wrapper does in [call] or
     * [callDetailed], so it has to override this too.
     *
     * @param request As [call].
     * @param configuration As [callDetailed].
     * @param systemPrompt [request]'s system message in its two parts.
     * @return As [callDetailed].
     */
    @AmpereStableApi
    suspend fun callWithPromptBoundary(
        request: ChatCompletionRequest,
        configuration: AIConfiguration,
        systemPrompt: SystemPrompt,
    ): UpstreamCompletion = callDetailed(request, configuration)

    /**
     * Whether a call under [configuration] reaches the model with its `tools`, `tool_choice`
     * and tool messages, and comes back with the model's tool calls on the first choice's
     * message (AMPR-556).
     *
     * [AgentLLMService][link.socket.ampere.agents.domain.reasoning.AgentLLMService] asks
     * before it opens a conversation with tools. A transport that says no is never sent one:
     * a step that would have looped runs as a single call, because a model told about tools
     * its transport dropped may make their results up.
     *
     * The default is no, so **every existing implementation keeps getting the requests it got
     * before.** Answer yes only for a route on which the whole exchange has been seen to
     * work. A client that wraps another has to pass the question on.
     *
     * Suspends because a client that dispatches may have to look the model up.
     */
    @AmpereStableApi
    suspend fun carriesTools(configuration: AIConfiguration): Boolean = false
}

/**
 * What a transport reports about the call it just served (AMPR-391).
 *
 * Every field but the two ids is optional, because a transport reports only
 * what it knows: a proxy that can name the model but not meter it supplies
 * [providerId] and [modelId] and leaves the rest null.
 *
 * @property providerId The id of the provider that *makes* the model that
 *   served the call — `anthropic` for Claude — never a gateway it travelled
 *   through; that is [via]. May differ from the resolved configuration's.
 * @property modelId The model that answered. May differ from the one
 *   [UpstreamLlmClient.callDetailed]'s request named.
 * @property usage Tokens as the serving side counted them, or null to keep the
 *   counts the [ChatCompletion] itself carries.
 * @property estimatedCostUsd What the serving side says the call cost. Takes
 *   precedence over Ampere's bundled pricing catalog, which can only price the
 *   *requested* model and knows nothing of a consumer's negotiated rates.
 * @property routingReason Which rule the *transport* matched, in its own
 *   vocabulary (`"tier=premium"`, `"failover:2"`). Distinct from the relay's
 *   reason, which explains the request; null leaves the relay's standing.
 * @property latencyMs How long the serving side measured the model call to
 *   take, excluding the hops in front of it. Null leaves Ampere's own wall
 *   clock standing.
 * @property via The route the call travelled when that was not the maker's own
 *   endpoint — a gateway such as `openrouter` (AMPR-436). Null means direct or
 *   not stated, and leaves the route of the resolved configuration standing.
 */
@AmpereStableApi
data class ServedBy(
    val providerId: ProviderId,
    val modelId: String,
    val usage: TokenUsage? = null,
    val estimatedCostUsd: Double? = null,
    val routingReason: String? = null,
    val latencyMs: Long? = null,
    val via: ProviderId? = null,
)

/**
 * A [ChatCompletion] and, when the transport could attribute it, the
 * [ServedBy] naming what produced it (AMPR-391).
 *
 * `served == null` is the whole of the backwards-compatible case: Ampere falls
 * back to the resolved configuration for every field, which is exactly what it
 * did before this type existed.
 */
@AmpereStableApi
data class UpstreamCompletion(
    val completion: ChatCompletion,
    val served: ServedBy? = null,
)

/**
 * Bundled [UpstreamLlmClient] that calls each provider directly: prompt content
 * leaves the device straight to the provider's endpoint. It is **not** wired in
 * by default: callers that want it must name it (AMPR-236).
 *
 * How a call travels depends on its route:
 *
 * - **Anthropic** goes to the Messages API through
 *   [AnthropicMessagesUpstreamLlmClient] (AMPR-563), which is what lets an effort
 *   and a cache breakpoint reach a Claude model. The request is translated, tools
 *   included, not sent as it is, and one that holds an image is refused.
 * - **Every other provider** goes through the `OpenAI` client constructed by
 *   [link.socket.ampere.domain.ai.provider.AIProvider], byte-equivalent to a
 *   direct `provider.client.chatCompletion(request)` call.
 *
 * The openai-client's response type has no place for cached-input counts, so on
 * its routes [callDetailed] also reads them off the response body and reports
 * them in [ServedBy.usage] (AMPR-521). A response that names none reports no
 * [ServedBy] at all.
 */
@AmpereStableApi
object BundledUpstreamLlmClient : UpstreamLlmClient by BundledTransport()

/**
 * What [BundledUpstreamLlmClient] is, with the Anthropic side open to a test.
 *
 * @param createAnthropic Called once, on the first Anthropic call.
 */
internal class BundledTransport(
    createAnthropic: () -> UpstreamLlmClient = { AnthropicMessagesUpstreamLlmClient() },
) : UpstreamLlmClient {

    private companion object {

        /**
         * The openai-client's routes on which a whole tool exchange has been seen to work
         * (AMPR-556). Add one only after sending it a call, its result and a closing turn.
         * Google's is not here: Gemini 3 signs its tool calls and the openai-client drops the
         * signature, so whether it takes the call back without one has still to be seen.
         */
        val TOOL_ROUTES: Set<ProviderId> = setOf(AIProvider_OpenAI.id)
    }

    private val anthropic: UpstreamLlmClient by lazy(createAnthropic)

    override suspend fun call(
        request: ChatCompletionRequest,
        configuration: AIConfiguration,
    ): ChatCompletion {
        val provider = configuration.provider
        return if (provider.id == AIProvider_Anthropic.id) {
            anthropic.call(request, configuration)
        } else {
            provider.client.chatCompletion(request)
        }
    }

    override suspend fun callWithPromptBoundary(
        request: ChatCompletionRequest,
        configuration: AIConfiguration,
        systemPrompt: SystemPrompt,
    ): UpstreamCompletion = if (configuration.provider.id == AIProvider_Anthropic.id) {
        anthropic.callWithPromptBoundary(request, configuration, systemPrompt)
    } else {
        // The openai-client has nowhere to put a breakpoint.
        callDetailed(request, configuration)
    }

    override suspend fun carriesTools(configuration: AIConfiguration): Boolean {
        val route = configuration.provider.id
        return if (route == AIProvider_Anthropic.id) {
            anthropic.carriesTools(configuration)
        } else {
            route in TOOL_ROUTES
        }
    }

    override suspend fun callDetailed(
        request: ChatCompletionRequest,
        configuration: AIConfiguration,
    ): UpstreamCompletion {
        val provider = configuration.provider
        if (provider.id == AIProvider_Anthropic.id) return anthropic.callDetailed(request, configuration)

        val capture = CachedUsageCapture()
        val completion = withContext(capture) { provider.client.chatCompletion(request) }
        val served = capture.usage?.let { usage ->
            // Read after the call: a configuration with backups decides which of
            // its configurations answers when its provider is read.
            val model = configuration.model
            ServedBy(providerId = model.makerId, modelId = model.name, usage = usage)
        }
        return UpstreamCompletion(completion = completion, served = served)
    }
}

/**
 * Raised when an agent reaches the outbound LLM call with no
 * [UpstreamLlmClient] configured.
 *
 * Ampere used to fall back to [BundledUpstreamLlmClient] here, which meant an
 * embedded consumer that forgot to inject a transport — or injected one at a
 * seam that was never read — silently egressed prompt content to the
 * provider. The transport is now mandatory: supply one on
 * [link.socket.ampere.agents.config.AgentConfiguration.upstreamLlmClient]
 * (typically via the agent factory or
 * [Ampere.fromEnvironment][link.socket.ampere.api.fromEnvironment]), or name
 * [BundledUpstreamLlmClient] to opt into the direct-provider call.
 */
@AmpereStableApi
class MissingUpstreamLlmClientException(
    agentName: String?,
) : IllegalStateException(
    "No UpstreamLlmClient configured for " +
        (agentName?.let { "agent '$it'" } ?: "this agent") +
        ". Ampere no longer falls back to the direct-provider call. Pass an " +
        "UpstreamLlmClient into the agent factory (or " +
        "Ampere.fromEnvironment(upstreamLlmClient = ...)), or explicitly pass " +
        "BundledUpstreamLlmClient to opt into calling the provider directly.",
)
