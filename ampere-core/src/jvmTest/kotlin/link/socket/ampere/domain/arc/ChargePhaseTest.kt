package link.socket.ampere.domain.arc

import com.aallam.openai.api.chat.ChatChoice
import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.chat.Effort
import com.aallam.openai.api.model.ModelId
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import link.socket.ampere.agents.definition.SparkAgentFactory
import link.socket.ampere.agents.domain.event.GoalEvent
import link.socket.ampere.agents.domain.routing.capability.CapabilityRung
import link.socket.ampere.agents.domain.routing.capability.InMemoryModelDescriptorRegistry
import link.socket.ampere.agents.domain.routing.capability.ModelDescriptor
import link.socket.ampere.agents.domain.task.EffortLevel
import link.socket.ampere.agents.domain.task.ExecutionAssignment
import link.socket.ampere.agents.environment.workspace.ExecutionWorkspace
import link.socket.ampere.agents.events.InMemoryEventApi
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.model.AIModel_OpenAI
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.domain.ai.provider.AIProvider_OpenAI
import link.socket.ampere.goal.GoalBranch
import link.socket.ampere.llm.UpstreamLlmClient
import okio.FileSystem
import okio.Path.Companion.toPath

class ChargePhaseTest {

    @Test
    fun `project context extractor captures tech stack conventions architecture`() {
        val tempDir = createTempDirectory("charge-context")
        tempDir.resolve("README.md").writeText(
            """
            # SampleProject

            Sample description for testing.
            """.trimIndent(),
        )
        tempDir.resolve("AGENTS.md").writeText(
            """
            # AGENTS

            ## Important Dependencies
            - Kotlin
            - Ktor

            ## Kotlin Style
            - Use data classes

            ## Architecture
            - Layered modules
            """.trimIndent(),
        )

        val context = ProjectContextExtractor(tempDir.toString().toPath(), FileSystem.SYSTEM).extract()

        assertEquals("SampleProject", context.projectId)
        assertTrue(context.techStack.any { it.contains("Kotlin") })
        assertTrue(context.conventions.contains("data classes"))
        assertTrue(context.architecture.contains("Layered modules"))
    }

    @Test
    fun `goal tree builder splits goal into parts`() {
        val tree = GoalTreeBuilder().build("Ship login and add tests; update docs")

        assertEquals(3, tree.root.children.size)
        assertEquals(
            listOf("Ship login", "add tests", "update docs"),
            tree.root.children.map { it.description },
        )
    }

    @Test
    fun `agent spawner applies role and additional sparks`() {
        val tempDir = createTempDirectory("charge-agents")
        val projectRoot = tempDir.toString().toPath()

        val context = ProjectContext(
            projectId = "demo",
            description = "Demo project",
            repositoryRoot = projectRoot,
            architecture = "Layered",
            conventions = "Use Kotlin",
            techStack = listOf("Kotlin"),
            sources = listOf(ProjectContextSource(projectRoot / "README.md", "Demo")),
        )

        val arcConfig = ArcConfig(
            name = "demo-arc",
            agents = listOf(
                ArcAgentConfig(role = "pm", sparks = listOf("vision")),
                ArcAgentConfig(role = "code", sparks = listOf("kotlin")),
            ),
        )

        val spawnScope = CoroutineScope(SupervisorJob())
        val agents = try {
            ArcAgentSpawner(
                SparkAgentFactory(
                    scope = spawnScope,
                    workspace = ExecutionWorkspace(baseDirectory = "/tmp/ampr300-test-workspace"),
                ),
            ).spawn(arcConfig, context)
        } finally {
            spawnScope.cancel()
        }

        assertEquals(2, agents.size)

        val pmState = agents[0].cognitiveState
        assertTrue(pmState.contains("Role:Planning"))
        assertTrue(pmState.contains("Custom:vision"))

        val codeState = agents[1].cognitiveState
        assertTrue(codeState.contains("Role:Code"))
        assertTrue(codeState.contains("Language:Kotlin"))
    }

