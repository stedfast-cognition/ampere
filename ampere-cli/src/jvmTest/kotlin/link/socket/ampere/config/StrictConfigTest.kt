package link.socket.ampere.config

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import link.socket.ampere.agents.domain.routing.capability.CapabilityRung
import link.socket.ampere.agents.domain.routing.capability.InMemoryModelDescriptorRegistry
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

/** A key in `ampere.yaml` either changes behaviour or fails the load by name (AMPR-558). */
class StrictConfigTest {

    @TempDir
    lateinit var directory: File

    @Test
    fun `a misspelt key fails the load and is named, wherever it sits`() {
        val misspelt = mapOf(
            "gaol" to "$BASE\ngaol: ship it",
            "modle" to "ai:\n  provider: anthropic\n  model: sonnet-5\n  modle: opus-5\nteam:\n  - role: engineer",
            "persona" to "$BASE\n    persona: blunt",
            "rnug" to "$BASE\nmodel-overrides:\n  $MODEL:\n    rnug: FOUR",
        )
        misspelt.forEach { (key, yaml) -> assertRefused(yaml, key) }
    }

    @Test
    fun `an api key is refused with where the CLI reads keys, and is not repeated`() {
        val onPrimary = "ai:\n  provider: anthropic\n  model: sonnet-5\n  apiKey: s3cret\nteam:\n  - role: engineer"
        val onBackup = "ai:\n  provider: anthropic\n  model: sonnet-5\n  backups:\n    - provider: openai\n" +
            "      model: gpt-5.4\n      apiKey: s3cret\nteam:\n  - role: engineer"

        listOf(onPrimary, onBackup).forEach { yaml ->
            assertRefused(yaml, "apiKey", "local.properties")
            assertFalse("s3cret" in ConfigParser.validate(file(yaml)).single())
        }
    }

    @Test
    fun `the example file parses, as it ships and with its overrides uncommented`() {
        val example = exampleFile().readText()
        assertEquals(emptyList(), ConfigParser.validate(file(example)))

        val lines = example.lines()
        val start = lines.indexOf("# model-overrides:")
        val end = start + lines.drop(start).indexOf("#")
        assertTrue(start >= 0 && end > start, "the example has no commented model-overrides section")
        val uncommented = lines.mapIndexed { index, line ->
            if (index in start until end) line.removePrefix("# ") else line
        }.joinToString("\n")

        assertEquals(emptyList(), ConfigParser.validate(file(uncommented)))
        assertEquals(
            setOf("claude-haiku-4-5", "gemini-3.6-flash"),
            ConfigParser.parse(uncommented).modelOverrides.keys,
        )
    }

    @Test
    fun `an override reaches the catalogue the agents are built over`() = runBlocking<Unit> {
        val shipped = bundled.single { it.modelName == MODEL }
        assertTrue(shipped.rung != CapabilityRung.FOUR)

        val config = ConfigParser.parse(file("$BASE\nmodel-overrides:\n  $MODEL:\n    rung: FOUR"))
        val catalogue = assertNotNull(modelDescriptorSource(config)).load().getOrThrow()

        assertEquals(
            bundled.map { if (it.modelName == MODEL) it.copy(rung = CapabilityRung.FOUR) else it },
            catalogue,
        )
    }

    @Test
    fun `without a section or a file the catalogue is the bundled one`() = runBlocking<Unit> {
        val config = ConfigParser.parse(file(BASE))

        assertEquals(bundled, assertNotNull(modelDescriptorSource(config)).load().getOrThrow())
        assertNull(modelDescriptorSource(null))
    }

    @Test
    fun `an override that cannot be applied fails the load`() {
        assertRefused("$BASE\nmodel-overrides:\n  no-such-model:\n    rung: TWO", "no-such-model")
        assertRefused("$BASE\nmodel-overrides:\n  $MODEL:\n    rung: ELEVEN", "ELEVEN")
    }

    private val bundled = InMemoryModelDescriptorRegistry.defaultModelDescriptors()

    private fun assertRefused(yaml: String, vararg named: String) {
        val file = file(yaml)
        val thrown = assertThrows<Exception> { ConfigParser.parse(file) }
        named.forEach { assertTrue(it in thrown.message.orEmpty(), "'$it' is not in: ${thrown.message}") }
        val error = ConfigParser.validate(file).single()
        named.forEach { assertTrue(it in error, "'$it' is not in: $error") }
    }

    private fun file(content: String): File =
        File.createTempFile("ampere", ".yaml", directory).apply { writeText(content) }

    private fun exampleFile(): File =
        generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "ampere.example.yaml") }
            .first { it.exists() }

    private companion object {
        const val MODEL = "claude-haiku-4-5"

        val BASE = """
            ai:
              provider: anthropic
              model: sonnet-5
            team:
              - role: engineer
        """.trimIndent()
    }
}
