package link.socket.ampere.agents.domain.cognition

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import link.socket.ampere.agents.domain.cognition.sparks.CognitivePhase
import link.socket.ampere.agents.domain.cognition.sparks.PhaseSpark
import link.socket.ampere.agents.domain.cognition.sparks.TaskSpark

/**
 * AMPR-524: what lasts the run is rendered ahead of what changes under it.
 *
 * A provider caches a prompt up to the first byte that differs from an earlier one, so the
 * claim is about bytes: the text ahead of the recalled context is one string, whatever the
 * phase, the recall and the task are.
 */
class SparkStackPromptOrderTest {

    private val charter = Spark.fromMarkdown(
        id = "Charter:archivist",
        body = "You keep the archive.\n\n## When Planning\n\nPlan like an archivist.",
        frontmatter = mapOf("role" to "Archivist"),
        contributeRole = true,
    )

    /** Says something at PLAN and at no other phase. */
    private val phaseRulesOnly = Spark.fromMarkdown(
        id = "Consumer:phase-rules",
        body = "## When Planning\n\nThree steps at most.",
    )

    private val library = Spark.fromMarkdown(id = "Consumer:library", body = "The library is on disk.")

    private val seat = SparkStack.withAffinity(CognitiveAffinity.ANALYTICAL)
        .with(charter, phaseRulesOnly, library)

    /** A consumer's own per-call spark, of no type Ampere knows. */
    private class PerCallSpark(
        override val lifetime: SparkLifetime,
        override val promptContribution: String,
        override val agentRole: String? = null,
        override val phaseContributions: Map<CognitivePhase, String> = emptyMap(),
    ) : Spark {
        override val name: String = "Consumer:per-call"
        override val allowedTools: Set<ToolId>? = null
        override val fileAccessScope: FileAccessScope? = null
    }

    @Test
    fun `the text ahead of the recalled context is one string at every phase and recall and task`() {
        // With nothing per-call on it, the prompt is exactly the part that lasts the run.
        val stable = seat.buildSystemPrompt()

        for (phase in CognitivePhase.entries) {
            for (recalled in listOf(null, "# Recalled context\n\n- a", "# Recalled context\n\n- b")) {
                for (task in listOf(null, "one", "two")) {
                    val pushed = listOfNotNull(
                        task?.let { TaskSpark.simple(taskId = it, title = it, description = it) },
                        PhaseSpark.forPhase(phase),
                        PerCallSpark(SparkLifetime.PHASE, "Domain guidance.", agentRole = "Cook at $phase"),
                    )
                    val prompt = seat.with(*pushed.toTypedArray())
                        .buildSystemPrompt(currentPhase = phase, recalledContext = recalled)

                    assertTrue(prompt.startsWith(stable), "$phase / $recalled / $task moved the seat: $prompt")
                    if (recalled != null) {
                        assertTrue(
                            prompt.removePrefix(stable).startsWith("\n---\n\n$recalled\n"),
                            "the recalled context comes straight after the seat: $prompt",
                        )
                    }
                }
            }
        }
    }

    /** AMPR-525: the same claim, made by the stack rather than found by a reader. */
    @Test
    fun `the rendered parts join to the prompt and the stable one never moves`() {
        for (preamble in listOf(null, "# Host")) {
            val stable = seat.buildSystemPrompt(preamble = preamble)

            for (phase in listOf(null) + CognitivePhase.entries) {
                for (recalled in listOf(null, "# Recalled context")) {
                    val stack = seat.with(
                        TaskSpark.simple(taskId = "t", title = "t", description = "t"),
                        PerCallSpark(SparkLifetime.PHASE, "Domain guidance.", agentRole = "Cook at $phase"),
                    )
                    val parts = stack.renderSystemPrompt(phase, preamble, recalled)

                    assertEquals(stable, parts.stable, "$preamble / $phase / $recalled moved the stable part")
                    assertEquals(stack.buildSystemPrompt(phase, preamble, recalled), parts.text)
                    assertTrue(parts.changing.startsWith("\n---\n\n"), "the rule goes with what it introduces")
                }
            }
        }
    }

    @Test
    fun `a stack with nothing that changes has an empty changing part`() {
        val parts = seat.renderSystemPrompt()

        assertEquals("", parts.changing)
        assertEquals(seat.buildSystemPrompt(), parts.stable)
    }

