package link.socket.ampere.agents.execution.dispatch

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import link.socket.ampere.api.model.TokenUsage

/**
 * Reading a run's result back from its log (AMPR-534). The records are trimmed from real
 * `claude --print --verbose --output-format stream-json` runs, version 2.1.358.
 */
class AgentRunResultReaderTest {

    private val directory: Path = Files.createTempDirectory("ampere-run-result")
    private val log: Path = directory.resolve("run.log")

    @AfterTest
    fun tearDown() {
        directory.toFile().deleteRecursively()
    }

    private fun read(text: String, offset: Long = 0): AgentRunResult? {
        Files.writeString(log, text)
        return ClaudeCodeResultReader.read(log, offset)
    }

    @Test
    fun `a real record is read with cached input counted as input`() {
        assertEquals(
            AgentRunResult(
                turns = 1,
                usage = TokenUsage(
                    inputTokens = 1_210 + 18_046 + 24_584,
                    outputTokens = 18,
                    estimatedCost = 0.00522726,
                    cacheReadInputTokens = 18_046,
                    cacheWriteInputTokens = 24_584,
                ),
                durationMillis = 1_007,
                finalMessage = "ok",
            ),
            read(PREAMBLE + SINGLE),
        )
    }

    @Test
    fun `the offset selects the second of two runs in one log`() {
        val first = PREAMBLE + SINGLE
        val second = """{"type":"result","num_turns":3,"duration_ms":30,"result":"second run"}""" + "\n"

        val result = read(first + PREAMBLE + second, offset = first.toByteArray().size.toLong())

        assertEquals(AgentRunResult(turns = 3, durationMillis = 30, finalMessage = "second run"), result)
        assertNull(read(first + PREAMBLE, offset = first.toByteArray().size.toLong()), "never the earlier run's result")
    }

    @Test
    fun `a run with two records sums what each one covers and takes the running totals from the last`() {
        val result = assertNotNull(read(FIRST_OF_TWO + SECOND_OF_TWO))

        assertEquals(2, result.turns)
        assertEquals(892L + 767L, result.durationMillis)
        assertEquals("two", result.finalMessage)
        assertEquals(1_211 + 63_718 + 31_575, result.usage?.inputTokens)
        assertEquals(0.00708328, result.usage?.estimatedCost)
    }

    @Test
    fun `usage is summed over models and falls back to the record's own usage`() {
        val models = """{"type":"result","modelUsage":{"a":{"inputTokens":1,"outputTokens":2},""" +
            """"b":{"inputTokens":10,"outputTokens":20,"cacheReadInputTokens":100}}}"""
        assertEquals(
            TokenUsage(inputTokens = 111, outputTokens = 22, cacheReadInputTokens = 100),
            read(models)?.usage,
        )
        val plain = """{"type":"result","usage":{"input_tokens":2,"output_tokens":4,"cache_read_input_tokens":5,""" +
            """"cache_creation_input_tokens":6}}"""
        assertEquals(
            TokenUsage(inputTokens = 13, outputTokens = 4, cacheReadInputTokens = 5, cacheWriteInputTokens = 6),
            read(plain)?.usage,
        )
    }

    @Test
    fun `a log without a readable result is null and never throws`() {
        assertNull(read(""))
        assertNull(read(PREAMBLE))
        assertNull(read(SINGLE.dropLast(30)))
        assertNull(read("Error: \"result\" of a crash\nplain text\n"))
        assertNull(read("[\"result\"]\n\"result\"\n{\"type\":{\"result\":1}}\n"))
        assertNull(read(SINGLE, offset = 1_000_000))
        assertNull(ClaudeCodeResultReader.read(directory.resolve("absent.log"), 0))

        Files.write(log, byteArrayOf(0xC3.toByte(), 0x28, 0x0A) + SINGLE.toByteArray())
        assertEquals("ok", ClaudeCodeResultReader.read(log, 0)?.finalMessage, "bad bytes cost only their own line")
    }

    @Test
    fun `fields of the wrong shape are dropped one by one`() {
        val odd = """{"type":"result","num_turns":"many","duration_ms":-1,"usage":[],"modelUsage":3,""" +
            """"total_cost_usd":null,"result":{"a":1}}"""
        assertEquals(AgentRunResult(), read(odd))
    }

    @Test
    fun `the closing message is clipped without splitting a character`() {
        val limit = AgentRunResult.MAX_MESSAGE_CHARS
        fun message(text: String) = read("""{"type":"result","result":"$text"}""")?.finalMessage

        assertEquals("x".repeat(limit), message("x".repeat(limit + 50)))
        assertEquals("x".repeat(limit - 1), message("x".repeat(limit - 1) + "\uD83D\uDE00"))
    }

    @Test
    fun `only the Claude Code launch reads a result by default`() {
        assertSame(ClaudeCodeResultReader, AgentLaunchSpec.claudeCode().resultReader)
        assertNull(AgentLaunchSpec(command = listOf("agent")).resultReader)
    }

    private companion object {

        const val PREAMBLE = """{"type":"system","subtype":"init"}
{"type":"user","message":{"content":[{"type":"tool_result","content":"{\"type\":\"result\"}"}]}}
"""

        const val SINGLE = """{"duration_api_ms":1559,"stop_reason":"end_turn","total_cost_usd":0.00522726,""" +
            """"usage":{"input_tokens":2,"cache_creation_input_tokens":24584,"cache_read_input_tokens":18046,""" +
            """"output_tokens":4},"modelUsage":{"claude-haiku-5-5":{"inputTokens":1210,"outputTokens":18,""" +
            """"cacheReadInputTokens":18046,"cacheCreationInputTokens":24584,"costUSD":0.00522726}},""" +
            """"is_error":false,"num_turns":1,"subtype":"success","result":"ok","type":"result",""" +
            """"duration_ms":1007,"result_index":0}""" + "\n"

        const val FIRST_OF_TWO = """{"type":"result","result":"one","result_index":0,"num_turns":1,""" +
            """"duration_ms":892,"total_cost_usd":0.00300503,"modelUsage":{"claude-haiku-5-5":{""" +
            """"inputTokens":1209,"outputTokens":17,"cacheReadInputTokens":25303,""" +
            """"cacheCreationInputTokens":13113}}}""" + "\n"

        const val SECOND_OF_TWO = """{"type":"result","result":"two","result_index":1,"num_turns":1,""" +
            """"duration_ms":767,"total_cost_usd":0.00708328,"modelUsage":{"claude-haiku-5-5":{""" +
            """"inputTokens":1211,"outputTokens":20,"cacheReadInputTokens":63718,""" +
            """"cacheCreationInputTokens":31575}}}""" + "\n"
    }
}
