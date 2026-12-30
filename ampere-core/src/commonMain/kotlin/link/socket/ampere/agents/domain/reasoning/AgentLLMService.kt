package link.socket.ampere.agents.domain.reasoning

import co.touchlab.kermit.Logger
import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.chat.Effort
import com.aallam.openai.api.chat.Tool
import com.aallam.openai.api.chat.ToolCall
import com.aallam.openai.api.chat.ToolChoice
import com.aallam.openai.api.core.FinishReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import link.socket.ampere.agents.config.AgentConfiguration
import link.socket.ampere.agents.domain.cognition.SystemPrompt
import link.socket.ampere.agents.domain.event.EventId
import link.socket.ampere.agents.domain.event.EventSource
import link.socket.ampere.agents.domain.event.ProviderCallCompletedEvent
import link.socket.ampere.agents.domain.event.ProviderCallStartedEvent
import link.socket.ampere.agents.domain.routing.RoutingContext
import link.socket.ampere.agents.domain.routing.RoutingFloorUnmetException
import link.socket.ampere.agents.domain.routing.RoutingResolution
import link.socket.ampere.agents.domain.routing.capability.CapabilityRequirement
import link.socket.ampere.agents.events.api.AgentEventApi
import link.socket.ampere.agents.events.utils.generateUUID
import link.socket.ampere.api.model.TokenUsage
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.model.AIModel
import link.socket.ampere.domain.ai.pricing.ProviderPricingCalculator
import link.socket.ampere.domain.ai.provider.AIProvider_OpenAI
import link.socket.ampere.domain.ai.provider.ProviderId
import link.socket.ampere.domain.limits.numericValue
import link.socket.ampere.domain.llm.LlmProvider
import link.socket.ampere.domain.util.toClientModelId
import link.socket.ampere.llm.BundledUpstreamLlmClient
import link.socket.ampere.llm.DispatchingUpstreamLlmClient
import link.socket.ampere.llm.MissingUpstreamLlmClientException
import link.socket.ampere.llm.ServedBy
import link.socket.ampere.llm.UpstreamCompletion
import link.socket.ampere.llm.UpstreamLlmClient
import link.socket.ampere.llm.UpstreamRefusal
import link.socket.ampere.llm.upstreamRefusal
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.withSeat
import link.socket.ampere.util.ioDispatcher
import link.socket.ampere.util.logWith

/**
 * What one [AgentLLMService.callDetailed] produced, and who produced it.
 *
 * Served, not requested (AMPR-391): when the transport reports a
 * [ServedBy][link.socket.ampere.llm.ServedBy], every field here describes what
 * answered rather than what the relay asked for. A consumer's proxy that routes
 * server-side is therefore visible to its caller without a second telemetry
 * pair of its own.
 *
 * @property text The model's response — what [AgentLLMService.call] returns.
 * @property providerId The maker of the model that served the call
 *   (`AIModel.makerId`), never a gateway it travelled through (AMPR-436).
 * @property modelId The `AIModel.name` of the model that served the call.
 * @property routingReason Why that model: the transport's own reason when it
 *   reported one, else the matched relay rule, else `"agent_configuration"`
 *   when no relay resolved the call.
 * @property latencyMs How long the provider call took — the serving side's own
 *   measurement when it reported one, else Ampere's wall clock.
 * @property via The route the call travelled when that was not the maker's own
 *   endpoint — a gateway such as `openrouter` (AMPR-436). Null means direct or
 *   not stated.
 * @property finishReason Why the model stopped writing, as the transport reported it:
 *   `stop`, or `length` for a reply cut off at its output cap (AMPR-564). Null means
 *   not stated.
 */
data class LlmCallResult(
    val text: String,
    val providerId: ProviderId,
    val modelId: String,
    val routingReason: String,
    val latencyMs: Long,
    val via: ProviderId? = null,
    val finishReason: String? = null,
)

/**
 * What every turn of one conversation is sent under (AMPR-556): the configuration the relay
 * resolved for its first turn, and the system message as it was rendered then. Holding both
 * keeps a transcript with the provider that started it and keeps the cached prefix the same.
 */
internal class ConversationRoute(
    internal val client: UpstreamLlmClient,
    internal val configuration: AIConfiguration,
    internal val systemPrompt: SystemPrompt,
    internal val resolution: RoutingResolution.Success,
    /** The context the relay resolved, with the seat, the floor and the window fit on it. */
    internal val fittedContext: RoutingContext?,
    /** The context the caller passed, which the call's record is filed under. */
    internal val callerContext: RoutingContext?,
) {

    /**
     * How much the resolved model can hold, input and output together, or null when the
     * transport chooses the model and nobody here knows which.
     */
    val contextWindow: Int?
        get() = configuration.takeUnless { resolution.transportChoosesModel }
            ?.model?.limits?.token?.contextWindow?.numericValue
            ?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()

    /** Whether the transport takes tools to this configuration's model and brings its calls back. */
    suspend fun carriesTools(): Boolean = client.carriesTools(configuration)

    override fun toString(): String = "${configuration.provider.id}/${configuration.model.name}"
}

/**
 * One turn of a conversation with tools (AMPR-556).
 *
 * @property message What the model said, with its tool calls. The content may be null.
 * @property finishReason Why it stopped; see [LlmCallResult.finishReason].
 * @property inputTokens What the turn read, as reported or, failing that, as estimated.
 * @property outputTokens What it wrote, likewise. An estimate counts the arguments of its calls.
 */
internal data class ConversationTurn(
    val message: ChatMessage,
    val finishReason: String?,
    val inputTokens: Int,
    val outputTokens: Int,
) {

    val toolCalls: List<ToolCall> get() = message.toolCalls.orEmpty()
}

/**
 * [PromptTokenEstimator.estimateInputTokens] for whole messages (AMPR-556): the tool calls a
 * message makes and the [tools] a request declares count as well as its text, because they are
 * billed as input the same way.
 */
internal fun estimateRequestTokens(messages: List<ChatMessage>, tools: List<Tool> = emptyList()): Int =
    PromptTokenEstimator.estimateInputTokens(messages.map { it.billedText() } + tools.map { it.billedText() })

