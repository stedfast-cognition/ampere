package link.socket.ampere.domain.agent.bundled

import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.model.AIModel_Gemini
import link.socket.ampere.domain.ai.model.AIModel_OpenAI

private const val NAME: String = "Empty System Prompt"
private const val DESCRIPTION =
    "Flexible testing agent with customizable system prompts for experimental " +
        "AI interactions and prompt testing scenarios"

data class TestAgentAgent(
    override val prompt: String,
) : AgentDefinition.Bundled(
    name = NAME,
    description = DESCRIPTION,
    prompt = prompt,
    suggestedAIConfigurationBuilder = {
        aiConfiguration(
            AIModel_Claude.Opus_5,
            aiConfiguration(AIModel_OpenAI.GPT_5_6_Terra),
            aiConfiguration(AIModel_Gemini.Flash_3_8),
        )
    },
)
