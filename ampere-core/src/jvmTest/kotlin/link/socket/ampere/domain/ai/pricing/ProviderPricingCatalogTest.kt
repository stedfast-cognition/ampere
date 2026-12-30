package link.socket.ampere.domain.ai.pricing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.model.AIModel_Gemini
import link.socket.ampere.domain.ai.model.AIModel_OpenAI
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.domain.ai.provider.AIProvider_Google
import link.socket.ampere.domain.ai.provider.AIProvider_OpenAI

class ProviderPricingCatalogTest {

    @Test
    fun `bundled pricing resource parses successfully`() = runTest {
        val catalog = BundledProviderPricingCatalog.load()

        assertEquals(1, catalog.version)
        assertEquals("USD", catalog.currency)
        assertEquals("2026-12-29", catalog.publishedAt)
        assertTrue(catalog.entries.isNotEmpty())
    }

    @Test
    fun `known provider and model pairs resolve to non zero pricing`() = runTest {
        val openAiPricing = BundledProviderPricingCatalog.find(
            providerId = "openai",
            modelId = "gpt-4.1",
        )
        val anthropicPricing = BundledProviderPricingCatalog.find(
            providerId = "anthropic",
            modelId = "claude-sonnet-5",
        )
        val googlePricing = BundledProviderPricingCatalog.find(
            providerId = "google",
            modelId = "gemini-2.5-flash",
        )

        assertNotNull(openAiPricing)
        assertNotNull(anthropicPricing)
        assertNotNull(googlePricing)
        assertTrue(openAiPricing.tiers.any { it.inputUsdPerMillionTokens > 0.0 && it.outputUsdPerMillionTokens > 0.0 })
        assertTrue(
            anthropicPricing.tiers.any { it.inputUsdPerMillionTokens > 0.0 && it.outputUsdPerMillionTokens > 0.0 },
        )
        assertTrue(googlePricing.tiers.any { it.inputUsdPerMillionTokens > 0.0 && it.outputUsdPerMillionTokens > 0.0 })
    }

    @Test
    fun `every bundled cloud model has a pricing entry`() = runTest {
        val bundled = AIModel_Claude.ALL_MODELS.map { AIProvider_Anthropic.id to it.name } +
            AIModel_OpenAI.ALL_MODELS.map { AIProvider_OpenAI.id to it.name } +
            AIModel_Gemini.ALL_MODELS.map { AIProvider_Google.id to it.name }

        val unpriced = bundled.filter { (providerId, modelId) ->
            BundledProviderPricingCatalog.find(providerId = providerId, modelId = modelId) == null
        }

        assertTrue(unpriced.isEmpty(), "bundled models with no pricing entry: $unpriced")
    }

    @Test
    fun `current generation models carry their published rates`() = runTest {
        val expected = mapOf(
            ("anthropic" to "claude-opus-5") to (5.0 to 25.0),
            ("anthropic" to "claude-sonnet-5") to (2.0 to 10.0),
            ("anthropic" to "claude-fable-5-1") to (10.0 to 50.0),
            ("openai" to "gpt-5.4") to (2.5 to 15.0),
            ("openai" to "gpt-5.5") to (5.0 to 30.0),
            ("openai" to "gpt-5.4-mini") to (0.75 to 4.5),
            ("google" to "gemini-3.1-pro-preview") to (2.0 to 12.0),
            // AMPR-488, read 2026-10-24.
            ("anthropic" to "claude-opus-5-5") to (4.0 to 20.0),
            ("anthropic" to "claude-sonnet-5-5") to (2.0 to 10.0),
            ("anthropic" to "claude-haiku-5-5") to (0.1 to 0.5),
            ("openai" to "gpt-6-sol") to (2.0 to 10.0),
            ("openai" to "gpt-6-luna") to (0.1 to 0.5),
            ("openai" to "gpt-5.6-terra") to (2.0 to 12.0),
            ("openai" to "gpt-5.6-luna") to (0.2 to 1.2),
            ("google" to "gemini-3.5-flash-lite") to (0.3 to 2.5),
            // AMPR-528, read 2026-12-29.
            ("anthropic" to "claude-opus-5-6") to (4.0 to 20.0),
            ("anthropic" to "claude-sonnet-5-6") to (2.0 to 10.0),
            ("google" to "gemini-4-carbon") to (4.0 to 20.0),
            // Shut down, but Google answers an existing project's calls at Carbon's price.
            ("google" to "gemini-4-argon") to (4.0 to 20.0),
            // The rates that start 2027-01-01, when Google's promotion (0.75 / 3.75) ends.
            ("google" to "gemini-3.8-flash") to (1.5 to 7.5),
            ("google" to "gemini-3.6-flash") to (1.5 to 7.5),
        )
        expected.forEach { (key, rates) ->
            val pricing =
                assertNotNull(BundledProviderPricingCatalog.find(providerId = key.first, modelId = key.second))
            val firstTier = pricing.tiers.first()
            assertEquals(rates.first, firstTier.inputUsdPerMillionTokens, "${key.second} input")
            assertEquals(rates.second, firstTier.outputUsdPerMillionTokens, "${key.second} output")
        }
    }

