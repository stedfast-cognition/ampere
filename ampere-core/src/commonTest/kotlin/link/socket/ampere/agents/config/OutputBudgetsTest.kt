package link.socket.ampere.agents.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import link.socket.ampere.agents.domain.reasoning.AgentLLMService

/** AMPR-546: the output caps of the loop's own calls are a value with today's numbers as defaults. */
class OutputBudgetsTest {

    @Test
    fun `the defaults are the caps the loop always sent`() {
        val budgets = CognitiveConfig().outputBudgets

        assertEquals(500, budgets.perceive)
        assertEquals(1000, budgets.plan)
        assertEquals(1000, budgets.learn)
        assertEquals(4000, budgets.reasoningStep)
        assertEquals(
            AgentLLMService.DEFAULT_MAX_TOKENS,
            budgets.reasoningStep,
            "a reasoning step passed no cap before, so its default is the service's own",
        )
    }

    @Test
    fun `a budget that is not positive is refused by name`() {
        val built: Map<String, (Int) -> OutputBudgets> = mapOf(
            "perceive" to { tokens -> OutputBudgets(perceive = tokens) },
            "plan" to { tokens -> OutputBudgets(plan = tokens) },
            "learn" to { tokens -> OutputBudgets(learn = tokens) },
            "reasoningStep" to { tokens -> OutputBudgets(reasoningStep = tokens) },
        )

        built.forEach { (name, build) ->
            listOf(0, -1).forEach { tokens ->
                val refused = assertFailsWith<IllegalArgumentException>("$name = $tokens") { build(tokens) }
                assertTrue(refused.message.orEmpty().contains("the $name output budget"), refused.message)
            }
            build(1)
        }
    }

    @Test
    fun `a config serialized before budgets existed decodes with the defaults`() {
        val before = """{"phaseSparks":{"enabled":true},"reasoningSteps":{"execute":false}}"""

        val decoded = Json.decodeFromString(CognitiveConfig.serializer(), before)

        assertEquals(OutputBudgets(), decoded.outputBudgets)
        assertTrue(decoded.phaseSparks.enabled)
        assertEquals(false, decoded.reasoningSteps.execute)
    }

    @Test
    fun `a budget survives serialization`() {
        val config = CognitiveConfig(outputBudgets = OutputBudgets(plan = 3000))

        val encoded = Json.encodeToString(CognitiveConfig.serializer(), config)

        assertEquals(config, Json.decodeFromString(CognitiveConfig.serializer(), encoded))
    }
}
