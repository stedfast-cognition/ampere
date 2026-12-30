package link.socket.ampere.propel

import com.aallam.openai.api.chat.ChatChoice
import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.chat.FunctionCall
import com.aallam.openai.api.chat.ToolCall
import com.aallam.openai.api.chat.ToolId
import com.aallam.openai.api.core.Usage
import com.aallam.openai.api.model.ModelId
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import link.socket.ampere.agents.domain.outcome.ContentOrigin
import link.socket.ampere.agents.execution.request.ExecutionContext
import link.socket.ampere.agents.execution.request.ExecutionRequest
import link.socket.ampere.agents.execution.tools.FunctionTool
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.llm.UpstreamLlmClient

/**
 * A fake transport for a looping step (AMPR-556): [turns] answers its turns in order, and
 * [otherwise] every other call, by its prompt. The last turn repeats when there are no more.
 */
class ScriptedTurnsClient(
    private val turns: List<ChatMessage>,
    private val carries: Boolean = true,
    private val usage: Usage? = null,
    private val onTurn: suspend (Int) -> Unit = {},
    private val otherwise: (String) -> String = { error("no other call was expected: $it") },
) : UpstreamLlmClient {

    /** The requests of the looping step, in order. */
    val requests: MutableList<ChatCompletionRequest> = CopyOnWriteArrayList()

    /** The requests of every other call. */
    val others: MutableList<ChatCompletionRequest> = CopyOnWriteArrayList()

    override suspend fun carriesTools(configuration: AIConfiguration): Boolean = carries

    override suspend fun call(request: ChatCompletionRequest, configuration: AIConfiguration): ChatCompletion {
        val prompt = request.messages.joinToString("\n") { it.content.orEmpty() }
        val ofStep = prompt.contains("You are carrying out one step of a plan")
        val message = if (ofStep) {
            requests += request
            onTurn(requests.size)
            turns[minOf(requests.size, turns.size) - 1]
        } else {
            others += request
            say(otherwise(prompt))
        }
        return ChatCompletion(
            id = "scripted",
            created = 0,
            model = ModelId(configuration.model.name),
            choices = listOf(ChatChoice(index = 0, message = message)),
            usage = usage.takeIf { ofStep },
        )
    }
}

fun say(text: String?): ChatMessage = ChatMessage(role = ChatRole.Assistant, content = text)

/** A turn that says nothing and makes [calls], each a wire name and its arguments. */
fun callTools(vararg calls: Pair<String, String>): ChatMessage = ChatMessage(
    role = ChatRole.Assistant,
    content = null as String?,
    toolCalls = calls.mapIndexed { index, (name, arguments) ->
        ToolCall.Function(ToolId("call-$index"), FunctionCall(name, arguments))
    },
)

/** [tool] with one required string argument, `q`, declared. */
fun FunctionTool<ExecutionContext.NoChanges>.taking(
    origin: ContentOrigin = ContentOrigin.External,
): FunctionTool<ExecutionContext.NoChanges> = copy(
    argumentSchema = Json.parseToJsonElement(
        """{"properties": {"q": {"type": "string"}}, "required": ["q"]}""",
    ).jsonObject,
    resultOrigin = origin,
)

/** The `q` each of these was dispatched with. */
fun List<ExecutionRequest<*>>.asked(): List<String> =
    map { it.arguments?.get("q").toString().trim('"') }

/** The tool messages of this request, in order. */
fun ChatCompletionRequest.toolMessages(): List<ChatMessage> = messages.filter { it.role == ChatRole.Tool }
