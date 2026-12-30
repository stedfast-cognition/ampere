package link.socket.ampere.agents.domain.routing.capability

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import link.socket.ampere.domain.ai.pricing.BundledProviderPricingCatalog
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.domain.ai.provider.AIProvider_Google
import link.socket.ampere.domain.ai.provider.AIProvider_OpenAI
import link.socket.ampere.domain.ai.provider.ProviderId

/**
 * Holds the rates the relay ranks by to the bundled pricing catalogue (AMPR-553).
 * They are authored in code because the seed is synchronous and the catalogue is
 * not, so without this a price could change in one and not the other.
 */
class ModelCostCatalogueGuardTest {

    private val bundledCloudModels: List<ModelDescriptor> =
        InMemoryModelDescriptorRegistry.defaultModelDescriptors().filterNot { it.executesLocally }

    @Test
    fun `every rated model is priced and every priced model is rated`() {
        assertEquals(
            InMemoryModelDescriptorRegistry.MODEL_RUNGS.keys,
            InMemoryModelDescriptorRegistry.MODEL_USD_PER_WATT.keys,
        )
    }

    @Test
    fun `every bundled model routes at the blend of its catalogue entry`() = runTest {
        assertTrue(bundledCloudModels.isNotEmpty())

        val drifted = bundledCloudModels.mapNotNull { model ->
            val catalogueRate = catalogueRate(model.providerId, model.modelName)
            "${model.modelName}: routes at ${model.routingCostPerWatt}, catalogue says $catalogueRate"
                .takeIf { model.routingCostPerWatt != catalogueRate }
        }

        assertTrue(drifted.isEmpty(), "MODEL_USD_PER_WATT differs from provider_pricing.v1.json: $drifted")
    }

    @Test
    fun `an unlisted model costs what its provider's flagship does`() = runTest {
        assertEquals(
            catalogueRate(AIProvider_Anthropic.id, "claude-opus-5-6"),
            InMemoryModelDescriptorRegistry.ANTHROPIC_USD_PER_WATT,
        )
        assertEquals(
            catalogueRate(AIProvider_Google.id, "gemini-4-carbon"),
            InMemoryModelDescriptorRegistry.GOOGLE_USD_PER_WATT,
        )
        assertEquals(
            catalogueRate(AIProvider_OpenAI.id, "gpt-6-sol"),
            InMemoryModelDescriptorRegistry.OPENAI_USD_PER_WATT,
        )
    }

    @Test
    fun `the blend weighs three input tokens to one output token`() {
        // (3 * 2.00 + 10.00) / 4 = 4.00 USD per million tokens, 0.004 per thousand.
        assertEquals(
            0.004,
            InMemoryModelDescriptorRegistry.blendedUsdPerWatt(2.0, 10.0),
            absoluteTolerance = 1e-12,
        )
    }

    private suspend fun catalogueRate(providerId: ProviderId, modelName: String): Double {
        val entry = assertNotNull(
            BundledProviderPricingCatalog.find(providerId, modelName),
            "$modelName has no entry in the pricing catalogue",
        )
        val firstTier = entry.tiers.first()
        return InMemoryModelDescriptorRegistry.blendedUsdPerWatt(
            inputUsdPerMillionTokens = firstTier.inputUsdPerMillionTokens,
            outputUsdPerMillionTokens = firstTier.outputUsdPerMillionTokens,
        )
    }
}
