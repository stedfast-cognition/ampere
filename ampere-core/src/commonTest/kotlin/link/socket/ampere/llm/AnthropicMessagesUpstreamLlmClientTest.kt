package link.socket.ampere.llm

import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.chat.Effort
import com.aallam.openai.api.chat.FunctionCall
import com.aallam.openai.api.chat.ImagePart
import com.aallam.openai.api.chat.TextPart
import com.aallam.openai.api.chat.Tool
import com.aallam.openai.api.chat.ToolCall
import com.aallam.openai.api.chat.ToolChoice
import com.aallam.openai.api.chat.ToolId
import com.aallam.openai.api.core.FinishReason
import com.aallam.openai.api.core.Parameters
import com.aallam.openai.api.core.Usage
import com.aallam.openai.api.model.ModelId
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import link.socket.ampere.agents.config.AgentConfiguration
import link.socket.ampere.agents.domain.cognition.SystemPrompt
import link.socket.ampere.agents.domain.reasoning.AgentLLMService
import link.socket.ampere.api.model.TokenUsage
import link.socket.ampere.domain.agent.bundled.WriteCodeAgent
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.model.AIModel_Gemini
import link.socket.ampere.domain.ai.model.AIModel_OpenAI
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.domain.ai.provider.AIProvider_Google
import link.socket.ampere.domain.ai.provider.AIProvider_OpenAI
import link.socket.ampere.domain.ai.provider.AIProvider_OpenRouter
import link.socket.ampere.llm.AnthropicMessagesUpstreamLlmClient.Companion.installBundledDefaults

/** The Messages API transport (AMPR-563) over a mock engine: `POST /v1/messages`, version `2023-06-01`. */
class AnthropicMessagesUpstreamLlmClientTest {

    private val direct = AIConfiguration_Default(AIProvider_Anthropic, AIModel_Claude.Sonnet_5_5)

    private val request = ChatCompletionRequest(
        model = ModelId("claude-sonnet-5-5"),
        messages = listOf(
            ChatMessage(role = ChatRole.System, content = "Be brief."),
            ChatMessage(role = ChatRole.User, content = "Hello"),
        ),
        maxTokens = 500,
        reasoningEffort = Effort("low"),
    )

    private fun reply(
        content: String = """[{ "type": "text", "text": "Hi there" }]""",
        stopReason: String = "end_turn",
        usage: String = """{ "input_tokens": 9, "output_tokens": 3 }""",
    ) = """
        {
          "id": "msg_123",
          "type": "message",
          "role": "assistant",
          "model": "claude-sonnet-5-5",
          "content": $content,
          "stop_reason": "$stopReason",
          "stop_sequence": null,
          "usage": $usage
        }
    """.trimIndent()

    private fun error(type: String) =
        """{ "type": "error", "error": { "type": "$type", "message": "no" }, "request_id": "req_1" }"""

    private class Captured {
        var calls = 0
        var body: JsonObject? = null
        var headers: Headers? = null
        var url: String? = null

        val sent: JsonObject get() = assertNotNull(body)
    }

