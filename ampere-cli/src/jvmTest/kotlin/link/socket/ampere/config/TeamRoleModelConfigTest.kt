package link.socket.ampere.config

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import link.socket.ampere.agents.domain.task.EffortLevel
import link.socket.ampere.agents.domain.task.ExecutionAssignment
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.model.AIModel_OpenAI
import link.socket.ampere.domain.ai.provider.AIProvider_OpenAI
import link.socket.ampere.domain.ai.provider.AIProvider_OpenRouter
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

/** A `team` role in `ampere.yaml` runs on the model and effort it names (AMPR-557). */
class TeamRoleModelConfigTest {

    @TempDir
    lateinit var directory: File

    @Test
    fun `a role's model and effort convert under the ai provider`() {
        val config = ConfigParser.parse("$OPENAI\n    model: gpt-5.5\n    effort: low\n  - role: qa-tester")
        val (engineer, tester) = config.team

        val configuration = assertNotNull(ConfigConverter.toRoleConfiguration(config.ai, engineer))
        assertEquals(AIProvider_OpenAI to AIModel_OpenAI.GPT_5_5, configuration.provider to configuration.model)
        assertEquals(
            ExecutionAssignment(model = AIModel_OpenAI.GPT_5_5.name, effort = EffortLevel.LOW),
            ConfigConverter.toRoleExecution(config.ai, engineer),
        )
        assertNull(ConfigConverter.toRoleConfiguration(config.ai, tester))
        assertNull(ConfigConverter.toRoleExecution(config.ai, tester))
    }

    @Test
    fun `a role's model keeps the ai block's route and backups`() {
        val config = ConfigParser.parse(
            """
            ai:
              provider: openrouter
              maker: anthropic
              model: sonnet-5
              backups:
                - provider: openai
                  model: gpt-5.4
            team:
              - role: engineer
                model: opus-5.6
            """.trimIndent(),
        )

        assertEquals(
            listOf(
                AIProvider_OpenRouter to AIModel_Claude.Opus_5_6,
                AIProvider_OpenAI to AIModel_OpenAI.GPT_5_4,
            ),
            ConfigConverter.toRoleConfiguration(config.ai, config.team.single())?.getAvailableModels(),
        )
    }

    @Test
    fun `an unknown model or effort fails the load by name`() {
        // sonnet-5 is a model, but not one of the ai block's provider.
        assertRefused("$OPENAI\n    model: gpt-99", "engineer", "gpt-99")
        assertRefused("$OPENAI\n    model: sonnet-5", "engineer", "sonnet-5")
        assertRefused("$OPENAI\n    effort: extreme", "effort", "extreme")
    }

    @Test
    fun `a file naming neither parses as before`() {
        val config = ConfigParser.parse(OPENAI)

        assertEquals(listOf(AgentConfig(role = "engineer")), config.team)
        assertEquals(emptyList(), ConfigParser.validate(file(OPENAI)))
    }

    private fun assertRefused(yaml: String, vararg named: String) {
        val thrown = assertThrows<Exception> { ConfigParser.parse(file(yaml)) }
        named.forEach { assertTrue(it in thrown.message.orEmpty(), "'$it' is not in: ${thrown.message}") }
    }

    private fun file(content: String): File =
        File.createTempFile("ampere", ".yaml", directory).apply { writeText(content) }

    private companion object {
        val OPENAI = """
            ai:
              provider: openai
              model: gpt-5.4
            team:
              - role: engineer
        """.trimIndent()
    }
}