private fun ChatMessage.billedText(): String =
    content.orEmpty() + toolCalls.orEmpty().filterIsInstance<ToolCall.Function>().joinToString("") { call ->
        call.function.nameOrNull.orEmpty() + call.function.argumentsOrNull.orEmpty()
    }

private fun Tool.billedText(): String =
    function.name + function.description.orEmpty() + function.parameters?.schema?.toString().orEmpty()

/**
 * Centralized service for LLM interactions used by autonomous agents.
 *
 * This service provides:
 * - Consistent LLM calling patterns across all agent types
 * - Support for custom LLM providers for testing and integration
 * - Automatic response cleaning and JSON parsing
 * - Token usage logging for monitoring
 * - Configurable temperature and token limits
 *
 * ## Custom Provider Support
 *
 * When a custom [LlmProvider] is configured, all LLM calls are routed
 * through it instead of the built-in OpenAI client. The system message
 * and user prompt are combined into a single string:
 *
 * ```
 * System: <system message>
 *
 * User: <user prompt>
 * ```
 *
 * This enables:
 * - Testing with mock responses
 * - Integration with custom LLM backends
 * - Prompt interception and transformation
 *
 * Usage:
 * ```kotlin
 * val llmService = AgentLLMService(agentConfiguration)
 * val response = llmService.callForJson(prompt, systemMessage = "You are a planner...")
 * val jsonObj = response.asObject()
 * ```
 *
 * @property agentConfiguration The agent's configuration containing AI provider, model, and optional custom provider
 */
