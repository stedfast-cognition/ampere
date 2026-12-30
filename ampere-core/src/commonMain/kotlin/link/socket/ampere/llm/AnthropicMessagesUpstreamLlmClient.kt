package link.socket.ampere.llm

import com.aallam.openai.api.chat.ChatChoice
import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.chat.FunctionCall
import com.aallam.openai.api.chat.ToolCall
import com.aallam.openai.api.chat.ToolChoice
import com.aallam.openai.api.chat.ToolId
import com.aallam.openai.api.core.FinishReason
import com.aallam.openai.api.core.Usage
import com.aallam.openai.api.model.ModelId
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlinx.datetime.Clock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import link.socket.ampere.agents.domain.cognition.SystemPrompt
import link.socket.ampere.agents.domain.reasoning.AgentLLMService
import link.socket.ampere.agents.domain.reasoning.TokenUsageExtractor
import link.socket.ampere.api.AmpereStableApi
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic

/**
 * A chat transport that reaches a Claude model through Anthropic's own Messages
 * API, `POST /v1/messages` (AMPR-563).
 *
 * Anthropic's OpenAI-compatible endpoint ignores `reasoning_effort` and does not
 * support prompt caching, so neither an effort nor a cache breakpoint can reach
 * a Claude model through it. This class is one Ktor POST that carries both, and
 * translates the request and the reply so that callers keep the
 * [ChatCompletion] contract they read from every other transport.
 *
 * The request:
 * - system messages become the top-level `system`, joined by a newline when
 *   there are several;
 * - `max_tokens` is the request's cap under either of its names, or
 *   [AgentLLMService.DEFAULT_MAX_TOKENS] when it has none, because this API
 *   requires one;
 * - `reasoningEffort` becomes `output_config.effort`;
 * - `temperature` (at most 1, this API's limit), `top_p` and `stop` are carried
 *   when set;
 * - each function in `tools` is declared under its own name with its parameters as
 *   the `input_schema`, and `tool_choice` is carried when set (AMPR-556);
 * - an assistant message's tool calls become `tool_use` blocks after its text, and
 *   the tool messages answering them become `tool_result` blocks of one user
 *   message, because this API wants every answer in the message after the calls.
 *
 * The reply:
 * - the `text` blocks joined are the message's content, and `thinking` blocks
 *   are skipped. No `text` block at all leaves the content null;
 * - each `tool_use` block becomes one of the message's tool calls;
 * - `stop_reason` becomes the finish reason of the same meaning. `refusal`
 *   becomes `content_filter`: the model declined this one prompt, in an
 *   HTTP 200, which is not an [UpstreamRefusal] of the account;
 * - the input count includes both cache counts, which this API reports apart.
 *
 * An error status that speaks for the account is thrown as an
 * [UpstreamRefusedException] whose code is the error's `type`. Any other error
 * status is an [IllegalStateException].
 *
 * ## Caching the system prompt
 *
 * [callWithPromptBoundary] sends the two parts of the system prompt as two
 * blocks with the cache breakpoint on the first. Changing the effort from one
 * call to the next can invalidate what was cached: always the messages, and on
 * some models the system prompt too. Calls that differ in effort may therefore
 * not share a cached system prompt.
 *
 * ## What it does not carry
 *
 * Streaming, and the thinking of an earlier turn: the [ChatMessage] a caller sends
 * back has no place for a `thinking` block, so a replayed tool call goes without the
 * one it came with. A message this class cannot translate (an image, a tool's result
 * that names no call) throws before anything is sent, rather than reaching the model
 * with a part missing.
 *
 * [BundledUpstreamLlmClient] sends its Anthropic calls through this class. Used
 * directly, it carries configurations on the `anthropic` route only; any other
 * is an [IllegalArgumentException].
 *
 * @param httpClient The client to POST with. Its timeouts and retries are the
 *   caller's. Tests pass one over a mock engine.
 */
