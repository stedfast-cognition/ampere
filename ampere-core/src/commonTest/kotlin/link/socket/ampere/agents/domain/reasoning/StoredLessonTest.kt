package link.socket.ampere.agents.domain.reasoning

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Instant
import link.socket.ampere.agents.config.AgentConfiguration
import link.socket.ampere.agents.domain.knowledge.Knowledge
import link.socket.ampere.agents.domain.knowledge.LessonNotes
import link.socket.ampere.agents.domain.outcome.ExecutionOutcome
import link.socket.ampere.agents.domain.status.TaskStatus
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.domain.agent.bundled.WriteCodeAgent
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Gemini
import link.socket.ampere.domain.ai.provider.AIProvider_Google

/**
 * AMPR-531: `learnings` holds the lesson, as a sentence a person can read, whichever LEARN route
 * wrote it. What was said about the lesson is in `notes`, and a plan's tally is in neither.
 */
class StoredLessonTest {

    private var prompt = ""

    // ==================== The model-backed route ====================

    @Test
    fun `the evaluator's sentence is the learnings and its notes are fields`() = runTest {
        val result = evaluate(
            """
            [{
              "approach": "Searching before writing",
              "pattern": "Drafts need fewer rewrites when the archive is searched first.",
              "reasoning": "Two drafts repeated old work.",
              "actionableAdvice": "Search the archive before drafting.",
              "confidence": "high",
              "evidenceCount": 2
            }]
            """.trimIndent(),
        )

        val lesson = assertIs<Knowledge.FromOutcome>(result.knowledge.single())
        assertEquals("Searching before writing", lesson.approach)
        assertEquals("Drafts need fewer rewrites when the archive is searched first.", lesson.learnings)
        assertEquals(
            LessonNotes(
                evidenceCount = 2,
                reasoning = "Two drafts repeated old work.",
                advice = "Search the archive before drafting.",
            ),
            lesson.notes,
        )
        assertEquals(Confidence.HIGH, lesson.confidence)
        assertTrue("Search the archive before drafting." in result.summaryIdea.description, "Perceive keeps the advice")
    }

    @Test
    fun `a reply with only the sentence still stores it and invents no notes`() = runTest {
        val result = evaluate("""[{"pattern": "Short plans finish.", "reasoning": null, "actionableAdvice": " "}]""")

        val lesson = assertIs<Knowledge.FromOutcome>(result.knowledge.single())
        assertEquals("Short plans finish.", lesson.learnings)
        assertEquals(LessonNotes(evidenceCount = 1), lesson.notes)
        assertTrue(lesson.approach.isNotBlank())
    }

    @Test
    fun `the evaluation prompt says who the lesson is for`() = runTest {
        evaluate("[]")

        assertTrue("shown to the person this agent works for" in prompt, prompt)
    }

    // ==================== The deterministic route ====================

    @Test
    fun `a plan's lesson names what worked and not the tally`() = runTest {
        val lesson = learnFrom("Search the archive.", "Draft a reply") { StepResult.success(it, details = "done") }

        assertEquals("This worked: Search the archive; Draft a reply.", lesson.learnings)
        assertEquals(LessonNotes(evidenceCount = 1), lesson.notes)
    }

    @Test
    fun `a failed plan's lesson says what did not work and why`() = runTest {
        val lesson = learnFrom("Search the archive", "Send the reply") { description ->
            if (description == "Send the reply") {
                StepResult.failure(description, error = "no address\n  at Mailer.kt:12")
            } else {
                StepResult.success(description)
            }
        }

        assertEquals(
            "This worked: Search the archive. This did not work: Send the reply (no address).",
            lesson.learnings,
        )
    }

    @Test
    fun `a plan whose every step was skipped stores no tally either`() = runTest {
        val lesson = learnFrom("Search the archive") { StepResult.skip(it, reason = "nothing to search") }

        assertFalse("Plan execution complete" in lesson.learnings, lesson.learnings)
    }

    @Test
    fun `an outcome that is not a plan's keeps its own report`() {
        val outcome = ExecutionOutcome.NoChanges.Success(
            executorId = "function",
            ticketId = "",
            taskId = goal.id,
            executionStartTimestamp = NOW,
            executionEndTimestamp = NOW,
            message = "Found three letters",
        )

        val knowledge = KnowledgeExtractor.extractDefault(outcome, goal, Plan.ForTask(goal))

        assertTrue("Found three letters" in knowledge.learnings)
        assertNull(knowledge.notes)
    }

    // ==================== Fixture ====================

    private val goal = step("goal", "Answer the letter")

    private fun step(id: String, description: String) =
        Task.Step(id = id, status = TaskStatus.Pending, description = description)

    private suspend fun learnFrom(
        vararg steps: String,
        run: (String) -> StepResult,
    ): Knowledge.FromOutcome {
        val plan = Plan.ForTask(goal, tasks = steps.mapIndexed { index, text -> step("step-$index", text) })
        val outcome = PlanExecutor().execute(plan, priorResults = emptyList()) { step, _ ->
            run(assertNotNull((step as Task.Step).description))
        }.outcome
        return KnowledgeExtractor.extractDefault(outcome, goal, plan)
    }

    private suspend fun evaluate(reply: String): EvaluationResult = OutcomeEvaluator(
        AgentLLMService(
            agentConfiguration = AgentConfiguration(
                agentDefinition = WriteCodeAgent,
                aiConfiguration = AIConfiguration_Default(AIProvider_Google, AIModel_Gemini.Flash_3_6),
                llmProvider = {
                    prompt = it
                    reply
                },
            ),
        ),
    ).evaluate(
        outcomes = listOf(
            ExecutionOutcome.NoChanges.Success(
                executorId = "plan",
                ticketId = "",
                taskId = "goal",
                executionStartTimestamp = NOW,
                executionEndTimestamp = NOW,
                message = "done",
            ),
        ),
        agentRole = "Scout",
    )

    private companion object {
        val NOW = Instant.fromEpochSeconds(1_700_000_000)
    }
}