class AgentLLMService(
    private val agentConfiguration: AgentConfiguration,
    private val eventApi: AgentEventApi? = null,
    /**
     * Optional prompt prefix evaluated at call time and prepended to [systemMessage].
     *
     * Used by spark-based agents to inject the current spark stack's prompt into
     * the LLM payload at the moment of the call (not at construction). Returning
     * `null` from the provider — or omitting it entirely — leaves [systemMessage]
     * unchanged.
     *
     * A string says nothing about which part of it lasts, so the transport is told that
     * nothing does. A caller that renders a spark stack passes
     * [activeSystemPromptProvider] instead; passing both is refused.
     */
    private val activePromptProvider: (() -> String?)? = null,
    /**
     * Injection seam for outbound LLM calls. Defaults to whatever the
     * [agentConfiguration] carries. Embedded consumers (e.g. Socket)
     * typically set the client on [AgentConfiguration.upstreamLlmClient] so
     * it flows through
     * [link.socket.ampere.agents.domain.reasoning.AgentReasoning];
     * passing this argument explicitly overrides whatever the config says,
     * for direct-construction tests that don't want to round-trip through
     * the config.
     *
     * When neither is supplied, [call] throws
     * [MissingUpstreamLlmClientException] instead of falling back to
     * [BundledUpstreamLlmClient] — a direct provider call is opt-in
     * (AMPR-236).
     *
     * Local, on-device execution flows through this same seam: a
     * [link.socket.ampere.llm.DispatchingUpstreamLlmClient] supplied here (or on
     * the config) routes a relay-selected local configuration to a
     * [link.socket.ampere.llm.LocalUpstreamLlmClient], or to the bundled cloud
     * path otherwise — so [call] is unchanged whether the resolved provider is
     * local or cloud.
     *
     * Note: a custom [link.socket.ampere.domain.llm.LlmProvider] configured
     * on [AgentConfiguration] short-circuits before this client runs.
     */
    private val upstreamLlmClient: UpstreamLlmClient? = agentConfiguration.upstreamLlmClient,
    /**
     * [activePromptProvider] for a prompt that knows where its stable part ends
     * (AMPR-525). Evaluated at call time in the same way and joined to the call site's
     * system message in the same way; the boundary goes to the transport through
     * [UpstreamLlmClient.callWithPromptBoundary].
     */
    private val activeSystemPromptProvider: (() -> SystemPrompt?)? = null,
    /**
     * The hosted run's seat this service calls for. Its id is stamped on each call's
     * [ProviderCallCompletedEvent.seat] (AMPR-543), and every call routes as the seat: its
     * declared model and effort are on the context the relay resolves, under its id as the
     * [RoutingContext.agentRole] (AMPR-545). Both, and the seat's rung floor, are those of
     * the call's cognitive phase where the role declares them (AMPR-547). Null for an agent
     * that fills no seat, whose calls route on the context they were made with.
     */
    private val seat: RoleConfig? = null,
) {

    init {
        require(activePromptProvider == null || activeSystemPromptProvider == null) {
            "Pass activePromptProvider or activeSystemPromptProvider, not both: a call has one active prompt"
        }
    }

    private val logger: Logger = logWith("AgentLLMService")

    val agentId: String?
        get() = eventApi?.agentId

    /**
     * Calls the LLM with a prompt and returns the raw response text.
     *
     * If a custom [LlmProvider] is configured, the call is routed through it.
     * If a [CognitiveRelay][link.socket.ampere.agents.domain.routing.CognitiveRelay]
     * is configured and a [routingContext] is provided, the relay resolves the
     * appropriate [AIConfiguration][link.socket.ampere.domain.ai.configuration.AIConfiguration]
     * before making the call.
     * Otherwise, the built-in OpenAI client is used with the agent's default configuration.
     *
     * @param prompt The user prompt to send
     * @param systemMessage Optional system message to set context
     * @param temperature Response randomness (0.0 = deterministic, 1.0 = creative).
     *   Not sent to models whose
     *   [AIModelFeatures.supportsSamplingParameters][link.socket.ampere.domain.ai.model.AIModelFeatures.supportsSamplingParameters]
     *   is `false`.
     * @param maxTokens Maximum tokens in response
     * @param routingContext Optional routing context for CognitiveRelay-based model selection.
     *   A service that calls for a hosted seat routes it as that seat.
     * @return The raw LLM response text
     */
    suspend fun call(
        prompt: String,
        systemMessage: String = DEFAULT_SYSTEM_MESSAGE,
        temperature: Double = DEFAULT_TEMPERATURE,
        maxTokens: Int = DEFAULT_MAX_TOKENS,
        routingContext: RoutingContext? = null,
    ): String = callDetailed(
        prompt = prompt,
        systemMessage = systemMessage,
        temperature = temperature,
        maxTokens = maxTokens,
        routingContext = routingContext,
    ).text

    /**
     * [call], returning which provider and model produced the text along with it.
     *
     * [call] answers "what did the model say"; this also answers "which model,
     * and why that one" — the same `providerId`, `modelId` and `routingReason`
     * the call's [ProviderCallStartedEvent] carries. A caller that shows its
     * user where an answer came from (on the device, or from the cloud —
     * AMPR-327) reads them here instead of correlating against the event stream,
     * which is dispatched asynchronously and may not have arrived yet.
     *
     * Same routing, same telemetry, same failures as [call]: this is the one
     * implementation, and [call] is this with everything but the text dropped.
     */
    suspend fun callDetailed(
        prompt: String,
        systemMessage: String = DEFAULT_SYSTEM_MESSAGE,
        temperature: Double = DEFAULT_TEMPERATURE,
        maxTokens: Int = DEFAULT_MAX_TOKENS,
        routingContext: RoutingContext? = null,
    ): LlmCallResult {
        val systemPrompt = applyActivePrompt(systemMessage)
        val effectiveSystemMessage = systemPrompt.text

        // Route through custom provider if configured (takes precedence over relay)
        agentConfiguration.llmProvider?.let { provider ->
            logger.d { "[LLM] Using custom provider" }
            val combinedPrompt = buildCombinedPrompt(effectiveSystemMessage, prompt)
            val custom = resolveCustomAttribution()
            val providerId = custom.providerId
            val via = custom.via
            val modelId = resolveCustomModelId()
            val startedEventId = emitStartedTelemetry(
                routingContext = routingContext,
                providerId = providerId,
                modelId = modelId,
                routingReason = CUSTOM_PROVIDER_ROUTING_REASON,
                via = via,
            )

            val startedAt = Clock.System.now()
            return try {
                val response = withContext(ioDispatcher) {
                    provider(combinedPrompt)
                }
                val latencyMs = elapsedMillisSince(startedAt)
                emitCompletedTelemetry(
                    routingContext = routingContext,
                    providerId = providerId,
                    modelId = modelId,
                    usage = TokenUsage(),
                    success = true,
                    startedAt = startedAt,
                    causedBy = startedEventId,
                    via = via,
                )
                LlmCallResult(
                    text = response,
                    providerId = providerId,
                    modelId = modelId,
                    routingReason = CUSTOM_PROVIDER_ROUTING_REASON,
                    latencyMs = latencyMs,
                    via = via,
                )
            } catch (cancellation: CancellationException) {
                // A custom provider is a prompt-in/text-out test seam that reports no
                // usage even on success, so there is no input floor to book here — only
                // the mechanical fix applies: settle the row, then propagate unchanged.
                emitCompletedTelemetry(
                    routingContext = routingContext,
                    providerId = providerId,
                    modelId = modelId,
                    usage = TokenUsage(),
                    success = false,
                    startedAt = startedAt,
                    errorType = CANCELLED_ERROR_TYPE,
                    causedBy = startedEventId,
                    via = via,
                )
                throw cancellation
            } catch (t: Throwable) {
                emitCompletedTelemetry(
                    routingContext = routingContext,
                    providerId = providerId,
                    modelId = modelId,
                    usage = TokenUsage(),
                    success = false,
                    startedAt = startedAt,
                    errorType = t::class.simpleName ?: "UnknownError",
                    causedBy = startedEventId,
                    via = via,
                    refusal = t.upstreamRefusal(),
                )
                throw t
            }
        }

        // No custom provider: an outbound transport is required. Resolve it
        // before any relay work or telemetry so an unconfigured agent fails
        // loudly instead of falling through to the direct-provider call.
        val client = upstreamLlmClient
            ?: throw MissingUpstreamLlmClientException(agentConfiguration.agentDefinition.name)

        val route = resolveRoute(client, systemPrompt, prompt, maxTokens, routingContext)
        return answer(route, prompt, temperature, maxTokens)
    }

    /**
     * One prompt answered in text under [route]: what [callDetailed] does once its route is
     * settled, and what a step does that opened a conversation its transport cannot carry
     * (AMPR-556), so that the route is resolved and recorded once either way.
     */
    internal suspend fun answer(
        route: ConversationRoute,
        prompt: String,
        temperature: Double = DEFAULT_TEMPERATURE,
        maxTokens: Int = DEFAULT_MAX_TOKENS,
    ): LlmCallResult {
        val exchange = exchange(
            route = route,
            messages = openingMessages(route.systemPrompt, prompt),
            temperature = temperature,
            maxTokens = maxTokens,
        )

        // A thinking model can spend the whole cap before it writes a word, so a reply with no
        // text may be a cut-off one too (AMPR-564).
        val text = exchange.completion.choices.firstOrNull()?.message?.content
            ?: throw if (exchange.finishReason == FinishReason.Length.value) {
                ReplyCutOffException(maxTokens)
            } else {
                IllegalStateException("No response from LLM")
            }

        return LlmCallResult(
            text = text,
            providerId = exchange.providerId,
            modelId = exchange.modelId,
            routingReason = exchange.routingReason,
            latencyMs = exchange.latencyMs,
            via = exchange.via,
            finishReason = exchange.finishReason,
        )
    }

    /**
     * Settles everything about a conversation with tools that must not change between its
     * turns (AMPR-556): the configuration the relay picks and the system message, both as
     * [callDetailed] would settle them for the opening [prompt].
     *
     * Null when the call would go through a custom [LlmProvider], which takes text and
     * returns text, or when there is no transport. Neither can carry a tool, and
     * [ConversationRoute.carriesTools] says the same of a transport that does not.
     */
    internal suspend fun openConversation(
        prompt: String,
        systemMessage: String = DEFAULT_SYSTEM_MESSAGE,
        maxTokens: Int = DEFAULT_MAX_TOKENS,
        routingContext: RoutingContext? = null,
    ): ConversationRoute? {
        if (agentConfiguration.llmProvider != null) return null
        val client = upstreamLlmClient ?: return null
        return resolveRoute(client, applyActivePrompt(systemMessage), prompt, maxTokens, routingContext)
    }

    /**
     * Makes one turn of a conversation with tools (AMPR-556), over the same provider-call
     * pair, pricing, refusal and cancellation as [callDetailed].
     *
     * Returns the assistant's message as it came. A turn that calls tools normally has no
     * text, so a reply with no content is not a failure here and the caller reads both.
     *
     * [tools] should be the same on every turn, the last included: a provider caches the
     * tools ahead of the messages. [mayCallTools] false keeps them declared and tells the
     * model to answer in text.
     *
     * @param messages The conversation after the system message, which [route] holds.
     */
    internal suspend fun converse(
        route: ConversationRoute,
        messages: List<ChatMessage>,
        tools: List<Tool>,
        maxTokens: Int = DEFAULT_MAX_TOKENS,
        mayCallTools: Boolean = true,
    ): ConversationTurn {
        val sent = listOf(systemMessageOf(route.systemPrompt)) + messages
        val exchange = exchange(
            route = route,
            messages = sent,
            temperature = DEFAULT_TEMPERATURE,
            maxTokens = maxTokens,
            tools = tools,
            toolChoice = if (mayCallTools) ToolChoice.Auto else ToolChoice.None,
        )
        val message = exchange.completion.choices.firstOrNull()?.message
            ?: throw IllegalStateException("No response from LLM")
        return ConversationTurn(
            message = message,
            finishReason = exchange.finishReason,
            inputTokens = exchange.usage.inputTokens ?: estimateRequestTokens(sent, tools),
            outputTokens = exchange.usage.outputTokens
                ?: estimateRequestTokens(listOf(message)),
        )
    }

    private fun systemMessageOf(systemPrompt: SystemPrompt): ChatMessage =
        ChatMessage(role = ChatRole.System, content = systemPrompt.text)

    private fun openingMessages(systemPrompt: SystemPrompt, prompt: String): List<ChatMessage> = listOf(
        systemMessageOf(systemPrompt),
        ChatMessage(role = ChatRole.User, content = prompt),
    )

    /** Picks the configuration a call opening with [prompt] is made under, and reads what serves it. */
    private suspend fun resolveRoute(
        client: UpstreamLlmClient,
        systemPrompt: SystemPrompt,
        prompt: String,
        maxTokens: Int,
        routingContext: RoutingContext?,
    ): ConversationRoute {
        // Probe the bound local engine (if any) so the relay's on-device
        // availability gate (AMPR-207/225) can see whether Rung 0 is usable
        // right now. Never overwrites a caller-supplied localCapacity.
        val dispatching = client as? DispatchingUpstreamLlmClient
        val probedLocalCapacity = dispatching?.probeLocalCapacity()
        fun RoutingContext.withProbedLocalCapacity(): RoutingContext =
            if (probedLocalCapacity != null && localCapacity == null) {
                copy(localCapacity = probedLocalCapacity)
            } else {
                this
            }

        // AMPR-545: the one place a hosted seat's declaration joins a call, so that no call
        // site can forget it. A call made with no context gets one, or it would route as
        // nobody's.
        val seatedRoutingContext = seat?.let { (routingContext ?: RoutingContext()).routedAs(it) } ?: routingContext

        // Thread per-agent rung floor into requirements before relay resolves.
        // Floors compose as the stricter of the two (AMPR-229): a call site asking
        // for FOUR through an agent declaring THREE stays at FOUR. Replacing the
        // call-site floor with the agent's would be a silent downgrade.
        // The standing floor is the seat's for this phase when its role declares one, and that
        // one alone may be lower than the agent's (AMPR-547): it replaces the agent's here and
        // never the call site's.
        val standingFloor = seat?.phases?.get(seatedRoutingContext?.phase)?.minimumRung
            ?: listOfNotNull(agentConfiguration.agentDefinition.minimumRung, seat?.minimumRung).maxOrNull()
        val effectiveRoutingContext = standingFloor?.let { rung ->
            seatedRoutingContext?.let { ctx ->
                val existing = ctx.requirements ?: CapabilityRequirement()
                val mergedRequirements = existing.copy(
                    minRung = existing.minRung?.let { maxOf(it, rung) } ?: rung,
                )
                ctx.copy(requirements = mergedRequirements).withProbedLocalCapacity()
            } ?: RoutingContext(requirements = CapabilityRequirement(minRung = rung)).withProbedLocalCapacity()
        } ?: seatedRoutingContext?.withProbedLocalCapacity()

        // Context-window fit (AMPR-374). With an engine bound, a small-window model is a
        // candidate, and the relay can only keep a prompt that will not fit away from it
        // if the requirement says how much room the prompt needs. This service is the one
        // place that knows the final system message, the prompt and the output budget, so
        // it widens an *existing* requirement here. It never creates one: a step with no
        // requirement is not eligible for the device, and sizing it would make it so.
        //
        // The input side is the engine's own count of the request it would be handed when
        // the engine can count (AMPR-460) — what it will send, framework turns included,
        // for an engine that counts requests (AMPR-462) — and the chars/4 estimate when it
        // cannot: the estimate undercounts digit-dense text, and a prompt admitted on an
        // undercount is one the model refuses mid-call.
        val fittedRoutingContext = if (probedLocalCapacity != null && effectiveRoutingContext?.requirements != null) {
            val inputTokens = dispatching?.countLocalTokens(openingMessages(systemPrompt, prompt))
                ?: PromptTokenEstimator.estimateInputTokens(listOf(systemPrompt.text, prompt))
            effectiveRoutingContext.withContextWindowFit(tokensNeeded = inputTokens + maxTokens)
        } else {
            effectiveRoutingContext
        }

        // Resolve configuration through CognitiveRelay if available
        val routingResolution = if (fittedRoutingContext != null) {
            agentConfiguration.cognitiveRelay?.resolveWithMetadata(
                context = fittedRoutingContext,
                fallbackConfiguration = agentConfiguration.aiConfiguration,
            ) ?: RoutingResolution.Success(
                configuration = agentConfiguration.aiConfiguration,
                reason = "agent_configuration",
            )
        } else {
            RoutingResolution.Success(
                configuration = agentConfiguration.aiConfiguration,
                reason = "agent_configuration",
            )
        }
        val effectiveConfig = when (routingResolution) {
            is RoutingResolution.Success -> routingResolution.configuration
            is RoutingResolution.FloorUnmet -> throw RoutingFloorUnmetException(
                requestedFloor = routingResolution.requestedFloor,
                bestAvailableRung = routingResolution.bestAvailableRung,
            )
        }
        return ConversationRoute(
            client = client,
            configuration = effectiveConfig,
            systemPrompt = systemPrompt,
            resolution = routingResolution,
            fittedContext = fittedRoutingContext,
            callerContext = routingContext,
        )
    }

    /**
     * Sends one request under [route] and settles its record: the one place a model call is
     * made, started and completed on the event stream, priced, and booked when it is refused
     * or cancelled.
     */
    private suspend fun exchange(
        route: ConversationRoute,
        messages: List<ChatMessage>,
        temperature: Double,
        maxTokens: Int,
        tools: List<Tool>? = null,
        toolChoice: ToolChoice? = null,
    ): Exchange {
        val client = route.client
        val effectiveConfig = route.configuration
        val routingResolution = route.resolution
        val routingContext = route.callerContext

        // The relay picked no model, so the configuration's ids are a placeholder until the
        // transport says what served (AMPR-503). Every row that would otherwise name them
        // carries this flag instead.
        val transportChoosesModel = routingResolution.transportChoosesModel

        // The route is read before the model: a configuration with backups settles which of
        // its configurations answers on the provider read, and the model, the wire id and the
        // record must all be that one's.
        val routeId = effectiveConfig.provider.id
        val model = effectiveConfig.model
        // The record names the maker and the route apart (AMPR-436): a Claude call through
        // a gateway is Anthropic's model via that gateway, priced under Anthropic, and the
        // gateway's id never lands in `providerId`. Direct, the two are the same id and
        // `via` stays null, which leaves a direct call's record exactly as it was.
        val resolved = attribution(route = routeId, model = model)

        val request = ChatCompletionRequest(
            // The route's own id for the model, which a gateway spells differently (AMPR-434).
            model = effectiveConfig.toClientModelId(),
            messages = messages,
            // Omitted, not defaulted, for models that 400 on any sampling parameter.
            temperature = temperature.takeIf { model.features.supportsSamplingParameters },
            // OpenAI's reasoning models (the o-series, GPT-5 onward) 400 on `max_tokens`,
            // and OpenAI deprecated it for `max_completion_tokens` on every model, so the
            // direct OpenAI route sends that instead (AMPR-501). Other routes keep
            // `max_tokens`: OpenRouter and Google's compatible endpoint document it.
            maxTokens = maxTokens.takeUnless { routeId == AIProvider_OpenAI.id },
            maxCompletionTokens = maxTokens.takeIf { routeId == AIProvider_OpenAI.id },
            // A thinking model spends its output cap on thought first (AMPR-488).
            reasoningEffort = ReasoningEffortPolicy.wireEffortFor(
                model = model,
                maxTokens = maxTokens,
                routingContext = route.fittedContext,
                route = routeId,
                carriesTools = !tools.isNullOrEmpty(),
            )?.let(::Effort),
            tools = tools,
            toolChoice = toolChoice,
        )

        // The started row names the *resolved* configuration, and only can: it is
        // published before the transport runs, so nothing has served the call yet.
        // Its completion may therefore name a different provider and model (AMPR-391),
        // which is why the pair is joined by this event's id on `caused_by` rather than
        // by provider+model equality.
        val startedEventId = emitStartedTelemetry(
            routingContext = routingContext,
            providerId = resolved.providerId,
            modelId = model.name,
            routingReason = routingResolution.reason,
            via = resolved.via,
            transportChoosesModel = transportChoosesModel,
        )

        val startedAt = Clock.System.now()
        // Held outside the `try` so the cancellation handler can tell "cancelled before
        // the provider answered" from "cancelled after it answered but before we settled"
        // — the latter has real actuals and must not be downgraded to an estimate.
        var upstreamCompletion: UpstreamCompletion? = null
        val upstream = try {
            withContext(ioDispatcher) {
                client.callWithPromptBoundary(request, effectiveConfig, route.systemPrompt)
                    .also { upstreamCompletion = it }
            }
        } catch (cancellation: CancellationException) {
            // AMPR-242: cancellation must still settle a cost record. `NonCancellable` is
            // what makes the write survive — without it every suspension point below
            // throws immediately on the cancelled Job and no row is ever inserted.
            withContext(NonCancellable) {
                // A transport that answered before the cancellation landed also said what
                // served it, so the row is booked against that rather than the request.
                val served = upstreamCompletion?.served
                emitCompletedTelemetry(
                    routingContext = routingContext,
                    providerId = served.providerIdOr(resolved.providerId),
                    modelId = served.modelIdOr(model.name),
                    usage = cancelledUsage(
                        providerId = served.providerIdOr(resolved.providerId),
                        modelId = served.modelIdOr(model.name),
                        messages = messages,
                        tools = tools,
                        completion = upstreamCompletion,
                    ),
                    success = false,
                    startedAt = startedAt,
                    errorType = CANCELLED_ERROR_TYPE,
                    causedBy = startedEventId,
                    servedLatencyMs = served?.latencyMs,
                    servedRoutingReason = served?.routingReason,
                    via = served.viaOr(resolved.via),
                    transportChoosesModel = transportChoosesModel && served == null,
                    finishReason = upstreamCompletion?.completion?.finishReason(),
                )
            }
            throw cancellation
        } catch (t: Throwable) {
            // Nothing served the call, so the only ids there are belong to the request.
            emitCompletedTelemetry(
                routingContext = routingContext,
                providerId = resolved.providerId,
                modelId = model.name,
                usage = TokenUsage(),
                success = false,
                startedAt = startedAt,
                errorType = t::class.simpleName ?: "UnknownError",
                causedBy = startedEventId,
                via = resolved.via,
                transportChoosesModel = transportChoosesModel,
                refusal = t.upstreamRefusal(),
            )
            throw t
        }
        val completion = upstream.completion
        val served = upstream.served
        val servedProviderId = served.providerIdOr(resolved.providerId)
        val servedModelId = served.modelIdOr(model.name)
        val servedVia = served.viaOr(resolved.via)
        val latencyMs = served?.latencyMs ?: elapsedMillisSince(startedAt)
        val finishReason = completion.finishReason()

        // Log token usage for monitoring
        completion.usage?.let { usage ->
            logger.d {
                "[LLM] Tokens - Prompt: ${usage.promptTokens}, " +
                    "Completion: ${usage.completionTokens}, " +
                    "Total: ${usage.totalTokens} (limit: $maxTokens)"
            }
        }

        val usage = servedUsage(
            served = served,
            providerId = servedProviderId,
            modelId = servedModelId,
            completion = completion,
        )

        emitCompletedTelemetry(
            routingContext = routingContext,
            providerId = servedProviderId,
            modelId = servedModelId,
            usage = usage,
            success = true,
            startedAt = startedAt,
            causedBy = startedEventId,
            servedLatencyMs = served?.latencyMs,
            servedRoutingReason = served?.routingReason,
            via = servedVia,
            transportChoosesModel = transportChoosesModel && served == null,
            finishReason = finishReason,
        )

        return Exchange(
            completion = completion,
            providerId = servedProviderId,
            modelId = servedModelId,
            routingReason = served?.routingReason ?: routingResolution.reason,
            latencyMs = latencyMs,
            via = servedVia,
            finishReason = finishReason,
            usage = usage,
        )
    }

    /**
     * Calls the LLM and parses the response as JSON, returning a structured result.
     *
     * The response is automatically cleaned (markdown code blocks removed) before parsing.
     *
     * @param prompt The user prompt to send
     * @param systemMessage Optional system message (defaults to JSON-focused message)
     * @param temperature Response randomness
     * @param maxTokens Maximum tokens in response
     * @param routingContext Optional routing context for CognitiveRelay-based model selection
     * @return LLMJsonResponse wrapping the parsed JSON
     */
    suspend fun callForJson(
        prompt: String,
        systemMessage: String = JSON_SYSTEM_MESSAGE,
        temperature: Double = DEFAULT_TEMPERATURE,
        maxTokens: Int = DEFAULT_MAX_TOKENS,
        routingContext: RoutingContext? = null,
    ): LLMJsonResponse {
        val result = callDetailed(
            prompt = prompt,
            systemMessage = systemMessage,
            temperature = temperature,
            maxTokens = maxTokens,
            routingContext = routingContext,
        )

        val cleanedResponse = LLMResponseParser.cleanJsonResponse(result.text)
        return LLMJsonResponse(rawJson = cleanedResponse, finishReason = result.finishReason)
    }

    /**
     * Calls the LLM expecting a JSON object response.
     *
     * @param prompt The user prompt to send
     * @param systemMessage Optional system message
     * @param temperature Response randomness
     * @param maxTokens Maximum tokens in response
     * @param routingContext Optional routing context for CognitiveRelay-based model selection
     * @return The parsed JsonObject
     * @throws IllegalStateException if response is not a valid JSON object
     */
    suspend fun callForJsonObject(
        prompt: String,
        systemMessage: String = JSON_SYSTEM_MESSAGE,
        temperature: Double = DEFAULT_TEMPERATURE,
        maxTokens: Int = DEFAULT_MAX_TOKENS,
        routingContext: RoutingContext? = null,
    ): JsonObject {
        return callForJson(prompt, systemMessage, temperature, maxTokens, routingContext).asObject()
    }

    /**
     * Calls the LLM expecting a JSON array response.
     *
     * @param prompt The user prompt to send
     * @param systemMessage Optional system message
     * @param temperature Response randomness
     * @param maxTokens Maximum tokens in response
     * @param routingContext Optional routing context for CognitiveRelay-based model selection
     * @return The parsed JsonArray
     * @throws IllegalStateException if response is not a valid JSON array
     */
    suspend fun callForJsonArray(
        prompt: String,
        systemMessage: String = JSON_SYSTEM_MESSAGE,
        temperature: Double = DEFAULT_TEMPERATURE,
        maxTokens: Int = DEFAULT_MAX_TOKENS,
        routingContext: RoutingContext? = null,
    ): JsonArray {
        return callForJson(prompt, systemMessage, temperature, maxTokens, routingContext).asArray()
    }

    /**
     * This context as a call made by [seat]: its declared execution through [withSeat], and
     * its id as the role a [RoutingRule.ByRole][link.socket.ampere.agents.domain.routing.RoutingRule.ByRole]
     * compares. Only routing reads the id; the role a prompt states is the caller's.
     */
    private fun RoutingContext.routedAs(seat: RoleConfig): RoutingContext =
        withSeat(seat).copy(agentRole = seat.id.value)

    /**
     * This context with its requirement widened to ask for at least [tokensNeeded] of
     * context window. A context with no requirement is returned unchanged, and a caller
     * that already asked for more room keeps its figure — the fit only ever raises.
     */
    private fun RoutingContext.withContextWindowFit(tokensNeeded: Int): RoutingContext {
        val existing = requirements ?: return this
        val asked = existing.minContextTokens
        return if (asked != null && asked >= tokensNeeded) {
            this
        } else {
            copy(requirements = existing.copy(minContextTokens = tokensNeeded))
        }
    }

    companion object {
        const val DEFAULT_TEMPERATURE = 0.3
        const val DEFAULT_MAX_TOKENS = 4000

        /**
         * `errorType` stamped on the [ProviderCallCompletedEvent] of a cancelled call.
         *
         * Fixed rather than derived from `Throwable::simpleName` because cancellation
         * arrives as several concrete types (`JobCancellationException`,
         * `TimeoutCancellationException`, a bare `CancellationException`) that all mean
         * the same thing to a cost consumer. Marks rows whose usage is an estimated
         * input floor rather than provider-reported actuals (AMPR-242).
         */
        const val CANCELLED_ERROR_TYPE = "Cancelled"

        /**
         * `routingReason` of a call served by a configured
         * [LlmProvider][link.socket.ampere.domain.llm.LlmProvider], which
         * short-circuits the relay.
         */
        const val CUSTOM_PROVIDER_ROUTING_REASON = "custom_provider"

        const val DEFAULT_SYSTEM_MESSAGE =
            "You are an autonomous agent component. Respond clearly and concisely."

        const val JSON_SYSTEM_MESSAGE =
            "You are an autonomous agent component. Respond only with valid JSON, no explanations or markdown."

        /**
         * Builds a combined prompt from system message and user prompt.
         *
         * Format:
         * ```
         * System: <system message>
         *
         * User: <user prompt>
         * ```
         *
         * @param systemMessage The system context message
         * @param prompt The user's prompt
         * @return Combined prompt string
         */
        fun buildCombinedPrompt(systemMessage: String, prompt: String): String {
            return """
                |System: $systemMessage
                |
                |User: $prompt
            """.trimMargin()
        }
    }

    /**
     * Emits the start row for a provider call, and returns its
     * [EventId] so the completion can name it as its `caused_by` — the join
     * `ArcTraceProjection.buildModelInvocations` pairs on now that a completion
     * may name a different provider and model than its start (AMPR-391). Null
     * when there is no door to publish through, in which case there is no pair
     * to join either.
     *
     * Runs under [NonCancellable] (AMPR-242). Every hop below this — [AgentEventApi.publish]
     * → `EventRepository.saveEvent` → `withContext(ioDispatcher)` — is a suspension point,
     * and `withContext` on an already-cancelled Job throws *without running its block*. A
     * cancellation arriving here would otherwise drop the start row that
     * `ArcTraceProjection.buildModelInvocations` correlates completions against.
     */
    private suspend fun emitStartedTelemetry(
        routingContext: RoutingContext?,
        providerId: String,
        modelId: String,
        routingReason: String,
        via: ProviderId?,
        transportChoosesModel: Boolean = false,
    ): EventId? {
        val publishingAgentId = eventApi?.agentId ?: return null
        val eventId = generateUUID("llm-start", publishingAgentId)
        withContext(NonCancellable) {
            eventApi.publish(
                ProviderCallStartedEvent(
                    eventId = eventId,
                    timestamp = Clock.System.now(),
                    eventSource = EventSource.Agent(publishingAgentId),
                    workflowId = routingContext?.workflowId,
                    agentId = routingContext?.agentId ?: publishingAgentId,
                    cognitivePhase = routingContext?.phase,
                    providerId = providerId,
                    modelId = modelId,
                    routingReason = routingReason,
                    via = via,
                    transportChoosesModel = transportChoosesModel,
                ),
                runId = routingContext?.workflowId,
            )
        }
        return eventId
    }

    /**
     * Emits the completion row for a provider call.
     *
     * Runs under [NonCancellable] for the same reason as [emitStartedTelemetry]: on the
     * success path the provider has already returned real tokens, so a cancellation
     * landing between the call returning and this write would lose a call that was
     * genuinely spent.
     */
    private suspend fun emitCompletedTelemetry(
        routingContext: RoutingContext?,
        providerId: String,
        modelId: String,
        usage: TokenUsage,
        success: Boolean,
        startedAt: kotlinx.datetime.Instant,
        errorType: String? = null,
        causedBy: EventId? = null,
        servedLatencyMs: Long? = null,
        servedRoutingReason: String? = null,
        via: ProviderId?,
        transportChoosesModel: Boolean = false,
        refusal: UpstreamRefusal? = null,
        finishReason: String? = null,
    ) {
        val publishingAgentId = eventApi?.agentId ?: return
        val completedAt = Clock.System.now()
        withContext(NonCancellable) {
            eventApi.publish(
                ProviderCallCompletedEvent(
                    eventId = generateUUID("llm-complete", publishingAgentId),
                    timestamp = completedAt,
                    eventSource = EventSource.Agent(publishingAgentId),
                    workflowId = routingContext?.workflowId,
                    agentId = routingContext?.agentId ?: publishingAgentId,
                    cognitivePhase = routingContext?.phase,
                    providerId = providerId,
                    modelId = modelId,
                    usage = usage,
                    latencyMs = servedLatencyMs ?: (completedAt - startedAt).inWholeMilliseconds,
                    success = success,
                    errorType = errorType,
                    servedRoutingReason = servedRoutingReason,
                    via = via,
                    transportChoosesModel = transportChoosesModel,
                    refusal = refusal,
                    seat = seat?.id?.value,
                    finishReason = finishReason,
                ),
                causedBy = causedBy,
                runId = routingContext?.workflowId,
            )
        }
    }

    private fun ChatCompletion.finishReason(): String? = choices.firstOrNull()?.finishReason?.value

    /**
     * The provider that served the call, or the one the request named when the
     * transport did not say (AMPR-391).
     */
    private fun ServedBy?.providerIdOr(requested: ProviderId): ProviderId = this?.providerId ?: requested

    /** The model that served the call, or the one the request named. */
    private fun ServedBy?.modelIdOr(requested: String): String = this?.modelId ?: requested

    /**
     * The route the transport said the call travelled, or the resolved configuration's
     * when it did not say — field by field, like every other [ServedBy] field (AMPR-436).
     */
    private fun ServedBy?.viaOr(requested: ProviderId?): ProviderId? = this?.via ?: requested

    /**
     * The maker and route a call to [model] over [route] is recorded under (AMPR-436): the
     * maker always, and the route only when it is not the maker's own endpoint.
     */
    private fun attribution(route: ProviderId, model: AIModel): Attribution =
        Attribution(
            providerId = model.makerId,
            via = route.takeIf { it != model.makerId },
        )

    /**
     * Token accounting and cost for a settled call, preferring what the
     * transport reported over what Ampere can derive (AMPR-391).
     *
     * Three sources, in order: the [ServedBy]'s own counts, then the
     * completion's, then nothing. Cost follows the same precedence and only
     * falls through to [enrichUsageWithEstimatedCost] — the bundled catalog —
     * when neither the transport nor the response priced the call. The catalog
     * can only price by *some* provider and model, and a consumer's proxy with
     * negotiated rates on a model Ampere does not ship knows a figure the
     * catalog cannot reconstruct.
     */
    private suspend fun servedUsage(
        served: ServedBy?,
        providerId: ProviderId,
        modelId: String,
        completion: ChatCompletion?,
    ): TokenUsage {
        val reported = served?.usage ?: TokenUsageExtractor.fromOpenAiUsage(completion?.usage)
        val reportedCost = served?.estimatedCostUsd ?: reported.estimatedCost

        return if (reportedCost != null) {
            reported.copy(estimatedCost = reportedCost)
        } else {
            enrichUsageWithEstimatedCost(
                providerId = providerId,
                modelId = modelId,
                usage = reported,
            )
        }
    }

    /**
     * Settles a cancelled call to the best actuals available (AMPR-242).
     *
     * If [completion] is non-null the provider did answer — cancellation merely landed
     * before the success-path write — so its reported counts are used verbatim, including
     * anything its [ServedBy] metered (AMPR-391). Otherwise the call is booked at its
     * honest floor: the input tokens the prompt demonstrably put on the wire, with zero
     * output.
     *
     * Output is `0` rather than `null` deliberately — [ProviderPricingCalculator] returns
     * `null` for a null count, which would silently drop the cost back to nothing.
     */
    private suspend fun cancelledUsage(
        providerId: String,
        modelId: String,
        messages: List<ChatMessage>,
        tools: List<Tool>?,
        completion: UpstreamCompletion?,
    ): TokenUsage {
        val reported = completion?.served?.usage
            ?: completion?.completion?.usage?.let(TokenUsageExtractor::fromOpenAiUsage)
        val usage = reported
            ?: TokenUsage(
                inputTokens = estimateRequestTokens(messages, tools.orEmpty()),
                outputTokens = 0,
            )
        val reportedCost = completion?.served?.estimatedCostUsd ?: usage.estimatedCost

        return if (reportedCost != null) {
            usage.copy(estimatedCost = reportedCost)
        } else {
            enrichUsageWithEstimatedCost(
                providerId = providerId,
                modelId = modelId,
                usage = usage,
            )
        }
    }

    private fun elapsedMillisSince(startedAt: kotlinx.datetime.Instant): Long =
        (Clock.System.now() - startedAt).inWholeMilliseconds

    /**
     * The call's whole system prompt: the active prompt, then [systemMessage].
     *
     * [systemMessage] always lands in the changing part, because it differs by call site, and
     * so does an active prompt that came as a bare string: only the stack that rendered a
     * prompt can say which of it lasts.
     */
    private fun applyActivePrompt(systemMessage: String): SystemPrompt {
        val activePrompt = (
            activeSystemPromptProvider?.invoke()
                ?: activePromptProvider?.invoke()?.let { SystemPrompt(stable = "", changing = it) }
            )
            ?.takeIf { it.text.isNotBlank() }
            ?: return SystemPrompt(stable = "", changing = systemMessage)
        return if (systemMessage.isBlank()) {
            activePrompt
        } else {
            activePrompt.copy(changing = "${activePrompt.changing}\n\n$systemMessage")
        }
    }

    private fun resolveCustomModelId(): String =
        runCatching { agentConfiguration.aiConfiguration.model.name }
            .getOrDefault("custom")

    /**
     * The configured maker and route, for a call a custom [LlmProvider] served. A
     * configuration that cannot name its provider records `"custom"`, as it always has.
     */
    private fun resolveCustomAttribution(): Attribution =
        runCatching {
            val configuration = agentConfiguration.aiConfiguration
            attribution(route = configuration.provider.id, model = configuration.model)
        }.getOrDefault(Attribution(providerId = "custom", via = null))

    /** One settled model call: the completion, and what the record says about it. */
    private data class Exchange(
        val completion: ChatCompletion,
        val providerId: ProviderId,
        val modelId: String,
        val routingReason: String,
        val latencyMs: Long,
        val via: ProviderId?,
        val finishReason: String?,
        val usage: TokenUsage,
    )

    /** A call's recorded maker and, when it was not the maker's own endpoint, its route. */
    private data class Attribution(
        val providerId: ProviderId,
        val via: ProviderId?,
    )

    internal suspend fun enrichUsageWithEstimatedCost(
        providerId: String,
        modelId: String,
        usage: TokenUsage,
        estimateUsd: suspend (providerId: String, modelId: String, usage: TokenUsage) -> Double? =
            { estimateProviderId, estimateModelId, estimateUsage ->
                ProviderPricingCalculator.estimateUsd(
                    providerId = estimateProviderId,
                    modelId = estimateModelId,
                    inputTokens = estimateUsage.inputTokens,
                    outputTokens = estimateUsage.outputTokens,
                    cacheReadInputTokens = estimateUsage.cacheReadInputTokens,
                    cacheWriteInputTokens = estimateUsage.cacheWriteInputTokens,
                )
            },
    ): TokenUsage {
        val bundledEstimatedCost = runCatching {
            estimateUsd(providerId, modelId, usage)
        }.getOrElse { error ->
            logger.w(error) {
                "[LLM] Failed to resolve bundled pricing for $providerId/$modelId"
            }
            null
        }

        return if (bundledEstimatedCost != null) {
            usage.copy(estimatedCost = bundledEstimatedCost)
        } else {
            usage
        }
    }
}