@AmpereStableApi
class AnthropicMessagesUpstreamLlmClient(
    private val httpClient: HttpClient,
) : UpstreamLlmClient {

    /**
     * Over the platform's discovered engine, with the timeouts and the retry on a
     * 429 that the bundled client uses for every other provider.
     */
    constructor() : this(HttpClient { installBundledDefaults() })

    override suspend fun call(
        request: ChatCompletionRequest,
        configuration: AIConfiguration,
    ): ChatCompletion = callDetailed(request, configuration).completion

    override suspend fun callDetailed(
        request: ChatCompletionRequest,
        configuration: AIConfiguration,
    ): UpstreamCompletion = send(request, configuration, boundary = null)

    override suspend fun callWithPromptBoundary(
        request: ChatCompletionRequest,
        configuration: AIConfiguration,
        systemPrompt: SystemPrompt,
    ): UpstreamCompletion = send(request, configuration, boundary = systemPrompt)

    override suspend fun carriesTools(configuration: AIConfiguration): Boolean =
        configuration.provider.id == AIProvider_Anthropic.id

    private suspend fun send(
        request: ChatCompletionRequest,
        configuration: AIConfiguration,
        boundary: SystemPrompt?,
    ): UpstreamCompletion {
        // The route first: a configuration with backups decides which of its
        // configurations answers when its provider is read.
        val provider = configuration.provider
        require(provider.id == AIProvider_Anthropic.id) {
            "AnthropicMessagesUpstreamLlmClient carries Anthropic configurations only; got provider '${provider.id}'"
        }
        val model = configuration.model

        val body = requestBody(request, boundary)
        val response = httpClient.post(MESSAGES_URL) {
            header(API_KEY_HEADER, provider.apiToken)
            header(VERSION_HEADER, API_VERSION)
            contentType(ContentType.Application.Json)
            setBody(MessagesJson.encodeToString(JsonObject.serializer(), body))
        }
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) {
            val status = response.status.value
            val message = "Anthropic answered $status: ${text.take(ERROR_BODY_PREVIEW)}"
            throw refusalForStatus(status, errorType(text))
                ?.let { UpstreamRefusedException(refusal = it, message = message) }
                ?: IllegalStateException(message)
        }

        val envelope = MessagesJson.parseToJsonElement(text).jsonObject
        val usage = (envelope["usage"] as? JsonObject)?.let(TokenUsageExtractor::fromAnthropicUsageObject)
        val completion = ChatCompletion(
            id = envelope.string("id").orEmpty(),
            // The reply carries no timestamp of its own.
            created = Clock.System.now().epochSeconds,
            model = envelope.string("model")?.let(::ModelId) ?: request.model,
            choices = listOf(
                ChatChoice(
                    index = 0,
                    message = ChatMessage(
                        role = ChatRole.Assistant,
                        content = replyText(envelope),
                        toolCalls = replyToolCalls(envelope),
                    ),
                    finishReason = envelope.string("stop_reason")?.let(::finishReason),
                ),
            ),
            usage = usage?.let {
                Usage(
                    promptTokens = it.inputTokens,
                    completionTokens = it.outputTokens,
                    totalTokens = it.inputTokens?.plus(it.outputTokens ?: 0),
                )
            },
        )
        return UpstreamCompletion(
            completion = completion,
            // The configuration's name for the model, not the reply's: an alias is
            // answered under its dated id, which no catalog or price row holds.
            served = ServedBy(providerId = model.makerId, modelId = model.name, usage = usage),
        )
    }

    internal companion object {
        private const val MESSAGES_URL = "https://api.anthropic.com/v1/messages"
        private const val API_KEY_HEADER = "x-api-key"
        private const val VERSION_HEADER = "anthropic-version"

        /**
         * Pinned: version `2026-10-21` answers 400 to a `temperature` on any model,
         * and Ampere sends one to the models before Opus 4.7.
         */
        private const val API_VERSION = "2023-06-01"
        private const val MAX_TEMPERATURE = 1.0
        private const val ERROR_BODY_PREVIEW = 200

        /** The role newer OpenAI models give a system message; the client has no constant for it. */
        private const val DEVELOPER_ROLE = "developer"

        private const val TOO_MANY_REQUESTS = 429
        private const val MAX_RETRIES = 3
        private val MAX_RETRY_DELAY = 60.seconds
        private val SOCKET_TIMEOUT = 1.hours

        private val MessagesJson = Json { ignoreUnknownKeys = true }

        /** What a function that declares no parameters is offered with: the API requires a schema. */
        private val EMPTY_SCHEMA = buildJsonObject { put("type", "object") }

        /**
         * What the openai-client does for the bundled client's other providers. An
         * engine left to its own defaults gives up on a silent socket within seconds,
         * and a non-streaming reply is silent until the model has finished thinking.
         */
        internal fun HttpClientConfig<*>.installBundledDefaults() {
            install(HttpTimeout) {
                socketTimeoutMillis = SOCKET_TIMEOUT.inWholeMilliseconds
            }
            install(HttpRequestRetry) {
                maxRetries = MAX_RETRIES
                retryIf { _, response -> response.status.value == TOO_MANY_REQUESTS }
                exponentialDelay(maxDelayMs = MAX_RETRY_DELAY.inWholeMilliseconds)
            }
        }

        private fun requestBody(request: ChatCompletionRequest, boundary: SystemPrompt?): JsonObject {
            val (system, conversation) = request.messages.partition { it.isSystem() }

            return buildJsonObject {
                put("model", request.model.id)
                put(
                    "max_tokens",
                    request.maxTokens ?: request.maxCompletionTokens ?: AgentLLMService.DEFAULT_MAX_TOKENS,
                )
                putSystem(text = system.joinToString("\n") { it.content.orEmpty() }, boundary = boundary)
                putJsonArray("messages") {
                    addConversation(conversation)
                }
                putTools(request)
                request.reasoningEffort?.let { effort ->
                    putJsonObject("output_config") { put("effort", effort.id) }
                }
                request.temperature?.let { put("temperature", it.coerceAtMost(MAX_TEMPERATURE)) }
                request.topP?.let { put("top_p", it) }
                request.stop?.takeIf { it.isNotEmpty() }?.let { stop ->
                    putJsonArray("stop_sequences") { stop.forEach { add(it) } }
                }
            }
        }

        /**
         * The system prompt: one string, or blocks with a cache breakpoint when
         * [boundary] has a stable part.
         *
         * The API refuses a text block with nothing but whitespace in it, so a part
         * that is blank stays attached to the other one instead of being trimmed away.
         * The boundary is a hint about the request: one that does not describe
         * [text] is dropped, and the request is sent as it is.
         */
        private fun JsonObjectBuilder.putSystem(text: String, boundary: SystemPrompt?) {
            if (text.isBlank()) return
            if (boundary == null || boundary.stable.isBlank() || boundary.text != text) {
                put("system", text)
                return
            }
            val changing = boundary.changing.takeIf { it.isNotBlank() }
            putJsonArray("system") {
                addJsonObject {
                    put("type", "text")
                    put("text", if (changing == null) text else boundary.stable)
                    putJsonObject("cache_control") { put("type", "ephemeral") }
                }
                if (changing != null) {
                    addJsonObject {
                        put("type", "text")
                        put("text", changing)
                    }
                }
            }
        }

        private fun ChatMessage.isSystem(): Boolean = role == ChatRole.System || role.role == DEVELOPER_ROLE

        /** The conversation in this API's shape, with each run of tool messages as one user message. */
        private fun JsonArrayBuilder.addConversation(conversation: List<ChatMessage>) {
            var index = 0
            while (index < conversation.size) {
                val message = conversation[index]
                if (message.role != ChatRole.Tool) {
                    addMessage(message)
                    index++
                    continue
                }
                val results = conversation.drop(index).takeWhile { it.role == ChatRole.Tool }
                addJsonObject {
                    put("role", ChatRole.User.role)
                    putJsonArray("content") { results.forEach { addToolResult(it) } }
                }
                index += results.size
            }
        }

        private fun JsonArrayBuilder.addMessage(message: ChatMessage) {
            val role = message.role
            val calls = message.toolCalls.orEmpty()
            require(role == ChatRole.Assistant || (role == ChatRole.User && calls.isEmpty())) {
                "AnthropicMessagesUpstreamLlmClient cannot carry this message; got role '${role.role}'"
            }
            addJsonObject {
                put("role", role.role)
                if (calls.isEmpty()) {
                    put("content", message.content.orEmpty())
                    return@addJsonObject
                }
                putJsonArray("content") {
                    // The API refuses a blank text block, and a turn that only calls tools has no text.
                    message.content?.takeIf { it.isNotBlank() }?.let { text ->
                        addJsonObject {
                            put("type", "text")
                            put("text", text)
                        }
                    }
                    calls.forEach { addToolUse(it) }
                }
            }
        }

        private fun JsonArrayBuilder.addToolUse(call: ToolCall) {
            require(call is ToolCall.Function) { "AnthropicMessagesUpstreamLlmClient carries function calls only" }
            addJsonObject {
                put("type", "tool_use")
                put("id", call.id.id)
                put("name", call.function.name)
                // `input` has to be an object, and arguments the model wrote need not be one.
                put("input", call.function.argumentsOrNull?.let(::objectOrNull) ?: JsonObject(emptyMap()))
            }
        }

        private fun JsonArrayBuilder.addToolResult(message: ChatMessage) {
            val answers = requireNotNull(message.toolCallId) {
                "AnthropicMessagesUpstreamLlmClient cannot carry a tool message that names no call"
            }
            addJsonObject {
                put("type", "tool_result")
                put("tool_use_id", answers.id)
                put("content", message.content.orEmpty())
            }
        }

        private fun JsonObjectBuilder.putTools(request: ChatCompletionRequest) {
            val tools = request.tools?.takeIf { it.isNotEmpty() } ?: return
            putJsonArray("tools") {
                tools.forEach { tool ->
                    addJsonObject {
                        put("name", tool.function.name)
                        tool.function.description?.let { put("description", it) }
                        put("input_schema", tool.function.parameters?.schema ?: EMPTY_SCHEMA)
                    }
                }
            }
            request.toolChoice?.let { choice ->
                putJsonObject("tool_choice") {
                    when (choice) {
                        is ToolChoice.Named -> {
                            put("type", "tool")
                            choice.function?.name?.let { put("name", it) }
                        }
                        // `required` is the one mode this API has another word for.
                        is ToolChoice.Mode -> put("type", if (choice.value == "required") "any" else choice.value)
                    }
                }
            }
        }

        private fun objectOrNull(text: String): JsonObject? =
            runCatching { MessagesJson.parseToJsonElement(text) as? JsonObject }.getOrNull()

        /** The `text` blocks joined as they are, or null when the reply has none. */
        private fun replyText(envelope: JsonObject): String? =
            (envelope["content"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.filter { it.string("type") == "text" }
                ?.mapNotNull { it.string("text") }
                ?.takeIf { it.isNotEmpty() }
                ?.joinToString("")

        /** The `tool_use` blocks as tool calls, or null when the reply makes none. */
        private fun replyToolCalls(envelope: JsonObject): List<ToolCall>? =
            (envelope["content"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.filter { it.string("type") == "tool_use" }
                ?.map { block ->
                    ToolCall.Function(
                        id = ToolId(block.string("id").orEmpty()),
                        function = FunctionCall(
                            nameOrNull = block.string("name"),
                            argumentsOrNull = (block["input"] ?: JsonObject(emptyMap())).toString(),
                        ),
                    )
                }
                ?.takeIf { it.isNotEmpty() }

        /** A reason with no counterpart keeps its own name rather than passing for a finished reply. */
        private fun finishReason(stopReason: String): FinishReason = when (stopReason) {
            "end_turn", "stop_sequence" -> FinishReason.Stop
            "max_tokens", "model_context_window_exceeded" -> FinishReason.Length
            "tool_use" -> FinishReason.ToolCalls
            "refusal" -> FinishReason.ContentFilter
            else -> FinishReason(stopReason)
        }

        /** `error.type` of an error body, or null for a body that is not the documented shape. */
        private fun errorType(body: String): String? = runCatching {
            (MessagesJson.parseToJsonElement(body).jsonObject["error"] as? JsonObject)?.string("type")
        }.getOrNull()

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    }
}
