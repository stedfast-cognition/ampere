package link.socket.ampere.propel

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import link.socket.ampere.agents.domain.cognition.sparks.CognitivePhase
import link.socket.ampere.agents.domain.routing.CapabilityRoutingDefaults
import link.socket.ampere.agents.domain.routing.CognitiveRelay
import link.socket.ampere.agents.domain.routing.CognitiveRelayImpl
import link.socket.ampere.agents.domain.routing.ExecutionTags
import link.socket.ampere.agents.domain.routing.RelayConfig
import link.socket.ampere.agents.domain.routing.RoutingRule
import link.socket.ampere.agents.domain.routing.capability.CapabilityRung
import link.socket.ampere.agents.domain.routing.capability.InMemoryModelDescriptorRegistry
import link.socket.ampere.agents.domain.task.EffortLevel
import link.socket.ampere.agents.domain.task.ExecutionAssignment
import link.socket.ampere.agents.domain.task.Task
import link.socket.ampere.agents.events.InMemoryEventDoor
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.model.AIModel_OpenAI
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.domain.ai.provider.AIProvider_OpenAI
import link.socket.ampere.roster.PhaseExecution
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.RosterConfig

/**
 * AMPR-547: a role's model, effort and rung floor per cognitive phase are on the calls its
 * hosted seat makes in that phase, and only a declared floor lowers a floor.
 *
 * Read off what the transport was sent. The relay holds a tag rule per declared model ahead
 * of the bundled capability rules, over the bundled catalogue. Floors are asserted by rung,
 * never by which model won: prices move the winner.
 *
 * `runBlocking`, not `runTest`: a door's publish hops to the IO dispatcher and a virtual
 * clock walks straight past it.
 */
class HostedRunPhaseRoutingTest {

    private lateinit var scope: CoroutineScope
    private lateinit var door: InMemoryEventDoor.Handle
    private val registry = InMemoryModelDescriptorRegistry()