    @Test
    fun `the parts come in order whatever order the sparks were pushed in`() {
        val prompt = SparkStack.withAffinity(CognitiveAffinity.ANALYTICAL)
            .with(
                PhaseSpark.Plan,
                TaskSpark.simple(taskId = "t-1", title = "File it", description = "File the letter."),
                charter,
                library,
            )
            .buildSystemPrompt(
                currentPhase = CognitivePhase.PLAN,
                preamble = "# Host",
                recalledContext = "# Recalled context",
            )

        val order = listOf(
            "# Host",
            "# Cognitive Context",
            "You keep the archive.",
            "The library is on disk.",
            "# Recalled context",
            "### When Planning (Charter:archivist)\n\nPlan like an archivist.",
            "## Current Task",
            "## Cognitive Phase: PLAN",
        )
        val positions = order.map { prompt.indexOf(it) }
        assertTrue(positions.none { it < 0 }, "every part is rendered, found at $positions: $prompt")
        assertEquals(positions.sorted(), positions, "in this order: $order")
    }

    @Test
    fun `every gathered phase section names the spark it came from`() {
        val prompt = seat.buildSystemPrompt(CognitivePhase.PLAN)

        assertTrue(
            prompt.endsWith(
                """
                |The library is on disk.
                |
                |---
                |
                |### When Planning (Charter:archivist)
                |
                |Plan like an archivist.
                |
                |---
                |
                |### When Planning (Consumer:phase-rules)
                |
                |Three steps at most.
                |
                """.trimMargin(),
            ),
            prompt,
        )
    }

    @Test
    fun `a spark with only phase sections adds nothing at a phase it has no section for`() {
        val without = SparkStack.withAffinity(CognitiveAffinity.ANALYTICAL).with(charter, library)

        for (phase in CognitivePhase.entries - CognitivePhase.PLAN) {
            assertEquals(without.buildSystemPrompt(phase), seat.buildSystemPrompt(phase), "at $phase")
        }
        assertEquals(without.buildSystemPrompt(), seat.buildSystemPrompt(), "and with no phase at all")
    }

    /** The bytes v0.27.0 rendered for this stack, written out. */
    @Test
    fun `a stack with no recall and no phase and no task renders as it did`() {
        val prompt = SparkStack.withAffinity(CognitiveAffinity.ANALYTICAL)
            .with(charter, library)
            .buildSystemPrompt()

        assertEquals(
            "# Cognitive Context\n\n**Affinity:** ANALYTICAL\n**Role:** Archivist\n\n" +
                CognitiveAffinity.ANALYTICAL.promptFragment +
                "\n\n---\n\nYou keep the archive.\n\n---\n\nThe library is on disk.\n",
            prompt,
        )
    }

    @Test
    fun `a per-call spark keeps its role and phase section beside it and out of the header`() {
        val prompt = SparkStack.withAffinity(CognitiveAffinity.ANALYTICAL)
            .with(
                PerCallSpark(
                    lifetime = SparkLifetime.PHASE,
                    promptContribution = "Season to taste.",
                    agentRole = "Cook",
                    phaseContributions = mapOf(CognitivePhase.PLAN to "Shop first."),
                ),
                charter,
            )
            .buildSystemPrompt(CognitivePhase.PLAN)

        assertTrue(prompt.contains("**Affinity:** ANALYTICAL\n**Role:** Archivist\n"), prompt)
        assertTrue(
            prompt.endsWith("\n---\n\n**Role:** Cook\n\nSeason to taste.\n\n### When Planning\n\nShop first.\n"),
            prompt,
        )
    }

    @Test
    fun `a consumer's own task spark renders ahead of the phase`() {
        val prompt = seat
            .with(PhaseSpark.Execute, PerCallSpark(SparkLifetime.TASK, "Work order 7."))
            .buildSystemPrompt(CognitivePhase.EXECUTE)

        assertTrue(prompt.indexOf("Work order 7.") in 0 until prompt.indexOf("## Cognitive Phase: EXECUTE"), prompt)
    }

    @Test
    fun `an empty per-call spark writes no rule`() {
        val pushed = seat.with(PerCallSpark(SparkLifetime.PHASE, promptContribution = " "))

        assertEquals(seat.buildSystemPrompt(), pushed.buildSystemPrompt())
        assertFalse(pushed.buildSystemPrompt().trimEnd().endsWith("---"))
    }
}
