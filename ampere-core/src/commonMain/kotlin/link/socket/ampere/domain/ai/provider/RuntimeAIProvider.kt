package link.socket.ampere.domain.ai.provider

import com.aallam.openai.client.OpenAI as Client
import io.ktor.client.engine.HttpClientEngine
import link.socket.ampere.domain.ai.model.AIModel
import link.socket.ampere.domain.tool.AITool

internal data class RuntimeAIProvider<
    TD : AITool,
    L : AIModel,
    >(
    override val id: ProviderId,
    override val name: String,
    override val apiToken: String,
    override val availableModels: List<L>,
    private val baseUrl: String? = null,
    private val engine: HttpClientEngine? = null,
) : AIProvider<TD, L> {

    override val client: Client by lazy {
        Client(
            AIProvider.clientConfig(
                token = apiToken,
                url = baseUrl,
                engine = engine,
            ),
        )
    }
}