    @BeforeTest
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        door = InMemoryEventDoor.open(agentId = SDK_ID, scope = scope)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        door.close()
    }

    @Test
    fun `a small model named for PERCEIVE and LEARN serves those two and no other phase`() = runBlocking<Unit> {
        val small = PhaseExecution(ExecutionAssignment(model = SMALL_MODEL))

        val served = modelByCall(
            role(
                execution = ExecutionAssignment(model = BIG_MODEL),
                phases = mapOf(CognitivePhase.PERCEIVE to small, CognitivePhase.LEARN to small),
            ),
        )

        assertEquals(
            mapOf(
                PERCEIVE to SMALL.model.name,
                PLAN to BIG.model.name,
                STEP to BIG.model.name,
                LEARN to SMALL.model.name,
            ),
            served,
        )
    }

    @Test
    fun `a declared phase floor below the role's is honoured on that phase only`() = runBlocking<Unit> {
        val served = modelByCall(
            role(
                minimumRung = CapabilityRung.THREE,
                phases = mapOf(CognitivePhase.PERCEIVE to PhaseExecution(minimumRung = CapabilityRung.ONE)),
            ),
        )

        assertEquals(setOf(PERCEIVE, PLAN, STEP, LEARN), served.keys)
        assertTrue(rungOf(served.getValue(PERCEIVE)) < CapabilityRung.THREE, "$served")
        (served - PERCEIVE).forEach { (call, model) ->
            assertTrue(rungOf(model) >= CapabilityRung.THREE, "$call was served by $model")
        }
    }

    @Test
    fun `a phase's model below the role's floor sends no request`() = runBlocking<Unit> {
        assertTrue(rungOf(SMALL.model.name) < CapabilityRung.THREE, "the premise of this test")

        val served = modelByCall(
            role(
                minimumRung = CapabilityRung.THREE,
                phases = mapOf(CognitivePhase.PERCEIVE to PhaseExecution(ExecutionAssignment(model = SMALL_MODEL))),
            ),
        )

        assertEquals(setOf(PLAN, STEP, LEARN), served.keys, "naming a model lowers no floor")
    }

    @Test
    fun `the same model with the phase's floor declared is served`() = runBlocking<Unit> {
        val served = modelByCall(
            role(
                minimumRung = CapabilityRung.THREE,
                phases = mapOf(
                    CognitivePhase.PERCEIVE to PhaseExecution(
                        execution = ExecutionAssignment(model = SMALL_MODEL),
                        minimumRung = CapabilityRung.ONE,
                    ),
                ),
            ),
        )

        assertEquals(SMALL.model.name, served[PERCEIVE])
    }

    @Test
    fun `a planned step records the assignment of EXECUTE`() = runBlocking<Unit> {
        val run = open(
            role(
                execution = ExecutionAssignment(model = BIG_MODEL, effort = EffortLevel.LOW),
                phases = mapOf(
                    CognitivePhase.EXECUTE to PhaseExecution(ExecutionAssignment(effort = EffortLevel.HIGH)),
                ),
            ),
            transport(),
            relay(),
        )

        val step = run.plan.tasks.single() as Task.Step
        assertEquals(ExecutionAssignment(model = BIG_MODEL, effort = EffortLevel.HIGH), step.execution)
        run.close()
    }

    @Test
    fun `a floor on a seat with no relay is refused at open`() = runBlocking<Unit> {
        val floored = listOf(
            role(minimumRung = CapabilityRung.TWO),
            role(phases = mapOf(CognitivePhase.PLAN to PhaseExecution(minimumRung = CapabilityRung.TWO))),
        )

        floored.forEach { role ->
            val transport = transport()
            val refusal = assertFailsWith<IllegalArgumentException> { open(role, transport, relay = null) }
            assertTrue(refusal.message.orEmpty().contains(HOST_ROLE.value), refusal.message)
            assertTrue(refusal.message.orEmpty().contains("cognitiveRelay"), refusal.message)
            assertEquals(0, transport.callCount)
        }
    }

    // ========================================================================
    // Fixture
    // ========================================================================

    private fun role(
        execution: ExecutionAssignment? = null,
        minimumRung: CapabilityRung? = null,
        phases: Map<CognitivePhase, PhaseExecution> = emptyMap(),
    ) = RoleConfig(
        id = HOST_ROLE,
        title = "Host",
        instructions = PromptRef(id = "test-prompt", version = 1),
        execution = execution,
        minimumRung = minimumRung,
        phases = phases,
    )

    private fun relay(): CognitiveRelay = CognitiveRelayImpl(
        initialConfig = RelayConfig(
            rules = listOf(
                RoutingRule.ByTag(ExecutionTags.model(SMALL_MODEL), SMALL),
                RoutingRule.ByTag(ExecutionTags.model(BIG_MODEL), BIG),
            ) + CapabilityRoutingDefaults.cloudCapabilityRules(),
        ),
        registry = registry,
    )

    private fun transport() = CountingUpstreamLlmClient { prompt ->
        when (callOf(prompt)) {
            PERCEIVE -> PERCEPTION_JSON
            PLAN -> planJson(planStep("Decide the approach", toolToUse = null, seat = HOST_ROLE.value))
            STEP -> "the approach is decided"
            else -> "[]"
        }
    }

    private fun callOf(prompt: String): String = when {
        prompt.contains("perception module") -> PERCEIVE
        prompt.contains("You are carrying out one step of a plan") -> STEP
        prompt.contains("learning module") -> LEARN
        else -> PLAN
    }

    /** One run of [role] to its close, as the model each kind of call was sent to. */
    private suspend fun modelByCall(role: RoleConfig): Map<String, String> {
        val transport = transport()
        val run = open(role, transport, relay())
        assertEquals(RunStatus.Succeeded, run.execute().status)
        run.close()

        val calls = transport.prompts.zip(transport.requests).map { (prompt, request) ->
            callOf(prompt) to request.model.id
        }
        assertEquals(calls.size, calls.toMap().size, "one call of each kind: $calls")
        return calls.toMap()
    }

    private suspend fun rungOf(modelName: String): CapabilityRung =
        checkNotNull(registry.descriptorFor(modelName)?.rung) { "$modelName is unrated" }

    private suspend fun open(
        role: RoleConfig,
        transport: CountingUpstreamLlmClient,
        relay: CognitiveRelay?,
    ): HostedRun = rosterRunHost(createEventApi = door::doorFor, agentScope = scope).open(
        roster = RosterConfig(host = HOST_ROLE, roles = listOf(role)),
        seats = mapOf(
            HOST_ROLE to HostedAgent(
                id = "seat-host",
                role = HOST_ROLE,
                aiConfiguration = DEFAULT,
                cognitiveRelay = relay,
                upstreamLlmClient = transport,
            ),
        ),
        goal = goal("Decide how to ship the release"),
        policy = RunPolicy(learn = LearnPolicy.ModelBacked),
    )

    private companion object {
        const val SDK_ID = "hosted-run-phase-routing-test-sdk"

        /** A consumer's own aliases, which are all Ampere ever sees of a model. */
        const val SMALL_MODEL = "the-small-one"
        const val BIG_MODEL = "the-big-one"

        const val PERCEIVE = "PERCEIVE"
        const val PLAN = "PLAN"
        const val STEP = "STEP"
        const val LEARN = "LEARN"

        val HOST_ROLE = RoleId("planner")

        val DEFAULT: AIConfiguration = AIConfiguration_Default(AIProvider_OpenAI, AIModel_OpenAI.GPT_4_1)
        val SMALL: AIConfiguration = AIConfiguration_Default(AIProvider_Anthropic, AIModel_Claude.Haiku_5_5)
        val BIG: AIConfiguration = AIConfiguration_Default(AIProvider_Anthropic, AIModel_Claude.Sonnet_5)
    }
}
