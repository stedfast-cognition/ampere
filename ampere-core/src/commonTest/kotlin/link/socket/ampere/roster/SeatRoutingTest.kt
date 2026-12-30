package link.socket.ampere.roster

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import link.socket.ampere.agents.config.AgentConfiguration
import link.socket.ampere.agents.domain.cognition.sparks.CognitivePhase
import link.socket.ampere.agents.domain.reasoning.AgentLLMService
import link.socket.ampere.agents.domain.routing.CognitiveRelay
import link.socket.ampere.agents.domain.routing.CognitiveRelayImpl
import link.socket.ampere.agents.domain.routing.ExecutionTags
import link.socket.ampere.agents.domain.routing.RelayConfig
import link.socket.ampere.agents.domain.routing.RoutingContext
import link.socket.ampere.agents.domain.routing.RoutingRule
import link.socket.ampere.agents.domain.routing.capability.CapabilityRequirement
import link.socket.ampere.agents.domain.routing.capability.CapabilityRung
import link.socket.ampere.agents.domain.task.EffortLevel
import link.socket.ampere.agents.domain.task.ExecutionAssignment
import link.socket.ampere.domain.agent.bundled.AgentDefinition
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModelFeatures.RelativeReasoning
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.model.AIModel_OpenAI
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.domain.ai.provider.AIProvider_OpenAI
import link.socket.ampere.llm.UpstreamLlmClient

/**
 * AMPR-413: a seat's [ExecutionAssignment] reaches the relay as tags on the
 * [RoutingContext] of calls made as that seat, and of no other seat's. AMPR-545: a service
 * built for a seat puts it there itself.
 */
class SeatRoutingTest {

    /** A consumer's own alias for a model, which is all Ampere ever sees of one. */
    private val bigModel = "the-big-one"

    private val scout = RoleConfig(
        id = RoleId("scout"),
        title = "Scout",
        instructions = PromptRef("consumer.scout", 1),
        tools = setOf("web_search"),
        execution = ExecutionAssignment(model = bigModel, effort = EffortLevel.HIGH),
    )

    private val clerk = RoleConfig(
        id = RoleId("clerk"),
        title = "Clerk",
        instructions = PromptRef("consumer.clerk", 1),
    )

    private val fallbackConfiguration = AIConfiguration_Default(AIProvider_OpenAI, AIModel_OpenAI.GPT_4_1)
    private val bigConfiguration = AIConfiguration_Default(AIProvider_Anthropic, AIModel_Claude.Sonnet_5)

    @Test
    fun `a seat's assignment reaches the routing context as tags`() {
        val tagged = RoutingContext().withSeat(scout)

        assertEquals(
            setOf(ExecutionTags.model(bigModel), ExecutionTags.effort(EffortLevel.HIGH)),
            tagged.tags,
        )
    }

    @Test
    fun `a seat that declares no assignment leaves the context untouched`() {
        val call = RoutingContext(phase = CognitivePhase.EXECUTE, agentId = "agent-1", tags = setOf("code-generation"))

        assertEquals(call, call.withSeat(clerk))
    }

    @Test
    fun `a seat's tags join the tags the call already carries`() {
        val call = RoutingContext(phase = CognitivePhase.PLAN, tags = setOf("code-generation"))

        val tagged = call.withSeat(scout)

        assertTrue(ExecutionTags.model(bigModel) in tagged.tags)
        assertTrue("code-generation" in tagged.tags)
        assertEquals(CognitivePhase.PLAN, tagged.phase, "the call's own facts survive the seat")
    }

    @Test
    fun `only the properties an assignment sets become tags`() {
        val effortOnly = clerk.copy(execution = ExecutionAssignment(effort = EffortLevel.LOW))

        assertEquals(setOf(ExecutionTags.effort(EffortLevel.LOW)), RoutingContext().withSeat(effortOnly).tags)
        assertEquals(emptySet<String>(), RoutingContext().withSeat(clerk.copy(execution = ExecutionAssignment())).tags)
    }

    @Test
    fun `a declared effort is the reasoning level of a call that asked for none`() {
        val levels = EffortLevel.entries.associateWith { effort ->
            RoutingContext().withSeat(clerk.copy(execution = ExecutionAssignment(effort = effort))).preferredReasoning
        }

        assertEquals<Map<EffortLevel, RelativeReasoning?>>(
            mapOf(
                EffortLevel.LOW to RelativeReasoning.LOW,
                EffortLevel.MEDIUM to RelativeReasoning.NORMAL,
                EffortLevel.HIGH to RelativeReasoning.HIGH,
            ),
            levels,
        )
    }

    @Test
    fun `a call that asked for a reasoning level keeps it`() {
        val call = RoutingContext(preferredReasoning = RelativeReasoning.LOW)

        assertEquals(RelativeReasoning.LOW, call.withSeat(scout).preferredReasoning)
    }