/**
 * Wrapper for a parsed LLM JSON response with convenient accessors.
 *
 * @property rawJson The cleaned JSON string
 * @property finishReason Why the model stopped writing; see [LlmCallResult.finishReason]
 */
class LLMJsonResponse(
    val rawJson: String,
    val finishReason: String? = null,
) {

    /**
     * What [parse] makes of [rawJson]. When it throws and the reply was cut off, the throw is a
     * [ReplyCutOffException] naming [maxTokens], the cap the call was made with: the parser's
     * own complaint describes where the text stopped, not why.
     */
    internal inline fun <T> parseOrCutOff(maxTokens: Int, parse: (String) -> T): T =
        try {
            parse(rawJson)
        } catch (e: Exception) {
            throw if (finishReason == FinishReason.Length.value) ReplyCutOffException(maxTokens, e) else e
        }

    /**
     * Parses the response as a JsonObject.
     *
     * @throws IllegalStateException if response is not a valid JSON object
     */
    fun asObject(): JsonObject = LLMResponseParser.parseJsonObject(rawJson)

    /**
     * Parses the response as a JsonArray.
     *
     * @throws IllegalStateException if response is not a valid JSON array
     */
    fun asArray(): JsonArray = LLMResponseParser.parseJsonArray(rawJson)

    /**
     * Attempts to parse as JsonObject, returning null on failure.
     */
    fun asObjectOrNull(): JsonObject? = runCatching { asObject() }.getOrNull()

    /**
     * Attempts to parse as JsonArray, returning null on failure.
     */
    fun asArrayOrNull(): JsonArray? = runCatching { asArray() }.getOrNull()
}

/**
 * A reply the model did not finish, because it reached the call's output cap of [maxTokens]
 * (AMPR-564). Raised only when what did arrive could not be used.
 */
internal class ReplyCutOffException(
    val maxTokens: Int,
    cause: Throwable? = null,
) : IllegalStateException("the reply was cut off at its cap of $maxTokens tokens", cause)
