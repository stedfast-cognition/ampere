package link.socket.ampere.api

import java.nio.file.Files
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import link.socket.ampere.domain.ai.configuration.AIConfiguration_WithBackups
import link.socket.ampere.domain.ai.model.AIModel_Gemini

class AmpereConfigYamlTest {

    @Test
    fun `fromYaml forwards api keys into provider configurations`() {
        val configFile = Files.createTempFile("ampere-config", ".yaml")
        configFile.writeText(
            """
            ai:
              provider: anthropic
              model: sonnet-5
              apiKey: anthro-from-yaml
              backups:
                - provider: openai
                  model: gpt-4.1
                  apiKey: openai-from-yaml
            """.trimIndent(),
        )

        try {
            val config = AmpereConfig.Builder().apply {
                fromYaml(configFile.toString())
            }.build()

            val aiConfiguration = assertIs<AIConfiguration_WithBackups>(config.provider.toAIConfiguration())
            assertEquals(
                listOf("anthro-from-yaml", "openai-from-yaml"),
                aiConfiguration.configurations.map { it.provider.apiToken },
            )
            assertEquals(
                listOf("anthropic", "openai"),
                aiConfiguration.configurations.map { it.provider.id },
            )
        } finally {
            configFile.deleteIfExists()
        }
    }

    @Test
    fun `fromYaml resolves current generation model keys`() {
        val configFile = Files.createTempFile("ampere-config", ".yaml")
        configFile.writeText(
            """
            ai:
              provider: anthropic
              model: opus-5
              backups:
                - provider: openai
                  model: gpt-5.4
                - provider: gemini
                  model: flash-3.8
                - provider: gemini
                  model: pro-3
            """.trimIndent(),
        )

        try {
            val config = AmpereConfig.Builder().apply {
                fromYaml(configFile.toString())
            }.build()

            val aiConfiguration = assertIs<AIConfiguration_WithBackups>(config.provider.toAIConfiguration())
            assertEquals(
                listOf("claude-opus-5", "gpt-5.4", "gemini-3.8-flash", AIModel_Gemini.Pro_3_1_Preview.name),
                aiConfiguration.configurations.map { it.model.name },
            )
        } finally {
            configFile.deleteIfExists()
        }
    }

    @Test
    fun `fromYaml refuses the key of a shut-down model and lists the supported ones`() {
        listOf(
            "anthropic" to "sonnet-4.5",
            "openai" to "gpt-5",
            "openai" to "gpt-5-mini",
            "openai" to "gpt-5-nano",
            "openai" to "gpt-5.1",
            "openai" to "o3",
            "openai" to "o3-mini",
            "gemini" to "pro-2.5",
            "gemini" to "flash-2.5",
        ).forEach { (provider, key) ->
            val configFile = Files.createTempFile("ampere-config", ".yaml")
            configFile.writeText("ai:\n  provider: $provider\n  model: $key\n")
            try {
                val failure = assertFailsWith<IllegalArgumentException>("$provider/$key") {
                    AmpereConfig.Builder().apply { fromYaml(configFile.toString()) }.build()
                }
                assertContains(failure.message.orEmpty(), "model: $key. Supported: ")
            } finally {
                configFile.deleteIfExists()
            }
        }
    }
}
