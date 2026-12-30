package link.socket.ampere.agents.domain.reasoning

import com.aallam.openai.api.chat.ChatChoice
import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.chat.FunctionCall
import com.aallam.openai.api.chat.Tool
import com.aallam.openai.api.chat.ToolCall
import com.aallam.openai.api.chat.ToolChoice
import com.aallam.openai.api.chat.ToolId
import com.aallam.openai.api.core.Parameters
import com.aallam.openai.api.core.Usage
import com.aallam.openai.api.model.ModelId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import link.socket.ampere.agents.config.AgentConfiguration
import link.socket.ampere.agents.domain.routing.CognitiveRelay
import link.socket.ampere.agents.domain.routing.CognitiveRelayImpl
import link.socket.ampere.agents.domain.routing.RelayConfig
import link.socket.ampere.agents.domain.routing.RoutingContext
import link.socket.ampere.agents.domain.routing.RoutingRule
import link.socket.ampere.domain.agent.bundled.WriteCodeAgent
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.model.AIModel_OpenAI
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.domain.ai.provider.AIProvider_OpenAI
import link.socket.ampere.domain.ai.provider.AIProvider_OpenRouter
import link.socket.ampere.llm.UpstreamLlmClient

/** One turn at a time with tools (AMPR-556): [AgentLLMService.openConversation] and [AgentLLMService.converse]. */
class AgentLLMServiceConverseTest {

    private val claude = AIConfiguration_Default(AIProvider_Anthropic, AIModel_Claude.Sonnet_5)
    private val openAi = AIConfiguration_Default(AIProvider_OpenAI, AIModel_OpenAI.GPT_6_Luna)
    private val look = Tool.function(name = "look", description = "Looks.", parameters = Parameters.Empty)
    private val ask = ChatMessage(role = ChatRole.User, content = "Look around")
    private val call = ToolCall.Function(ToolId("c1"), FunctionCall("look", """{"at":"the door"}"""))

    private class ToolClient(
        private val reply: ChatMessage,
        private val usage: Usage? = null,
        private val carries: Boolean = true,
    ) : UpstreamLlmClient {
        val requests = mutableListOf<ChatCompletionRequest>()

        override suspend fun carriesTools(configuration: AIConfiguration): Boolean = carries

        override suspend fun call(request: ChatCompletionRequest, configuration: AIConfiguration): ChatCompletion {
            requests += request
            return ChatCompletion(
                id = "c",
                created = 0,
                model = request.model,
                choices = listOf(ChatChoice(index = 0, message = reply)),
                usage = usage,
            )
        }
    }

    private val calling = ChatMessage(role = ChatRole.Assistant, content = null as String?, toolCalls = listOf(call))

    private fun service(
        client: UpstreamLlmClient,
        configuration: AIConfiguration = claude,
        relay: CognitiveRelay? = null,
    ) = AgentLLMService(
        AgentConfiguration(
            agentDefinition = WriteCodeAgent,
            aiConfiguration = configuration,
            cognitiveRelay = relay,
            upstreamLlmClient = client,
        ),
    )

    @Test
    fun `a turn that calls a tool and says nothing is returned`() = runTest {
        val service = service(ToolClient(calling, Usage(promptTokens = 40, completionTokens = 9, totalTokens = 49)))
        val route = assertNotNull(service.openConversation("Look around"))

        val turn = service.converse(route, listOf(ask), listOf(look))

        assertNull(turn.message.content)
        assertEquals(listOf<ToolCall>(call), turn.toolCalls)
        assertEquals(40, turn.inputTokens)
        assertEquals(9, turn.outputTokens)
        // The same reply is still no answer to a call that wanted text.
        assertFailsWith<IllegalStateException> { service.call("Look around") }
    }

    @Test
    fun `unreported usage is estimated and counts the arguments of the calls`() = runTest {
        val service = service(ToolClient(calling))
        val route = assertNotNull(service.openConversation("Look around", systemMessage = "Be brief."))

        val turn = service.converse(route, listOf(ask), listOf(look))

        val system = ChatMessage(role = ChatRole.System, content = route.systemPrompt.text)
        assertEquals(estimateRequestTokens(listOf(system, ask), listOf(look)), turn.inputTokens)
        assertEquals(
            PromptTokenEstimator.estimateInputTokens(listOf("look" + """{"at":"the door"}""")),
            turn.outputTokens,
        )
        assertTrue(turn.outputTokens > 0)
    }

    @Test
    fun `later turns keep the route and system message of the first`() = runTest {
        val client = ToolClient(calling)
        val relay = CognitiveRelayImpl(
            initialConfig = RelayConfig(rules = listOf(RoutingRule.ByRole("scout", claude))),
        )
        val service = service(client, configuration = openAi, relay = relay)
        val route = assertNotNull(
            service.openConversation(
                "Look around",
                systemMessage = "Be brief.",
                routingContext = RoutingContext(agentRole = "scout"),
            ),
        )
        relay.updateConfig(RelayConfig(rules = emptyList()))

        service.converse(route, listOf(ask), listOf(look))
        service.converse(route, listOf(ask), listOf(look), mayCallTools = false)

        assertEquals(List(2) { ModelId(AIModel_Claude.Sonnet_5.name) }, client.requests.map { it.model })
        assertEquals(1, client.requests.map { it.messages.first() }.distinct().size)
        assertEquals(listOf<ToolChoice?>(ToolChoice.Auto, ToolChoice.None), client.requests.map { it.toolChoice })
        assertTrue(client.requests.all { it.tools == listOf(look) })
    }

    @Test
    fun `only a request with tools on the direct OpenAI route sends effort none`() = runTest {
        suspend fun effort(configuration: AIConfiguration, tools: List<Tool>): String? {
            val client = ToolClient(calling)
            val service = service(client, configuration)
            service.converse(assertNotNull(service.openConversation("Look around")), listOf(ask), tools)
            return client.requests.single().reasoningEffort?.id
        }

        assertEquals("none", effort(openAi, listOf(look)))
        assertEquals("medium", effort(openAi, emptyList()))
        assertEquals(
            "medium",
            effort(AIConfiguration_Default(AIProvider_OpenRouter, AIModel_OpenAI.GPT_6_Luna), listOf(look)),
        )
        // A model that does not think unless asked is sent no effort at all.
        assertNull(effort(AIConfiguration_Default(AIProvider_OpenAI, AIModel_OpenAI.GPT_4_1), listOf(look)))
    }

    @Test
    fun `a transport says whether it carries tools and no transport opens nothing`() = runTest {
        assertTrue(assertNotNull(service(ToolClient(calling)).openConversation("x")).carriesTools())
        assertFalse(assertNotNull(service(ToolClient(calling, carries = false)).openConversation("x")).carriesTools())
        val custom =
            AgentConfiguration(agentDefinition = WriteCodeAgent, aiConfiguration = claude, llmProvider = { "x" })
        assertNull(AgentLLMService(custom).openConversation("x"))
        assertNull(AgentLLMService(custom.copy(llmProvider = null)).openConversation("x"))
    }
}
