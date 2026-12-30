package link.socket.ampere.dsl.config

import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.model.AIModel_Gemini
import link.socket.ampere.domain.ai.model.AIModel_OpenAI

/**
 * Type-safe references to Claude models for use in DSL.
 *
 * Example:
 * ```kotlin
 * val config = AnthropicConfig(model = Claude.Sonnet5)
 * ```
 */
object Claude {
    val Fable5_1 = AIModel_Claude.Fable_5_1
    val Opus5_6 = AIModel_Claude.Opus_5_6
    val Opus5_5 = AIModel_Claude.Opus_5_5
    val Opus5 = AIModel_Claude.Opus_5
    val Opus4_8 = AIModel_Claude.Opus_4_8
    val Opus4_7 = AIModel_Claude.Opus_4_7
    val Opus4_6 = AIModel_Claude.Opus_4_6
    val Opus4_5 = AIModel_Claude.Opus_4_5
    val Sonnet5_6 = AIModel_Claude.Sonnet_5_6
    val Sonnet5_5 = AIModel_Claude.Sonnet_5_5
    val Sonnet5 = AIModel_Claude.Sonnet_5
    val Sonnet4_6 = AIModel_Claude.Sonnet_4_6

    @Suppress("DEPRECATION")
    @Deprecated(
        "Anthropic shut claude-sonnet-4-5-20250929 down on 2026-11-30; every call to it fails.",
        ReplaceWith("Sonnet5_5"),
    )
    val Sonnet4_5 = AIModel_Claude.Sonnet_4_5
    val Haiku5_5 = AIModel_Claude.Haiku_5_5
    val Haiku4_5 = AIModel_Claude.Haiku_4_5
}

/**
 * Type-safe references to OpenAI GPT models for use in DSL.
 *
 * Example:
 * ```kotlin
 * val config = OpenAIConfig(model = GPT.GPT6_Sol)
 * ```
 */
object GPT {
    val GPT6_Sol = AIModel_OpenAI.GPT_6_Sol
    val GPT6_Luna = AIModel_OpenAI.GPT_6_Luna
    val GPT5_6_Sol = AIModel_OpenAI.GPT_5_6_Sol
    val GPT5_6_Terra = AIModel_OpenAI.GPT_5_6_Terra
    val GPT5_6_Luna = AIModel_OpenAI.GPT_5_6_Luna
    val GPT5_5 = AIModel_OpenAI.GPT_5_5
    val GPT5_4 = AIModel_OpenAI.GPT_5_4
    val GPT5_4_mini = AIModel_OpenAI.GPT_5_4_mini

    @Suppress("DEPRECATION")
    @Deprecated("OpenAI shuts gpt-5.1 down on 2027-04-01; every call to it fails from then.", ReplaceWith("GPT6_Sol"))
    val GPT5_1 = AIModel_OpenAI.GPT_5_1

    @Suppress("DEPRECATION")
    @Deprecated("OpenAI shut gpt-5 down on 2026-12-11; every call to it fails.", ReplaceWith("GPT6_Sol"))
    val GPT5 = AIModel_OpenAI.GPT_5

    @Suppress("DEPRECATION")
    @Deprecated("OpenAI shut gpt-5-mini down on 2026-12-11; every call to it fails.", ReplaceWith("GPT6_Luna"))
    val GPT5_mini = AIModel_OpenAI.GPT_5_mini

    @Suppress("DEPRECATION")
    @Deprecated("OpenAI shut gpt-5-nano down on 2026-12-11; every call to it fails.", ReplaceWith("GPT6_Luna"))
    val GPT5_nano = AIModel_OpenAI.GPT_5_nano
    val GPT4_1 = AIModel_OpenAI.GPT_4_1
    val GPT4_1_mini = AIModel_OpenAI.GPT_4_1_mini
    val GPT4o = AIModel_OpenAI.GPT_4o
    val GPT4o_mini = AIModel_OpenAI.GPT_4o_mini

    @Suppress("DEPRECATION")
    @Deprecated("OpenAI shut o4-mini down on 2026-10-23; every call to it fails.", ReplaceWith("GPT6_Luna"))
    val O4_mini = AIModel_OpenAI.o4_mini

    @Suppress("DEPRECATION")
    @Deprecated("OpenAI shut o3 down on 2026-12-11; every call to it fails.", ReplaceWith("GPT6_Sol"))
    val O3 = AIModel_OpenAI.o3

    @Suppress("DEPRECATION")
    @Deprecated("OpenAI shut o3-mini down on 2026-10-23; every call to it fails.", ReplaceWith("GPT6_Luna"))
    val O3_mini = AIModel_OpenAI.o3_mini
}

/**
 * Type-safe references to Google Gemini models for use in DSL.
 *
 * Example:
 * ```kotlin
 * val config = GeminiConfig(model = Gemini.Pro3_1_Preview)
 * ```
 */
object Gemini {
    val Carbon4 = AIModel_Gemini.Carbon_4

    @Suppress("DEPRECATION")
    @Deprecated(
        "Google shut gemini-4-argon down on 2026-12-15; it answers an existing project's calls with gemini-4-carbon.",
        ReplaceWith("Carbon4"),
    )
    val Argon4 = AIModel_Gemini.Argon_4
    val Pro3_1_Preview = AIModel_Gemini.Pro_3_1_Preview
    val Flash3_8 = AIModel_Gemini.Flash_3_8
    val Flash3_6 = AIModel_Gemini.Flash_3_6
    val Flash3_5_Lite = AIModel_Gemini.Flash_Lite_3_5

    @Deprecated(
        "Pointed at gemini-3-pro-latest, which Google never served. Now resolves to Gemini 3.1 Pro (Preview).",
        ReplaceWith("Pro3_1_Preview"),
    )
    val Pro3 = AIModel_Gemini.Pro_3_1_Preview

    @Suppress("DEPRECATION")
    @Deprecated(
        "Google shut gemini-2.5-pro down on 2026-12-01; it answers an existing project's calls with another model.",
        ReplaceWith("Flash3_8"),
    )
    val Pro2_5 = AIModel_Gemini.Pro_2_5

    @Suppress("DEPRECATION")
    @Deprecated(
        "Google shut gemini-2.5-flash down on 2026-12-01; it answers an existing project's calls with another model.",
        ReplaceWith("Flash3_5_Lite"),
    )
    val Flash2_5 = AIModel_Gemini.Flash_2_5
    val Flash2_5_Lite = AIModel_Gemini.Flash_Lite_2_5
}