    @Test
    fun `the December 2026 rates carry their cached read and write prices`() = runTest {
        // AMPR-528, read 2026-12-29. Google charges for no Gemini 4 cache write before 2027-01-12.
        val expected = mapOf(
            ("anthropic" to "claude-opus-5-6") to (0.2 to 5.0),
            ("anthropic" to "claude-sonnet-5-6") to (0.1 to 2.5),
            ("google" to "gemini-4-carbon") to (0.2 to null),
            ("google" to "gemini-4-argon") to (0.2 to null),
            ("google" to "gemini-3.8-flash") to (0.15 to null),
            ("google" to "gemini-3.6-flash") to (0.15 to null),
        )
        expected.forEach { (key, rates) ->
            val pricing =
                assertNotNull(BundledProviderPricingCatalog.find(providerId = key.first, modelId = key.second))
            val tier = pricing.tiers.single()
            assertEquals(rates.first, tier.cacheReadUsdPerMillionTokens, "${key.second} cache read")
            assertEquals(rates.second, tier.cacheWriteUsdPerMillionTokens, "${key.second} cache write")
        }
    }

    @Test
    fun `an Anthropic cache read costs less than full input and a cache write costs more`() = runTest {
        suspend fun cost(read: Int? = null, write: Int? = null): Double = assertNotNull(
            ProviderPricingCalculator.estimateUsd(
                providerId = AIProvider_Anthropic.id,
                modelId = AIModel_Claude.Opus_5_5.name,
                inputTokens = 1_000_000,
                outputTokens = 0,
                cacheReadInputTokens = read,
                cacheWriteInputTokens = write,
            ),
        )

        val full = cost()

        assertEquals(4.0, full, absoluteTolerance = 0.0000001)
        assertEquals(full * 0.05, cost(read = 1_000_000), absoluteTolerance = 0.0000001)
        assertEquals(full * 1.25, cost(write = 1_000_000), absoluteTolerance = 0.0000001)
    }

    @Test
    fun `every tier knows its cache read rate and only a priced write exceeds full input`() = runTest {
        // Rates read 2026-12-21. OpenAI before gpt-5.6 and Google publish no charge for a write.
        BundledProviderPricingCatalog.load().entries.forEach { entry ->
            entry.tiers.forEach { tier ->
                val read = assertNotNull(tier.cacheReadUsdPerMillionTokens, "${entry.modelId} cache read")
                assertTrue(read < tier.inputUsdPerMillionTokens, "${entry.modelId} cache read is a discount")
                tier.cacheWriteUsdPerMillionTokens?.let { write ->
                    assertTrue(write > tier.inputUsdPerMillionTokens, "${entry.modelId} cache write is a surcharge")
                }
                if (entry.providerId == AIProvider_Anthropic.id) {
                    assertNotNull(tier.cacheWriteUsdPerMillionTokens, "${entry.modelId} cache write")
                }
            }
        }
    }
}