    @Test
    fun `a seat that declares only a model asks for no reasoning level`() {
        val modelOnly = clerk.copy(execution = ExecutionAssignment(model = bigModel))

        assertNull(RoutingContext().withSeat(modelOnly).preferredReasoning)
    }

    @Test
    fun `a phase's model replaces the seat's on that phase only`() {
        val seat = scout.copy(
            phases = mapOf(CognitivePhase.PERCEIVE to PhaseExecution(ExecutionAssignment(model = "the-small-one"))),
        )

        assertEquals(
            setOf(ExecutionTags.model("the-small-one"), ExecutionTags.effort(EffortLevel.HIGH)),
            RoutingContext(phase = CognitivePhase.PERCEIVE).withSeat(seat).tags,
            "the phase names no effort and keeps the seat's",
        )
        (CognitivePhase.entries - CognitivePhase.PERCEIVE + null).forEach { phase ->
            val call = RoutingContext(phase = phase)
            assertEquals(call.withSeat(scout), call.withSeat(seat), "$phase")
        }
    }

    @Test
    fun `a phase that declares only an effort keeps the seat's model`() {
        val seat = scout.copy(
            phases = mapOf(CognitivePhase.LEARN to PhaseExecution(ExecutionAssignment(effort = EffortLevel.LOW))),
        )

        val tagged = RoutingContext(phase = CognitivePhase.LEARN).withSeat(seat)

        assertEquals(setOf(ExecutionTags.model(bigModel), ExecutionTags.effort(EffortLevel.LOW)), tagged.tags)
        assertEquals(RelativeReasoning.LOW, tagged.preferredReasoning)
    }

    @Test
    fun `a phase's assignment needs none on the seat and a floor-only phase adds none`() {
        val seat = clerk.copy(
            phases = mapOf(
                CognitivePhase.PLAN to PhaseExecution(ExecutionAssignment(model = bigModel)),
                CognitivePhase.PERCEIVE to PhaseExecution(minimumRung = CapabilityRung.ONE),
            ),
        )
        val perceive = RoutingContext(phase = CognitivePhase.PERCEIVE)

        assertEquals(
            setOf(ExecutionTags.model(bigModel)),
            RoutingContext(phase = CognitivePhase.PLAN).withSeat(seat).tags,
        )
        assertEquals(perceive, perceive.withSeat(seat))
    }

    @Test
    fun `a call's floor is its phase's when declared and the role's otherwise`() = runTest {
        val seat = clerk.copy(
            minimumRung = CapabilityRung.THREE,
            phases = mapOf(
                CognitivePhase.PERCEIVE to PhaseExecution(minimumRung = CapabilityRung.ONE),
                CognitivePhase.PLAN to PhaseExecution(minimumRung = CapabilityRung.FOUR),
            ),
        )

        suspend fun floorOf(phase: CognitivePhase?) = contextSeenByTheRelayFrom(
            seat = seat,
            routingContext = RoutingContext(phase = phase),
            minimumRung = CapabilityRung.THREE,
        )?.requirements?.minRung

        assertEquals(CapabilityRung.ONE, floorOf(CognitivePhase.PERCEIVE), "declared, so honoured though lower")
        assertEquals(CapabilityRung.FOUR, floorOf(CognitivePhase.PLAN))
        assertEquals(CapabilityRung.THREE, floorOf(CognitivePhase.EXECUTE))
        assertEquals(CapabilityRung.THREE, floorOf(null))
    }

    @Test
    fun `a call-site floor above a phase's stands and one below it lowers nothing`() = runTest {
        val seat = clerk.copy(
            minimumRung = CapabilityRung.FOUR,
            phases = mapOf(CognitivePhase.EXECUTE to PhaseExecution(minimumRung = CapabilityRung.TWO)),
        )

        suspend fun floorUnder(callSite: CapabilityRung) = contextSeenByTheRelayFrom(
            seat = seat,
            routingContext = RoutingContext(
                phase = CognitivePhase.EXECUTE,
                requirements = CapabilityRequirement(minRung = callSite),
            ),
            minimumRung = CapabilityRung.FOUR,
        )?.requirements?.minRung

        assertEquals(CapabilityRung.THREE, floorUnder(CapabilityRung.THREE))
        assertEquals(CapabilityRung.TWO, floorUnder(CapabilityRung.ONE))
    }

    @Test
    fun `a role's floor and its agent's compose as the stricter`() = runTest {
        suspend fun floorOf(role: CapabilityRung, agent: CapabilityRung?) = contextSeenByTheRelayFrom(
            seat = clerk.copy(minimumRung = role),
            routingContext = null,
            minimumRung = agent,
        )?.requirements?.minRung

        assertEquals(CapabilityRung.TWO, floorOf(role = CapabilityRung.TWO, agent = null))
        assertEquals(CapabilityRung.THREE, floorOf(role = CapabilityRung.TWO, agent = CapabilityRung.THREE))
    }

