package link.socket.ampere.agents.domain.reasoning

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Instant
import link.socket.ampere.agents.config.AgentConfiguration
import link.socket.ampere.agents.domain.outcome.StepOutcome
import link.socket.ampere.agents.domain.status.TaskStatus
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.domain.agent.bundled.WriteCodeAgent
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Gemini
import link.socket.ampere.domain.ai.provider.AIProvider_Google

/**
 * AMPR-450 (AMPR-385 row H20): the planner's `requiresPreviousStep` becomes
 * [Task.Step.dependsOn].
 *
 * The prompt has asked for the key on every plan since there were plans, and nothing
 * read it back. `true` is a dependency on the step immediately before; `false`, a
 * missing key, and `true` on a first step with nothing before it are no dependency.
 * The prompt itself is unchanged — `PlanningPromptGoldenTest` pins its bytes.
 *
 * AMPR-536: a step can also name any earlier steps by number, in a `dependsOn` array. The
 * parser reads it on every plan; the prompt asks for it only when the caller says to.
 */
class PlanGeneratorDependsOnTest {

    private val task = Task.Step(
        id = "task-1",
        status = TaskStatus.Pending,
        description = "Answer the thread",
    )

    @Test
    fun `requiresPreviousStep true depends on the step before and false or missing depends on nothing`() =
        runTest {
            val plan = generatorRespondingWith(FOUR_STEPS).generate(
                task = task,
                ideas = emptyList(),
                agentRole = "Engineer",
            )

            assertEquals(
                listOf(
                    emptyList(),
                    emptyList(),
                    listOf("step-2-task-1"),
                    emptyList(),
                ),
                plan.tasks.map { (it as Task.Step).dependsOn },
                "true on the first step has nothing before it; false and missing are independent",
            )
        }

    @Test
    fun `a later cycle's dependency names the step by its cycle id`() = runTest {
        val plan = generatorRespondingWith(FOUR_STEPS).generate(
            task = task,
            ideas = emptyList(),
            agentRole = "Engineer",
            priorResults = listOf(EARLIER_RESULT),
            cycle = 2,
        )

        assertEquals(
            listOf("c2-step-2-task-1"),
            (plan.tasks[2] as Task.Step).dependsOn,
            "the id the plan actually holds",
        )
    }

    @Test
    fun `a code plan has nowhere to put a dependency and is unchanged`() = runTest {
        val codeGoal = Task.CodeChange(
            id = "task-1",
            status = TaskStatus.Pending,
            description = "Answer the thread",
        )
        val plan = generatorRespondingWith(FOUR_STEPS).generate(
            task = codeGoal,
            ideas = emptyList(),
            agentRole = "Engineer",
        )

        assertEquals(4, plan.tasks.size)
        assertEquals(
            Task.CodeChange(id = "step-3-task-1", status = TaskStatus.Pending, description = "Draft the reply"),
            plan.tasks[2],
        )
    }

    @Test
    fun `a dependsOn array names every earlier step the step needs`() = runTest {
        assertEquals(
            listOf("step-1-task-1", "step-3-task-1"),
            dependenciesOfStepFour(""""dependsOn": [1, 3]"""),
        )
    }

    @Test
    fun `a dependsOn number that is not an earlier step is dropped`() = runTest {
        assertEquals(
            listOf("step-2-task-1"),
            dependenciesOfStepFour(""""dependsOn": [4, 2, 5, 0, -1, 2, null, "the search", [1]]"""),
            "itself, a later step, zero, a negative, a repeat and anything that is not a number",
        )
    }

    @Test
    fun `a dependsOn array wins over requiresPreviousStep and an empty one means none`() = runTest {
        assertEquals(
            listOf("step-1-task-1"),
            dependenciesOfStepFour(""""dependsOn": [1], "requiresPreviousStep": true"""),
        )
        assertEquals(
            emptyList(),
            dependenciesOfStepFour(""""dependsOn": [], "requiresPreviousStep": true"""),
        )
    }

    @Test
    fun `a dependsOn that is not an array leaves requiresPreviousStep to answer`() = runTest {
        assertEquals(
            listOf("step-3-task-1"),
            dependenciesOfStepFour(""""dependsOn": null, "requiresPreviousStep": true"""),
        )
    }

    @Test
    fun `the prompt asks for dependsOn only when told to`() = runTest {
        val byDefault = promptFor(namesDependencies = false)
        assertContains(byDefault, "\"requiresPreviousStep\": true/false")
        assertFalse("dependsOn" in byDefault, byDefault)

        val asked = promptFor(namesDependencies = true)
        assertContains(asked, "\"dependsOn\": [numbers of earlier steps]")
        assertContains(asked, "A step is shown the results of the steps it lists and no others")
        assertFalse("requiresPreviousStep" in asked, asked)
        assertFalse("Work already done" in asked, "a first cycle has none to speak of")
    }

    @Test
    fun `a later cycle's planner is told earlier work cannot be listed`() = runTest {
        val asked = promptFor(namesDependencies = true, priorResults = listOf(EARLIER_RESULT))

        assertContains(asked, "Work already done is not a step of this plan and cannot be listed.")
    }

    /** What step 4 of a plan depends on when its dependency keys are [keys]. */
    private suspend fun dependenciesOfStepFour(keys: String): List<String> {
        val free = """{ "description": "Read", "toolToUse": null }"""
        val plan = generatorRespondingWith(
            """{ "steps": [$free, $free, $free, { "description": "Draft", "toolToUse": null, $keys }, $free] }""",
        ).generate(task = task, ideas = emptyList(), agentRole = "Engineer")

        assertEquals(5, plan.tasks.size, "the plan parsed")
        return (plan.tasks[3] as Task.Step).dependsOn
    }

    private suspend fun promptFor(
        namesDependencies: Boolean,
        priorResults: List<StepOutcome> = emptyList(),
    ): String {
        val prompts = mutableListOf<String>()
        generatorRespondingWith(FOUR_STEPS, prompts).generate(
            task = task,
            ideas = emptyList(),
            agentRole = "Engineer",
            priorResults = priorResults,
            namesDependencies = namesDependencies,
        )
        return prompts.single()
    }

    private fun generatorRespondingWith(
        response: String,
        prompts: MutableList<String> = mutableListOf(),
    ): PlanGenerator = PlanGenerator(
        AgentLLMService(
            agentConfiguration = AgentConfiguration(
                agentDefinition = WriteCodeAgent,
                aiConfiguration = AIConfiguration_Default(AIProvider_Google, AIModel_Gemini.Flash_3_6),
                llmProvider = { prompt ->
                    prompts += prompt
                    response
                },
            ),
        ),
    )

    private companion object {
        val EARLIER_RESULT = StepOutcome.Success(
            id = "step-1-task-1",
            stepDescription = "searched",
            startTimestamp = Instant.fromEpochSeconds(0),
            endTimestamp = Instant.fromEpochSeconds(0),
            details = "found it",
        )

        const val FOUR_STEPS = """
            {
              "steps": [
                { "description": "Search the archive", "toolToUse": null, "requiresPreviousStep": true },
                { "description": "Read the thread", "toolToUse": null, "requiresPreviousStep": false },
                { "description": "Draft the reply", "toolToUse": null, "requiresPreviousStep": true },
                { "description": "Note the outcome", "toolToUse": null }
              ],
              "estimatedComplexity": 4,
              "requiresHumanInput": false
            }
        """
    }
}
