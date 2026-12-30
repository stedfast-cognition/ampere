package link.socket.ampere.domain.arc

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.aallam.openai.api.chat.ChatChoice
import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.chat.Effort
import com.aallam.openai.api.model.ModelId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import link.socket.ampere.agents.definition.AgentFactory
import link.socket.ampere.agents.definition.AgentType
import link.socket.ampere.agents.definition.SparkBasedAgent
import link.socket.ampere.agents.domain.state.AgentState
import link.socket.ampere.agents.domain.task.EffortLevel
import link.socket.ampere.agents.domain.task.ExecutionAssignment
import link.socket.ampere.agents.environment.EnvironmentService
import link.socket.ampere.agents.environment.workspace.ExecutionWorkspace
import link.socket.ampere.db.Database
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.model.AIModel_OpenAI
import link.socket.ampere.llm.UpstreamLlmClient

/**
 * A role outside an Arc is built by [AgentFactory] and reaches its calls the same way
 * (AMPR-557): the CLI builds each `team` role that names a model like this.
 */
class RoleExecutionAgentFactoryTest {

    @Test
    fun `every kind of agent calls the model and effort its role names`() {
        val named = AIModel_OpenAI.GPT_5_5
        val calls = mutableListOf<Pair<ChatCompletionRequest, AIConfiguration>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            Database.Schema.create(driver)
            val factory = AgentFactory(
                scope = scope,
                ticketOrchestrator = EnvironmentService.create(Database(driver), scope).ticketOrchestrator,
                workspace = ExecutionWorkspace(baseDirectory = "/tmp/ampr300-test-workspace"),
                aiConfiguration = bundledModelConfiguration(named.name),
                codeAgentMinimumRung = null,
                role = "engineer",
                execution = ExecutionAssignment(model = named.name, effort = EffortLevel.LOW),
                upstreamLlmClient = object : UpstreamLlmClient {
                    override suspend fun call(
                        request: ChatCompletionRequest,
                        configuration: AIConfiguration,
                    ): ChatCompletion {
                        calls += request to configuration
                        return ChatCompletion(
                            id = "rec",
                            created = 0L,
                            model = ModelId(configuration.model.name),
                            choices = listOf(
                                ChatChoice(0, ChatMessage(role = ChatRole.Assistant, content = "hello")),
                            ),
                        )
                    }
                },
            )

            AgentType.entries.forEach { type ->
                factory.create<SparkBasedAgent<out AgentState>>(type).callLLM("Say hello.")
            }
        } finally {
            scope.cancel()
            driver.close()
        }

        assertEquals(AgentType.entries.size, calls.size)
        calls.forEach { (request, configuration) ->
            assertEquals(named, configuration.model)
            assertEquals(Effort("low"), request.reasoningEffort)
        }
    }
}