    @Test
    fun `a service built for a seat routes a call made with no context as that seat`() = runTest {
        val context = assertNotNull(contextSeenByTheRelayFrom(seat = scout, routingContext = null))

        assertEquals(RoutingContext(agentRole = "scout").withSeat(scout), context)
    }

    @Test
    fun `a service built for a seat keeps the agent's rung floor and the call's own facts`() = runTest {
        val context = assertNotNull(
            contextSeenByTheRelayFrom(
                seat = scout,
                routingContext = RoutingContext(phase = CognitivePhase.PLAN, agentRole = "an affinity"),
                minimumRung = CapabilityRung.THREE,
            ),
        )

        assertEquals(CapabilityRung.THREE, context.requirements?.minRung)
        assertEquals(CognitivePhase.PLAN, context.phase)
        assertEquals("scout", context.agentRole)
        assertTrue(ExecutionTags.model(bigModel) in context.tags)
    }

    @Test
    fun `a service built for no seat leaves the context alone`() = runTest {
        val call = RoutingContext(phase = CognitivePhase.PLAN, agentRole = "an affinity")

        assertEquals(call, contextSeenByTheRelayFrom(seat = null, routingContext = call))
        assertNull(contextSeenByTheRelayFrom(seat = null, routingContext = null), "no context asks no relay")
    }

    @Test
    fun `the relay routes a seat's call by its model tag and another seat's by the fallback`() = runTest {
        val relay = CognitiveRelayImpl(
            initialConfig = RelayConfig(
                rules = listOf(RoutingRule.ByTag(ExecutionTags.model(bigModel), bigConfiguration)),
            ),
        )

        assertEquals(
            AIModel_Claude.Sonnet_5,
            relay.resolve(RoutingContext().withSeat(scout), fallbackConfiguration).model,
            "the Scout declared the big model and a rule names that tag",
        )
        assertEquals(
            AIModel_OpenAI.GPT_4_1,
            relay.resolve(RoutingContext().withSeat(clerk), fallbackConfiguration).model,
            "the Clerk declared nothing and keeps the route the call would have taken",
        )
    }

    @Test
    fun `a seat's call reaches the relay through AgentLLMService under that seat's tags`() = runTest {
        assertTrue(ExecutionTags.model(bigModel) in assertNotNull(tagsSeenByTheRelayFor(scout)))
        assertFalse(ExecutionTags.model(bigModel) in assertNotNull(tagsSeenByTheRelayFor(clerk)))
    }

    /** What the relay was handed for a call made as [seat], or null if it was never asked. */
    private suspend fun tagsSeenByTheRelayFor(seat: RoleConfig): Set<String>? =
        contextSeenByTheRelayFrom(seat = null, routingContext = RoutingContext().withSeat(seat))?.tags

    /** What the relay was handed by a service built for [seat], or null if it was never asked. */
    private suspend fun contextSeenByTheRelayFrom(
        seat: RoleConfig?,
        routingContext: RoutingContext?,
        minimumRung: CapabilityRung? = null,
    ): RoutingContext? {
        val relay = CapturingRelay()
        val service = AgentLLMService(
            agentConfiguration = AgentConfiguration(
                agentDefinition = AgentDefinition.Custom(
                    name = "seat-routing-test",
                    description = "AMPR-413 seat routing test agent",
                    prompt = "You are a test agent.",
                    minimumRung = minimumRung,
                ),
                aiConfiguration = fallbackConfiguration,
                cognitiveRelay = relay,
                upstreamLlmClient = UnreachableUpstream,
            ),
            seat = seat,
        )

        try {
            service.call(prompt = "do the thing", routingContext = routingContext)
        } catch (_: Throwable) {
            // The transport is unreachable on purpose; by the time it throws, the relay
            // has already been asked, which is what this test reads.
        }
        return relay.captured
    }

    private class CapturingRelay : CognitiveRelay {
        var captured: RoutingContext? = null
        override val config: RelayConfig = RelayConfig()

        override suspend fun resolve(
            context: RoutingContext,
            fallbackConfiguration: AIConfiguration,
        ): AIConfiguration {
            captured = context
            return fallbackConfiguration
        }

        override suspend fun updateConfig(newConfig: RelayConfig) = Unit
    }

    private object UnreachableUpstream : UpstreamLlmClient {
        override suspend fun call(
            request: com.aallam.openai.api.chat.ChatCompletionRequest,
            configuration: AIConfiguration,
        ) = throw NotImplementedError("This test never gets as far as the transport")
    }
}