    @Test
    fun `charge phase produces full result`() = runTest {
        val tempDir = createTempDirectory("charge-phase")
        tempDir.resolve("README.md").writeText(
            """
            # ChargeProject

            Project description for charge phase.
            """.trimIndent(),
        )
        tempDir.resolve("AGENTS.md").writeText(
            """
            # AGENTS

            ## Dependencies
            - Kotlin

            ## Conventions
            - Use Kotlin style

            ## Architecture
            - Modular design
            """.trimIndent(),
        )

        val arcConfig = ArcConfig(
            name = "charge-arc",
            agents = listOf(
                ArcAgentConfig(role = "code"),
            ),
        )

        val result = ChargePhase(
            arcConfig = arcConfig,
            projectDir = tempDir.toString().toPath(),
            agentScope = backgroundScope,
        ).execute("Implement auth and add tests")

        assertEquals("ChargeProject", result.projectContext.projectId)
        assertTrue(result.projectContext.techStack.isNotEmpty())
        assertEquals("Implement auth and add tests", result.goalTree.root.description)
        assertEquals(1, result.agents.size)
    }

    /**
     * AMPR-419: Charge puts the tree it builds onto the Goal branch, and what it hands Flow is the
     * tree read back from the store — so a second Charge of the same run gets the stored tree and
     * forms nothing new.
     */
    @Test
    fun `charge phase persists its goal tree and hands back the stored one`() = runBlocking<Unit> {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val handle = InMemoryEventApi.open(agentId = CompletionManifestSink.DEFAULT_AGENT_ID, scope = scope)
        try {
            val branch = GoalBranch.over(handle.database, handle.api)
            val projectDir = chargeableProjectDir()
            val runId = "ampr419-charge"
            val userGoal = "Implement auth and add tests"
            fun charge() = ChargePhase(
                arcConfig = ArcConfig(name = "charge-goal-arc", agents = listOf(ArcAgentConfig(role = "code"))),
                projectDir = projectDir,
                agentScope = scope,
                runId = runId,
                goalBranch = branch,
            )
            suspend fun formedCount() =
                handle.repository.getAllEvents().getOrThrow().count { it is GoalEvent.GoalFormed }

            val first = charge().execute(userGoal)

            assertEquals(GoalTreeBuilder().build(userGoal), first.goalTree)
            assertEquals(first.goalTree, branch.tree(runId).getOrThrow())
            assertEquals(3, formedCount(), "one GoalFormed per node")

            val second = charge().execute(userGoal)

            assertEquals(first.goalTree, second.goalTree)
            assertEquals(3, formedCount(), "a tree already on the branch is not formed again")
        } finally {
            scope.cancel()
            handle.close()
        }
    }

    // --- A role that names its model (AMPR-557) -------------------------------------------

    @Test
    fun `a role naming a model at or above its floor is built on it and calls it`() {
        val calls = mutableListOf<Pair<ChatCompletionRequest, AIConfiguration>>()
        val agents = spawn(
            ArcConfig(
                name = "named",
                agents = listOf(
                    ArcAgentConfig(
                        role = "code",
                        minimumRung = CapabilityRung.THREE,
                        execution = ExecutionAssignment(model = NAMED.name, effort = EffortLevel.LOW),
                    ),
                    ArcAgentConfig(role = "qa"),
                ),
                minimumRung = CapabilityRung.ONE,
            ),
            transport = recordingTransport(calls),
        )

        val (named, other) = agents.map { it.agentConfiguration }
        assertEquals(AIConfiguration_Default(AIProvider_OpenAI, NAMED), named.aiConfiguration)
        assertNull(named.agentDefinition.minimumRung, "the floor was checked, not left to route the role")
        assertNull(named.cognitiveRelay)
        assertEquals(RUN_DEFAULT, other.aiConfiguration)
        assertEquals(CapabilityRung.ONE, other.agentDefinition.minimumRung, "a role naming nothing is as before")

        agents.first().callLLM("Say hello.")

        val (request, configuration) = calls.single()
        assertEquals(NAMED, configuration.model)
        assertEquals(Effort("low"), request.reasoningEffort)
    }

    @Test
    fun `a role naming only an effort keeps the run's model and its floor`() {
        val agent = spawn(
            ArcConfig(
                name = "effort",
                agents = listOf(
                    ArcAgentConfig(
                        role = "code",
                        minimumRung = CapabilityRung.THREE,
                        execution = ExecutionAssignment(effort = EffortLevel.HIGH),
                    ),
                ),
            ),
        ).single()

        assertEquals(RUN_DEFAULT, agent.agentConfiguration.aiConfiguration)
        assertEquals(CapabilityRung.THREE, agent.agentConfiguration.agentDefinition.minimumRung)
    }

