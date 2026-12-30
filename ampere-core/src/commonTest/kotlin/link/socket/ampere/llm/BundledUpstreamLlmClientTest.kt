package link.socket.ampere.llm

import com.aallam.openai.api.chat.ChatChoice
import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.model.ModelId
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import link.socket.ampere.agents.domain.cognition.SystemPrompt
import link.socket.ampere.api.model.TokenUsage
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.model.AIModel_Gemini
import link.socket.ampere.domain.ai.model.AIModel_OpenAI
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.domain.ai.provider.RuntimeAIProvider
import link.socket.ampere.domain.tool.AITool_Gemini
import link.socket.ampere.domain.tool.AITool_OpenAI

/**
 * The bundled transport over a mock engine: the real openai-client, with the
 * plugin [link.socket.ampere.domain.ai.provider.AIProvider.createClient]
 * installs (AMPR-521), and which calls go to the Messages API instead (AMPR-563).
 */
class BundledUpstreamLlmClientTest {

    private val request = ChatCompletionRequest(
        model = ModelId("gpt-5.4"),
        messages = listOf(ChatMessage(role = ChatRole.User, content = "Hello")),
    )

    private fun response(promptTokens: Int = 2006, details: String? = null): String {
        val promptDetails = details?.let { """, "prompt_tokens_details": $it""" } ?: ""
        return """
            {
              "id": "chatcmpl-123",
              "object": "chat.completion",
              "created": 1760227200,
              "model": "gpt-5.4",
              "choices": [{
                "index": 0,
                "message": { "role": "assistant", "content": "Hi there" },
                "finish_reason": "stop"
              }],
              "usage": { "prompt_tokens": $promptTokens, "completion_tokens": 300, "total_tokens": 2306 $promptDetails }
            }
        """.trimIndent()
    }

    private fun configuration(engine: MockEngine) = AIConfiguration_Default(
        provider = RuntimeAIProvider<AITool_OpenAI, AIModel_OpenAI>(
            id = "openai",
            name = "OpenAI",
            apiToken = "test-token",
            availableModels = AIModel_OpenAI.ALL_MODELS,
            engine = engine,
        ),
        model = AIModel_OpenAI.GPT_4_1,
    )

    private fun engine(body: String, status: HttpStatusCode = HttpStatusCode.OK) = MockEngine {
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
    }

    @Test
    fun `cached input counts come back with the completion`() = runTest {
        val body = response(details = """{ "cached_tokens": 1920, "cache_write_tokens": 64 }""")

        val result = BundledUpstreamLlmClient.callDetailed(request, configuration(engine(body)))

        assertEquals("Hi there", result.completion.choices.single().message.content)
        assertEquals(2006, result.completion.usage?.promptTokens)
        assertEquals(
            ServedBy(
                providerId = "openai",
                modelId = AIModel_OpenAI.GPT_4_1.name,
                usage = TokenUsage(
                    inputTokens = 2006,
                    outputTokens = 300,
                    cacheReadInputTokens = 1920,
                    cacheWriteInputTokens = 64,
                ),
            ),
            result.served,
        )
    }

    @Test
    fun `a response without cache counts reports nothing about what served it`() = runTest {
        val result = BundledUpstreamLlmClient.callDetailed(request, configuration(engine(response())))

        assertEquals("Hi there", result.completion.choices.single().message.content)
        assertEquals(2006, result.completion.usage?.promptTokens)
        assertNull(result.served)
    }

    @Test
    fun `concurrent calls on one client keep their own counts`() = runTest {
        var calls = 0
        val engine = MockEngine {
            val index = ++calls
            // The first call answers last, so a shared slot would hold the wrong counts.
            delay(100L * (4 - index))
            respond(
                response(promptTokens = 1000 * index, details = """{ "cached_tokens": ${100 * index} }"""),
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val configuration = configuration(engine)

        val results = List(3) { async { BundledUpstreamLlmClient.callDetailed(request, configuration) } }.awaitAll()

        results.forEach { result ->
            val prompt = result.completion.usage?.promptTokens
            assertEquals(prompt, result.served?.usage?.inputTokens)
            assertEquals(prompt?.div(10), result.served?.usage?.cacheReadInputTokens)
        }
        assertEquals(3, results.map { it.served?.usage?.inputTokens }.toSet().size)
    }

    @Test
    fun `a refused call still throws`() = runTest {
        val body = """{ "error": { "message": "bad key", "type": "invalid_request_error" } }"""

        assertFails {
            BundledUpstreamLlmClient.callDetailed(request, configuration(engine(body, HttpStatusCode.Unauthorized)))
        }
    }

    @Test
    fun `an anthropic call goes to the messages api by all three methods`() = runTest {
        val messages = RecordingTransport()
        val bundled = BundledTransport { messages }
        val claude = AIConfiguration_Default(AIProvider_Anthropic, AIModel_Claude.Sonnet_5_5)
        val prompt = SystemPrompt(stable = "a", changing = "b")

        bundled.call(request, claude)
        bundled.callDetailed(request, claude)
        bundled.callWithPromptBoundary(request, claude, prompt)

        assertEquals(listOf("call", "callDetailed", "callWithPromptBoundary $prompt"), messages.calls)
    }

    @Test
    fun `a google or openai call never reaches the messages api`() = runTest {
        val messages = RecordingTransport()
        val bundled = BundledTransport { messages }
        val gemini = AIConfiguration_Default(
            provider = RuntimeAIProvider<AITool_Gemini, AIModel_Gemini>(
                id = "google",
                name = "Google",
                apiToken = "test-token",
                availableModels = AIModel_Gemini.ALL_MODELS,
                engine = engine(response()),
            ),
            model = AIModel_Gemini.Flash_3_8,
        )

        listOf(gemini, configuration(engine(response()))).forEach { configuration ->
            val answers = listOf(
                bundled.call(request, configuration),
                bundled.callDetailed(request, configuration).completion,
                bundled.callWithPromptBoundary(request, configuration, SystemPrompt("a", "b")).completion,
            )
            answers.forEach { assertEquals("Hi there", it.choices.single().message.content) }
        }
        assertEquals(emptyList(), messages.calls)
    }

    private class RecordingTransport : UpstreamLlmClient {
        val calls = mutableListOf<String>()

        private val completion = ChatCompletion(
            id = "messages",
            created = 0L,
            model = ModelId("claude-sonnet-5-5"),
            choices = listOf(
                ChatChoice(index = 0, message = ChatMessage(role = ChatRole.Assistant, content = "from messages")),
            ),
        )

        override suspend fun call(
            request: ChatCompletionRequest,
            configuration: AIConfiguration,
        ): ChatCompletion {
            calls += "call"
            return completion
        }

        override suspend fun callDetailed(
            request: ChatCompletionRequest,
            configuration: AIConfiguration,
        ): UpstreamCompletion {
            calls += "callDetailed"
            return UpstreamCompletion(completion)
        }

        override suspend fun callWithPromptBoundary(
            request: ChatCompletionRequest,
            configuration: AIConfiguration,
            systemPrompt: SystemPrompt,
        ): UpstreamCompletion {
            calls += "callWithPromptBoundary $systemPrompt"
            return UpstreamCompletion(completion)
        }
    }
}
