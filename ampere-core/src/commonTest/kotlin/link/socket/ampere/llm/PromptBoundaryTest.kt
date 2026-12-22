package link.socket.ampere.llm

import com.aallam.openai.api.chat.ChatChoice
import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.model.ModelId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import link.socket.ampere.agents.config.AgentConfiguration
import link.socket.ampere.agents.domain.cognition.SystemPrompt
import link.socket.ampere.agents.domain.reasoning.AgentLLMService
import link.socket.ampere.agents.domain.routing.capability.InMemoryModelDescriptorRegistry
import link.socket.ampere.agents.domain.routing.local.FakeLocalInferenceEngine
import link.socket.ampere.domain.agent.bundled.WriteCodeAgent
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.model.AIModel_OnDevice
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.domain.ai.provider.AIProvider_OnDevice

/**
 * AMPR-525: a transport is told where the stable part of the system prompt ends, and one that
 * does not listen sends what it always sent.
 */
class PromptBoundaryTest {

    private val cloudConfig = AIConfiguration_Default(AIProvider_Anthropic, AIModel_Claude.Sonnet_5)
    private val seat = SystemPrompt(stable = "the seat\n", changing = "\n---\n\nthe phase\n")

    @Test
    fun `a transport is told the boundary and the parts join to the system message it was sent`() = runTest {
        val transport = BoundaryRecordingClient()

        service(transport, activeSystemPromptProvider = { seat })
            .call(prompt = "user", systemMessage = "the call site")

        val told = transport.told.single()
        assertEquals("the seat\n", told.stable)
        assertEquals("\n---\n\nthe phase\n\n\nthe call site", told.changing, "a call site's message changes")
        assertEquals(transport.systemMessages.single(), told.text)
    }

    @Test
    fun `a blank call site message leaves the active prompt as it is`() = runTest {
        val transport = BoundaryRecordingClient()

        service(transport, activeSystemPromptProvider = { seat }).call(prompt = "user", systemMessage = "")

        assertEquals(seat, transport.told.single())
        assertEquals(seat.text, transport.systemMessages.single())
    }

    @Test
    fun `a prompt that promises nothing has an empty stable part`() = runTest {
        val transport = BoundaryRecordingClient()

        service(transport).call(prompt = "user", systemMessage = "the call site")
        service(transport, activePromptProvider = { "a string" }).call(prompt = "user", systemMessage = "the call site")
        service(transport, activeSystemPromptProvider = { null }).call(prompt = "user", systemMessage = "the call site")

        assertEquals(
            listOf("the call site", "a string\n\nthe call site", "the call site").map { SystemPrompt("", it) },
            transport.told,
        )
        assertEquals(transport.systemMessages, transport.told.map { it.text })
    }

    @Test
    fun `the active prompt is read again for every call`() = runTest {
        val transport = BoundaryRecordingClient()
        var phase = 0
        val service = service(transport, activeSystemPromptProvider = { seat.copy(changing = "phase ${++phase}") })

        repeat(2) { service.call(prompt = "user", systemMessage = "") }

        assertEquals(listOf("phase 1", "phase 2"), transport.told.map { it.changing })
    }

    @Test
    fun `a service refuses two active prompts`() {
        assertFailsWith<IllegalArgumentException> {
            service(CallOnlyClient(), activePromptProvider = { "a" }, activeSystemPromptProvider = { seat })
        }
    }

    @Test
    fun `a transport that implements only call is sent the whole prompt`() = runTest {
        val transport = CallOnlyClient()

        val text = service(transport, activeSystemPromptProvider = { seat })
            .call(prompt = "user", systemMessage = "the call site")

        assertEquals("answer", text)
        assertEquals("${seat.text}\n\nthe call site", transport.systemMessages.single())
    }

    @Test
    fun `the default body is callDetailed`() = runTest {
        val upstream = CallOnlyClient().callWithPromptBoundary(request(), cloudConfig, seat)

        assertEquals("answer", upstream.completion.choices.single().message.content)
        assertNull(upstream.served)
    }

    @Test
    fun `the dispatching client passes the boundary to the cloud side and still serves the device`() = runTest {
        val engine = FakeLocalInferenceEngine(respond = { Result.success("from the device") })
        val cloud = BoundaryRecordingClient()
        val client = DispatchingUpstreamLlmClient(InMemoryModelDescriptorRegistry(), engine, cloud)

        client.callWithPromptBoundary(request(), cloudConfig, seat)
        assertEquals(listOf(seat), cloud.told)

        val onDevice = AIConfiguration_Default(AIProvider_OnDevice, AIModel_OnDevice.AppleFoundationModels)
        val local = client.callWithPromptBoundary(request(), onDevice, seat)
        assertEquals("from the device", local.completion.choices.single().message.content)
        assertEquals(1, cloud.told.size, "a device call must not reach the cloud side")

        assertFailsWith<LocalEngineNotBoundException> {
            DispatchingUpstreamLlmClient(InMemoryModelDescriptorRegistry(), null, cloud)
                .callWithPromptBoundary(request(), onDevice, seat)
        }
        assertEquals(1, cloud.told.size, "nor may one with no engine to run on")
    }

    private fun service(
        transport: UpstreamLlmClient,
        activePromptProvider: (() -> String?)? = null,
        activeSystemPromptProvider: (() -> SystemPrompt?)? = null,
    ) = AgentLLMService(
        agentConfiguration = AgentConfiguration(
            agentDefinition = WriteCodeAgent,
            aiConfiguration = cloudConfig,
            upstreamLlmClient = transport,
        ),
        activePromptProvider = activePromptProvider,
        activeSystemPromptProvider = activeSystemPromptProvider,
    )

    private fun request(): ChatCompletionRequest = ChatCompletionRequest(
        model = ModelId("requested-model"),
        messages = listOf(
            ChatMessage(role = ChatRole.System, content = seat.text),
            ChatMessage(role = ChatRole.User, content = "hello"),
        ),
    )

    /** A transport written before the boundary existed: it overrides [call] and nothing else. */
    private open class CallOnlyClient : UpstreamLlmClient {
        val systemMessages = mutableListOf<String>()

        override suspend fun call(
            request: ChatCompletionRequest,
            configuration: AIConfiguration,
        ): ChatCompletion {
            systemMessages += request.messages.single { it.role == ChatRole.System }.content.orEmpty()
            return ChatCompletion(
                id = "prompt-boundary-test",
                created = 0L,
                model = request.model,
                choices = listOf(
                    ChatChoice(index = 0, message = ChatMessage(role = ChatRole.Assistant, content = "answer")),
                ),
            )
        }
    }

    private class BoundaryRecordingClient : CallOnlyClient() {
        val told = mutableListOf<SystemPrompt>()

        override suspend fun callWithPromptBoundary(
            request: ChatCompletionRequest,
            configuration: AIConfiguration,
            systemPrompt: SystemPrompt,
        ): UpstreamCompletion {
            told += systemPrompt
            return callDetailed(request, configuration)
        }
    }
}