    @Test
    fun `a name no bundled model has fails Charge by role before a goal is formed`() = runBlocking<Unit> {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val handle = InMemoryEventApi.open(agentId = CompletionManifestSink.DEFAULT_AGENT_ID, scope = scope)
        try {
            val failure = assertFailsWith<IllegalArgumentException> {
                ChargePhase(
                    arcConfig = naming("no-such-model"),
                    projectDir = chargeableProjectDir(),
                    agentScope = scope,
                    runId = "ampr557-charge",
                    goalBranch = GoalBranch.over(handle.database, handle.api),
                ).execute("Implement auth")
            }

            assertNames(failure, "code", "no-such-model")
            assertEquals(emptyList(), handle.repository.getAllEvents().getOrThrow())
        } finally {
            scope.cancel()
            handle.close()
        }
    }

    @Test
    fun `a named model below the role's floor or the Arc's fails Charge by role`() {
        val low = AIModel_Claude.Haiku_4_5.name
        listOf(
            naming(low, roleFloor = CapabilityRung.FOUR),
            naming(low, arcFloor = CapabilityRung.FOUR),
        ).forEach { arc ->
            assertNames(assertFailsWith<IllegalArgumentException> { spawn(arc) }, "code", low, "below")
        }
    }

    @Test
    fun `an unrated model fails Charge only when there is a floor to meet`() {
        val unrated = InMemoryModelDescriptorRegistry.defaultModelDescriptors()
            .map { if (it.modelName == NAMED.name) it.copy(rung = null) else it }

        val failure = assertFailsWith<IllegalArgumentException> {
            spawn(naming(NAMED.name, roleFloor = CapabilityRung.ONE), descriptors = unrated)
        }

        assertNames(failure, "code", NAMED.name, "no capability rung")
        assertEquals(1, spawn(naming(NAMED.name), descriptors = unrated).size)
    }

    private fun naming(model: String, roleFloor: CapabilityRung? = null, arcFloor: CapabilityRung? = null) =
        ArcConfig(
            name = "naming",
            agents = listOf(
                ArcAgentConfig(
                    role = "code",
                    minimumRung = roleFloor,
                    execution = ExecutionAssignment(model = model),
                ),
            ),
            minimumRung = arcFloor,
        )

    private fun assertNames(failure: Throwable, vararg parts: String) = parts.forEach { part ->
        assertTrue(part in failure.message.orEmpty(), "'$part' is not in: ${failure.message}")
    }

    private fun spawn(
        arc: ArcConfig,
        transport: UpstreamLlmClient? = null,
        descriptors: List<ModelDescriptor> = InMemoryModelDescriptorRegistry.defaultModelDescriptors(),
    ) = ArcAgentSpawner(
        agentFactory = SparkAgentFactory(
            scope = CoroutineScope(SupervisorJob()),
            workspace = ExecutionWorkspace(baseDirectory = "/tmp/ampr300-test-workspace"),
            defaultAiConfiguration = RUN_DEFAULT,
            upstreamLlmClient = transport,
        ),
        modelDescriptors = descriptors,
    ).spawn(arc, ProjectContextExtractor(chargeableProjectDir(), FileSystem.SYSTEM).extract())

    private fun recordingTransport(calls: MutableList<Pair<ChatCompletionRequest, AIConfiguration>>) =
        object : UpstreamLlmClient {
            override suspend fun call(
                request: ChatCompletionRequest,
                configuration: AIConfiguration,
            ): ChatCompletion {
                calls += request to configuration
                return ChatCompletion(
                    id = "rec",
                    created = 0L,
                    model = ModelId(configuration.model.name),
                    choices = listOf(ChatChoice(0, ChatMessage(role = ChatRole.Assistant, content = "hello"))),
                )
            }
        }

    /** A project [ChargePhase] accepts: sources present, with a tech stack, architecture and conventions. */
    private fun chargeableProjectDir() = createTempDirectory("charge-goal-branch").also { dir ->
        dir.resolve("README.md").writeText("# GoalBranchProject\n\nA project whose goals are persisted.")
        dir.resolve("AGENTS.md").writeText(
            """
            # AGENTS

            ## Dependencies
            - Kotlin

            ## Conventions
            - Use Kotlin style

            ## Architecture
            - Modular design
            """.trimIndent(),
        )
    }.toString().toPath()

    private companion object {
        /** Rated FOUR, and one that takes a reasoning effort. */
        val NAMED = AIModel_OpenAI.GPT_5_5
        val RUN_DEFAULT = AIConfiguration_Default(AIProvider_Anthropic, AIModel_Claude.Sonnet_5)
    }
}
