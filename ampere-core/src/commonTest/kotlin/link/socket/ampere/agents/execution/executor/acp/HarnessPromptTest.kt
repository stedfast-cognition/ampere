package link.socket.ampere.agents.execution.executor.acp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.datetime.Instant
import link.socket.ampere.agents.domain.cognition.FileAccessScope
import link.socket.ampere.agents.domain.status.TaskStatus
import link.socket.ampere.agents.domain.status.TicketStatus
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.agents.environment.workspace.ExecutionWorkspace
import link.socket.ampere.agents.events.tickets.Ticket
import link.socket.ampere.agents.events.tickets.TicketPriority
import link.socket.ampere.agents.events.tickets.TicketType
import link.socket.ampere.agents.execution.request.ExecutionContext
import link.socket.ampere.agents.execution.request.ExecutionRequest

/**
 * What a harness is told (AMPR-541): the goal under `# Task`, once, the step under
 * `# This step`, and the rules of the kind of step it is.
 */
class HarnessPromptTest {

    @Test
    fun `a one line goal is the task and is stated once`() {
        val prompt = render(title = GOAL, description = GOAL)

        assertEquals(GOAL, prompt.section("# Task"))
        assertEquals(STEP, prompt.section("# This step"))
    }

    @Test
    fun `a goal of several lines is stated in full under its first line`() {
        val goal = "$GOAL\n\nThe greeting names the user."

        val prompt = render(title = GOAL, description = goal)

        assertEquals("$GOAL\n\n$goal", prompt.section("# Task"))
    }

    @Test
    fun `a description that is the step's own text is not repeated under the task`() {
        val prompt = render(title = "goal-17", description = STEP)

        assertEquals("goal-17", prompt.section("# Task"))
        assertEquals(STEP, prompt.section("# This step"))
    }

    @Test
    fun `a step that asks for a change is told to make it and to summarise it`() {
        val rules = render(title = GOAL, description = GOAL).section("# Rules")

        assertTrue(rules.contains("Make the change directly in the working tree"), rules)
        assertTrue(rules.contains("short summary of what you changed"), rules)
        assertFalse(rules.contains("Change nothing"), rules)
    }

    @Test
    fun `a read only step is told to change nothing and to reply with the answer`() {
        val prompt = render(title = GOAL, description = GOAL, scope = FileAccessScope.ReadOnly, readOnly = true)
        val rules = prompt.section("# Rules")

        assertTrue(rules.contains("Change nothing"), rules)
        assertTrue(rules.contains("reply with the answer"), rules)
        assertFalse(rules.contains("Make the change"), rules)
        assertTrue(prompt.section("# File access").contains("May write: nothing"), prompt)
    }

    /** The text under [heading], up to the next heading. */
    private fun String.section(heading: String): String =
        substringAfter("$heading\n").substringBefore("\n# ").trim()

    private fun render(
        title: String,
        description: String,
        scope: FileAccessScope? = null,
        readOnly: Boolean = false,
    ): String {
        val epoch = Instant.fromEpochSeconds(0)
        val request = ExecutionRequest(
            context = ExecutionContext.NoChanges(
                actorId = "agent-1",
                executorId = "fake-acp",
                ticket = Ticket(
                    id = "ticket-1",
                    title = title,
                    description = description,
                    type = TicketType.TASK,
                    priority = TicketPriority.LOW,
                    status = TicketStatus.InProgress,
                    assignedAgentId = "agent-1",
                    createdByAgentId = "agent-1",
                    createdAt = epoch,
                    updatedAt = epoch,
                ),
                task = Task.Step(id = "step-1", status = TaskStatus.Pending, description = STEP),
                instructions = STEP,
            ),
        )
        return HarnessPrompt.render(request, ExecutionWorkspace("/work"), scope, readOnly)
    }

    private companion object {
        const val GOAL = "Greet the user on start-up"
        const val STEP = "Add a greeting function"
    }
}
