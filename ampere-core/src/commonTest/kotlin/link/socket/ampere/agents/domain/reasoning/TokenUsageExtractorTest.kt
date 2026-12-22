package link.socket.ampere.agents.domain.reasoning

import ai.koog.prompt.message.ResponseMetaInfo
import com.aallam.openai.api.core.Usage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.datetime.Clock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import link.socket.ampere.api.model.TokenUsage

class TokenUsageExtractorTest {

    @Test
    fun `maps OpenAI usage into AMPERE token usage`() {
        val usage = Usage(
            promptTokens = 1247,
            completionTokens = 892,
            totalTokens = 2139,
        )

        val extracted = TokenUsageExtractor.fromOpenAiUsage(usage)

        assertEquals(
            TokenUsage(
                inputTokens = 1247,
                outputTokens = 892,
            ),
            extracted,
        )
    }

    @Test
    fun `maps response metadata into AMPERE token usage including cost`() {
        val metaInfo = ResponseMetaInfo.create(
            clock = Clock.System,
            totalTokensCount = 2139,
            inputTokensCount = 1247,
            outputTokensCount = 892,
            metadata = buildJsonObject {
                put("estimatedCost", 0.0031)
            },
        )

        val extracted = TokenUsageExtractor.fromResponseMetaInfo(metaInfo)

        assertEquals(
            TokenUsage(
                inputTokens = 1247,
                outputTokens = 892,
                estimatedCost = 0.0031,
            ),
            extracted,
        )
    }

    @Test
    fun `returns empty token usage when provider metadata is absent`() {
        assertEquals(TokenUsage(), TokenUsageExtractor.fromOpenAiUsage(null))
        assertEquals(TokenUsage(), TokenUsageExtractor.fromResponseMetaInfo(null))
    }

    @Test
    fun `reads cached input counts from an OpenAI shaped usage object`() {
        val usage = json(
            """
            {
              "prompt_tokens": 2006,
              "completion_tokens": 300,
              "total_tokens": 2306,
              "prompt_tokens_details": { "cached_tokens": 1920, "cache_write_tokens": 64, "audio_tokens": 0 }
            }
            """,
        )

        assertEquals(
            TokenUsage(
                inputTokens = 2006,
                outputTokens = 300,
                cacheReadInputTokens = 1920,
                cacheWriteInputTokens = 64,
            ),
            TokenUsageExtractor.fromOpenAiUsageObject(usage),
        )
    }

    @Test
    fun `a cache count the provider leaves out stays null rather than zero`() {
        val usage =
            json("""{ "prompt_tokens": 10, "completion_tokens": 2, "prompt_tokens_details": { "cached_tokens": 0 } }""")

        val extracted = TokenUsageExtractor.fromOpenAiUsageObject(usage)

        assertEquals(0, extracted.cacheReadInputTokens)
        assertNull(extracted.cacheWriteInputTokens)
    }

    @Test
    fun `an envelope without cache counts yields nothing`() {
        val envelopes = listOf(
            "{}",
            """{ "usage": null }""",
            """{ "usage": { "prompt_tokens": 10, "completion_tokens": 2 } }""",
            """{ "usage": { "prompt_tokens": 10, "completion_tokens": 2, "prompt_tokens_details": null } }""",
            """{ "usage": { "prompt_tokens": 10, "completion_tokens": 2, "prompt_tokens_details": {} } }""",
        )

        envelopes.forEach { envelope ->
            assertNull(TokenUsageExtractor.cachedUsageFromOpenAiEnvelope(json(envelope)), envelope)
        }
    }

    @Test
    fun `absent cache counts are not encoded`() {
        val encoded = Json { encodeDefaults = true }
            .encodeToJsonElement(TokenUsage.serializer(), TokenUsage(inputTokens = 1, outputTokens = 2))

        assertEquals(setOf("inputTokens", "outputTokens", "estimatedCost"), encoded.jsonObject.keys)
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
}
