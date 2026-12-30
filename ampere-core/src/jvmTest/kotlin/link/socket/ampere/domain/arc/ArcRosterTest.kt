package link.socket.ampere.domain.arc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import link.socket.ampere.agents.domain.routing.capability.CapabilityRung
import link.socket.ampere.agents.domain.task.EffortLevel
import link.socket.ampere.agents.domain.task.ExecutionAssignment
import link.socket.ampere.api.AmpereExperimentalApi
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleId

/** AMPR-559: an Arc compiles to a roster, or is refused for what a hosted run could not honour. */
@OptIn(AmpereExperimentalApi::class)
class ArcRosterTest {

    @Test
    fun `every built-in arc compiles, hosted by the first role of its order`() = runBlocking<Unit> {
        ArcRegistry.list().forEach { arc ->
            val roster = arc.toRoster()

            assertEquals(arc.agents.map { it.role }, roster.all().map { it.id.value }, arc.name)
            assertEquals(arc.orchestration.order.first(), roster.host.value, arc.name)
        }
    }

    @Test
    fun `the host is the first of the order, matched ignoring case, or the first agent without one`() =
        runBlocking<Unit> {
            assertEquals(RoleId("b"), arc("a", "b", order = listOf("B", "a")).toRoster().host)
            assertEquals(RoleId("a"), arc("a", "b").toRoster().host)
        }

    @Test
    fun `a role carries its spark's tools, its execution and a reference to its instructions`() = runBlocking<Unit> {
        val execution = ExecutionAssignment(model = "claude-opus-5-6", effort = EffortLevel.HIGH)
        val arc = ArcConfig(
            name = "own",
            agents = listOf(
                ArcAgentConfig(role = "code", execution = execution, instructions = "Write it."),
                ArcAgentConfig(role = "qa"),
            ),
        )

        val code = assertNotNull(arc.toRoster().byId(RoleId("code")))
        assertTrue("write_code_file" in code.tools, "${code.tools}")
        assertEquals(execution, code.execution)
        assertEquals(PromptRef("arc/own/code", 1), code.instructions)

        val prompts = arc.rolePrompts()
        assertEquals("Write it.", prompts(code.instructions))
        assertNull(prompts(PromptRef("arc/own/qa", 1)), "a role with no instructions")
        assertNull(prompts(PromptRef("arc/other/code", 1)), "another arc's reference")
    }

    @Test
    fun `code and qa of the default arc are told different things`() {
        val told = ArcRegistry.getDefault().agents.associate { it.role to it.instructions }

        assertTrue(told.values.none { it.isNullOrBlank() }, "$told")
        assertNotEquals(told["code"], told["qa"])
    }

    @Test
    fun `an order entry that names no role is refused`() = refused("nobody") {
        arc("a", "b", order = listOf("a", "nobody"))
    }

    @Test
    fun `two agents with one role are refused`() = refused("code") { arc("code", "Code") }

    @Test
    fun `an orchestration other than sequential is refused`() = refused("PARALLEL") {
        arc("a").copy(orchestration = OrchestrationConfig(type = OrchestrationType.PARALLEL))
    }

    @Test
    fun `a rung floor is refused, the arc's or a role's`() {
        refused("minimumRung") { arc("a").copy(minimumRung = CapabilityRung.TWO) }
        refused("'a'") {
            ArcConfig(name = "own", agents = listOf(ArcAgentConfig(role = "a", minimumRung = CapabilityRung.TWO)))
        }
    }

    @Test
    fun `a model name no bundled model has is refused`() = refused("no-such-model") {
        ArcConfig(
            name = "own",
            agents = listOf(ArcAgentConfig(role = "a", execution = ExecutionAssignment(model = "no-such-model"))),
        )
    }

    @Test
    fun `an arc with no agents is refused`() = refused("no agents") { arc() }

    private fun arc(vararg roles: String, order: List<String> = emptyList()) = ArcConfig(
        name = "own",
        agents = roles.map { ArcAgentConfig(role = it) },
        orchestration = OrchestrationConfig(order = order),
    )

    /** The compiler refuses the arc, and says what it refused. */
    private fun refused(naming: String, arc: () -> ArcConfig) {
        val config = arc()
        val failure = assertFailsWith<IllegalArgumentException> { runBlocking { config.toRoster() } }
        assertTrue(naming in failure.message.orEmpty(), failure.message)
    }
}