    private fun client(
        captured: Captured = Captured(),
        status: HttpStatusCode = HttpStatusCode.OK,
        body: String = reply(),
    ): AnthropicMessagesUpstreamLlmClient {
        val engine = MockEngine { call ->
            captured.calls++
            captured.url = call.url.toString()
            captured.headers = call.headers
            captured.body = Json.parseToJsonElement(call.body.toByteArray().decodeToString()).jsonObject
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        return AnthropicMessagesUpstreamLlmClient(HttpClient(engine))
    }

    // The request.

    @Test
    fun `the request is posted to the messages api in its own shape`() = runTest {
        val captured = Captured()

        client(captured).callDetailed(request, direct)

        assertEquals("https://api.anthropic.com/v1/messages", captured.url)
        assertEquals("2023-06-01", captured.headers?.get("anthropic-version"))
        assertEquals(AIProvider_Anthropic.apiToken, captured.headers?.get("x-api-key"))
        assertNull(captured.headers?.get(HttpHeaders.Authorization))
        assertEquals(
            Json.parseToJsonElement(
                """
                {
                  "model": "claude-sonnet-5-5",
                  "max_tokens": 500,
                  "system": "Be brief.",
                  "messages": [{ "role": "user", "content": "Hello" }],
                  "output_config": { "effort": "low" }
                }
                """.trimIndent(),
            ),
            captured.sent,
        )
    }

    @Test
    fun `sampling parameters and stop sequences are carried when the request has them`() = runTest {
        val captured = Captured()

        client(captured).callDetailed(
            request.copy(temperature = 0.3, topP = 0.9, stop = listOf("END"), reasoningEffort = null),
            direct,
        )

        assertEquals(JsonPrimitive(0.3), captured.sent["temperature"])
        assertEquals(JsonPrimitive(0.9), captured.sent["top_p"])
        assertEquals(listOf("END"), captured.sent.getValue("stop_sequences").jsonArray.map { it.jsonPrimitive.content })
        assertFalse("output_config" in captured.sent)
    }

    @Test
    fun `a temperature over this api's limit is lowered to it`() = runTest {
        val captured = Captured()

        client(captured).callDetailed(request.copy(temperature = 1.7), direct)

        assertEquals(JsonPrimitive(1.0), captured.sent["temperature"])
    }

    @Test
    fun `the cap is read under either name and defaulted when there is none`() = runTest {
        val captured = Captured()
        val client = client(captured)

        client.callDetailed(request.copy(maxTokens = null, maxCompletionTokens = 700), direct)
        assertEquals(JsonPrimitive(700), captured.sent["max_tokens"])

        client.callDetailed(request.copy(maxTokens = null), direct)
        assertEquals(JsonPrimitive(AgentLLMService.DEFAULT_MAX_TOKENS), captured.sent["max_tokens"])
    }

    @Test
    fun `several system messages are joined and none leaves the field out`() = runTest {
        val captured = Captured()
        val client = client(captured)
        val user = ChatMessage(role = ChatRole.User, content = "Hello")

        client.callDetailed(
            request.copy(
                messages = listOf(
                    ChatMessage(role = ChatRole.System, content = "One."),
                    user,
                    ChatMessage(role = ChatRole.System, content = "Two."),
                ),
            ),
            direct,
        )
        assertEquals(JsonPrimitive("One.\nTwo."), captured.sent["system"])
        assertEquals(1, captured.sent.getValue("messages").jsonArray.size)

        client.callDetailed(request.copy(messages = listOf(user)), direct)
        assertFalse("system" in captured.sent)
    }

    @Test
    fun `a request it cannot carry whole is refused before anything is sent`() = runTest {
        val captured = Captured()
        val client = client(captured)
        val image = ChatMessage(
            role = ChatRole.User,
            content = listOf(TextPart("What is this?"), ImagePart("https://example.com/a.png")),
        )

        // A tool's result that names no call.
        assertFailsWith<IllegalArgumentException> {
            client.call(request.copy(messages = listOf(ChatMessage(role = ChatRole.Tool, content = "3"))), direct)
        }
        assertFailsWith<IllegalStateException> { client.call(request.copy(messages = listOf(image)), direct) }
        assertFailsWith<IllegalArgumentException> {
            client.call(request, AIConfiguration_Default(AIProvider_OpenRouter, AIModel_Claude.Sonnet_5_5))
        }
        assertEquals(0, captured.calls)
    }

    @Test
    fun `tools and the calls and results of earlier turns are carried in this API's shape`() = runTest {
        val captured = Captured()
        fun call(id: String, arguments: String) = ToolCall.Function(ToolId(id), FunctionCall("look", arguments))

        client(captured).callDetailed(
            request.copy(
                messages = listOf(
                    ChatMessage(role = ChatRole.User, content = "Hello"),
                    ChatMessage(
                        role = ChatRole.Assistant,
                        content = null as String?,
                        toolCalls = listOf(call("t1", """{"at":"a"}"""), call("t2", "not json")),
                    ),
                    ChatMessage(role = ChatRole.Tool, content = "one", toolCallId = ToolId("t1")),
                    ChatMessage(role = ChatRole.Tool, content = "two", toolCallId = ToolId("t2")),
                ),
                tools = listOf(
                    Tool.function(
                        name = "look",
                        description = "Looks.",
                        parameters = Parameters(Json.parseToJsonElement("""{"type":"object","properties":{}}""")),
                    ),
                ),
                toolChoice = ToolChoice.None,
            ),
            direct,
        )

        assertEquals(
            Json.parseToJsonElement(
                """[{"name":"look","description":"Looks.","input_schema":{"type":"object","properties":{}}}]""",
            ),
            captured.sent["tools"],
        )
        assertEquals(Json.parseToJsonElement("""{"type":"none"}"""), captured.sent["tool_choice"])
        assertEquals(
            Json.parseToJsonElement(
                """
                [
                  { "role": "user", "content": "Hello" },
                  { "role": "assistant", "content": [
                    { "type": "tool_use", "id": "t1", "name": "look", "input": { "at": "a" } },
                    { "type": "tool_use", "id": "t2", "name": "look", "input": {} }
                  ] },
                  { "role": "user", "content": [
                    { "type": "tool_result", "tool_use_id": "t1", "content": "one" },
                    { "type": "tool_result", "tool_use_id": "t2", "content": "two" }
                  ] }
                ]
                """.trimIndent(),
            ),
            captured.sent["messages"],
        )
    }

    // The reply.

    @Test
    fun `tool use blocks come back as tool calls`() = runTest {
        val content = """
            [
              { "type": "thinking", "thinking": "Hm.", "signature": "s" },
              { "type": "tool_use", "id": "t1", "name": "look", "input": { "at": "a" } }
            ]
        """.trimIndent()

        val answered = client(body = reply(content = content, stopReason = "tool_use")).call(request, direct)
        val choice = answered.choices.single()

        assertNull(choice.message.content)
        assertEquals(
            listOf<ToolCall>(ToolCall.Function(ToolId("t1"), FunctionCall("look", """{"at":"a"}"""))),
            choice.message.toolCalls,
        )
        assertEquals(FinishReason.ToolCalls, choice.finishReason)
        assertNull(client().call(request, direct).choices.single().message.toolCalls)
    }

    @Test
    fun `each bundled transport says which routes carry tools`() = runTest {
        val openAi = AIConfiguration_Default(AIProvider_OpenAI, AIModel_OpenAI.GPT_6_Luna)
        val gemini = AIConfiguration_Default(AIProvider_Google, AIModel_Gemini.Flash_3_8)

        assertTrue(BundledUpstreamLlmClient.carriesTools(direct))
        assertTrue(BundledUpstreamLlmClient.carriesTools(openAi))
        assertFalse(BundledUpstreamLlmClient.carriesTools(gemini))

        val gateway = OpenRouterUpstreamLlmClient()
        fun routed(model: AIModel) = AIConfiguration_Default(AIProvider_OpenRouter, model)
        assertTrue(gateway.carriesTools(routed(AIModel_OpenAI.GPT_6_Luna)))
        assertFalse(gateway.carriesTools(routed(AIModel_Gemini.Flash_3_8)))
        assertFalse(gateway.carriesTools(openAi))
    }

    @Test
    fun `the text blocks are joined and thinking is skipped`() = runTest {
        val content = """
            [
              { "type": "thinking", "thinking": "Let me see.", "signature": "s" },
              { "type": "text", "text": "Hi " },
              { "type": "text", "text": "there" }
            ]
        """.trimIndent()

        val completion = client(body = reply(content = content)).call(request, direct)

        assertEquals("msg_123", completion.id)
        assertEquals("claude-sonnet-5-5", completion.model.id)
        val message = completion.choices.single().message
        assertEquals(ChatRole.Assistant, message.role)
        assertEquals("Hi there", message.content)
    }

    @Test
    fun `a reply with no text block has no content`() = runTest {
        val thinking = """[{ "type": "thinking", "thinking": "", "signature": "s" }]"""

        listOf(thinking, "[]").forEach { content ->
            val completion = client(body = reply(content = content, stopReason = "max_tokens")).call(request, direct)

            assertNull(completion.choices.single().message.content)
            assertEquals(FinishReason.Length, completion.choices.single().finishReason)
        }
    }

    @Test
    fun `each stop reason has the finish reason of the same meaning`() = runTest {
        mapOf(
            "end_turn" to FinishReason.Stop,
            "stop_sequence" to FinishReason.Stop,
            "max_tokens" to FinishReason.Length,
            "model_context_window_exceeded" to FinishReason.Length,
            "tool_use" to FinishReason.ToolCalls,
            "refusal" to FinishReason.ContentFilter,
            "pause_turn" to FinishReason("pause_turn"),
        ).forEach { (stopReason, expected) ->
            val completion = client(body = reply(stopReason = stopReason)).call(request, direct)

            assertEquals(expected, completion.choices.single().finishReason, stopReason)
        }
    }

    @Test
    fun `input counts both cache counts and each is reported`() = runTest {
        val usage = """
            {
              "input_tokens": 100,
              "cache_read_input_tokens": 1800,
              "cache_creation_input_tokens": 64,
              "output_tokens": 30
            }
        """.trimIndent()

        val result = client(body = reply(usage = usage)).callDetailed(request, direct)

        assertEquals(
            ServedBy(
                providerId = "anthropic",
                modelId = AIModel_Claude.Sonnet_5_5.name,
                usage = TokenUsage(
                    inputTokens = 1964,
                    outputTokens = 30,
                    cacheReadInputTokens = 1800,
                    cacheWriteInputTokens = 64,
                ),
            ),
            result.served,
        )
        assertEquals(Usage(1964, 30, 1994), result.completion.usage)
    }

    @Test
    fun `a cache count that is not reported stays unknown`() = runTest {
        val result = client().callDetailed(request, direct)

        assertEquals(TokenUsage(inputTokens = 9, outputTokens = 3), result.served?.usage)
        assertEquals(Usage(9, 3, 12), result.completion.usage)
    }

    @Test
    fun `the call is recorded under the configured name of the model and not a dated one`() = runTest {
        val dated = reply().replace("\"claude-sonnet-5-5\"", "\"claude-haiku-4-5-20251001\"")
        val haiku = AIConfiguration_Default(AIProvider_Anthropic, AIModel_Claude.Haiku_4_5)

        val result = client(body = dated).callDetailed(request, haiku)

        assertEquals("claude-haiku-4-5", result.served?.modelId)
        assertEquals("claude-haiku-4-5-20251001", result.completion.model.id)
    }

    // The prompt boundary.

    @Test
    fun `the two parts of the system prompt are two blocks with the breakpoint on the first`() = runTest {
        val captured = Captured()
        val prompt = SystemPrompt(stable = "the seat\n", changing = "\n---\n\nthe phase\n")

        client(captured).callWithPromptBoundary(requestWith(prompt), direct, prompt)

        assertEquals(
            Json.parseToJsonElement(
                """
                [
                  { "type": "text", "text": "the seat\n", "cache_control": { "type": "ephemeral" } },
                  { "type": "text", "text": "\n---\n\nthe phase\n" }
                ]
                """.trimIndent(),
            ),
            captured.sent["system"],
        )
        assertEquals(prompt.text, systemText(captured))
        assertEquals(1, captured.sent.getValue("messages").jsonArray.size)
    }

    @Test
    fun `an empty or blank changing part makes no block of its own`() = runTest {
        listOf("", "\n\n").forEach { changing ->
            val captured = Captured()
            val prompt = SystemPrompt(stable = "the seat", changing = changing)

            client(captured).callWithPromptBoundary(requestWith(prompt), direct, prompt)

            val block = captured.sent.getValue("system").jsonArray.single().jsonObject
            assertTrue("cache_control" in block)
            assertEquals(prompt.text, systemText(captured))
        }
    }

    @Test
    fun `a prompt with no stable part has no breakpoint`() = runTest {
        listOf("", "\n").forEach { stable ->
            val captured = Captured()
            val prompt = SystemPrompt(stable = stable, changing = "the phase")

            client(captured).callWithPromptBoundary(requestWith(prompt), direct, prompt)

            assertEquals(JsonPrimitive(prompt.text), captured.sent["system"])
        }
    }

    @Test
    fun `a boundary that does not describe the request does not change it`() = runTest {
        val captured = Captured()

        client(captured).callWithPromptBoundary(request, direct, SystemPrompt(stable = "another", changing = " prompt"))

        assertEquals(JsonPrimitive("Be brief."), captured.sent["system"])
    }

    // Errors.

    @Test
    fun `a status that speaks for the account is a typed refusal`() = runTest {
        listOf(
            UpstreamRefusal(retryCanHelp = false, code = "authentication_error", status = 401),
            UpstreamRefusal(retryCanHelp = false, code = "billing_error", status = 402),
            UpstreamRefusal(retryCanHelp = true, code = "permission_error", status = 403),
            UpstreamRefusal(retryCanHelp = true, code = "rate_limit_error", status = 429),
        ).forEach { expected ->
            val status = HttpStatusCode.fromValue(assertNotNull(expected.status))
            val body = error(assertNotNull(expected.code))

            val failure = assertFailsWith<UpstreamRefusedException> {
                client(status = status, body = body).callDetailed(request, direct)
            }

            assertEquals(expected, failure.refusal)
            assertEquals("Anthropic answered ${status.value}: $body", failure.message)
        }
    }

    @Test
    fun `a faulty request and an overloaded service are failures and not refusals`() = runTest {
        listOf(400 to "invalid_request_error", 529 to "overloaded_error").forEach { (status, type) ->
            val failure = assertFailsWith<IllegalStateException> {
                client(status = HttpStatusCode.fromValue(status), body = error(type)).callDetailed(request, direct)
            }

            assertNull(failure.upstreamRefusal(), type)
            assertTrue(failure.message.orEmpty().startsWith("Anthropic answered $status: "))
        }
    }

    @Test
    fun `a refusal whose body is not JSON has a status and no code`() = runTest {
        val failure = assertFailsWith<UpstreamRefusedException> {
            client(status = HttpStatusCode.TooManyRequests, body = "slow down").callDetailed(request, direct)
        }

        assertEquals(UpstreamRefusal(retryCanHelp = true, status = 429), failure.refusal)
    }

    // What the bundled client's own HTTP client does.

    @Test
    fun `the default client retries a rate limit and waits out a long think`() = runTest {
        var calls = 0
        var socketTimeout: Long? = null
        val engine = MockEngine { call ->
            socketTimeout = call.getCapabilityOrNull(HttpTimeoutCapability)?.socketTimeoutMillis
            if (++calls < 3) {
                respond(error("rate_limit_error"), HttpStatusCode.TooManyRequests)
            } else {
                respond(reply(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        val client = AnthropicMessagesUpstreamLlmClient(HttpClient(engine) { installBundledDefaults() })

        assertEquals("Hi there", client.call(request, direct).choices.single().message.content)
        assertEquals(3, calls)
        assertEquals(3_600_000L, socketTimeout)
    }

    // The whole way down from the service.

    @Test
    fun `a small call to a claude 5 model arrives with a low effort and a cached seat`() = runTest {
        val captured = Captured()
        val service = AgentLLMService(
            agentConfiguration = AgentConfiguration(
                agentDefinition = WriteCodeAgent,
                aiConfiguration = direct,
                upstreamLlmClient = client(captured),
            ),
            activeSystemPromptProvider = { SystemPrompt(stable = "the seat", changing = "\nthe phase") },
        )

        assertEquals("Hi there", service.call(prompt = "Look.", systemMessage = "JSON only.", maxTokens = 500))

        assertEquals(JsonPrimitive("low"), captured.sent.getValue("output_config").jsonObject["effort"])
        assertFalse("temperature" in captured.sent)
        assertEquals("the seat\nthe phase\n\nJSON only.", systemText(captured))
        assertTrue("cache_control" in captured.sent.getValue("system").jsonArray.first().jsonObject)
    }

    private fun requestWith(prompt: SystemPrompt) = request.copy(
        messages = listOf(
            ChatMessage(role = ChatRole.System, content = prompt.text),
            ChatMessage(role = ChatRole.User, content = "Hello"),
        ),
    )

    private fun systemText(captured: Captured): String =
        captured.sent.getValue("system").jsonArray.joinToString("") {
            it.jsonObject.getValue("text").jsonPrimitive.content
        }
}
