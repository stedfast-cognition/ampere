package link.socket.ampere.agents.execution.executor

import kotlin.test.Test
import kotlin.test.assertEquals
import link.socket.ampere.agents.definition.SparkBasedAgent
import link.socket.ampere.agents.definition.code.CodeState
import link.socket.ampere.agents.domain.cognition.CognitiveAffinity
import link.socket.ampere.agents.domain.status.TaskStatus
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.agents.events.tickets.Ticket
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic

/**
 * The ticket a plan step's request carries, which is where a harness reads what the step is
 * for (AMPR-541): the parent task's text, or its id when it has none.
 */
class HarnessStepTicketTest {

    private val agent = SparkBasedAgent(
        agentId = "ticket-test-agent",
        cognitiveAffinity = CognitiveAffinity.ANALYTICAL,
        initialState = CodeState.blank,
        _aiConfiguration = AIConfiguration_Default(
            provider = AIProvider_Anthropic,
            model = AIModel_Claude.Sonnet_5,
        ),
    )

    @Test
    fun `the ticket is described by the goal's text and titled by its first line`() {
        val ticket = ticketUnder(parent("\nGreet the user on start-up\n\nThe greeting names the user.\n"))

        assertEquals("spark-task-goal-17", ticket.id)
        assertEquals("Greet the user on start-up", ticket.title)
        assertEquals("Greet the user on start-up\n\nThe greeting names the user.", ticket.description)
    }

    @Test
    fun `a goal with no text is still named by its id`() {
        val ticket = ticketUnder(parent("  "))

        assertEquals("spark-task-goal-17", ticket.id)
        assertEquals("goal-17", ticket.title)
        assertEquals(STEP.description, ticket.description)
    }

    private fun ticketUnder(parent: Task): Ticket =
        agent.buildPlanStepRequest(STEP, STEP.description, parent, priorResults = emptyList()).context.ticket

    private fun parent(description: String) =
        Task.Step(id = "goal-17", status = TaskStatus.Pending, description = description)

    private companion object {
        val STEP = Task.Step(id = "step-1", status = TaskStatus.Pending, description = "Add a greeting")
    }
}
