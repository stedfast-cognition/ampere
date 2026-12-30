package link.socket.ampere.eval.run

import link.socket.ampere.domain.ai.configuration.AIConfiguration_Default
import link.socket.ampere.domain.ai.model.AIModel_Claude
import link.socket.ampere.domain.ai.provider.AIProvider_Anthropic
import link.socket.ampere.llm.UpstreamLlmClient
import link.socket.ampere.propel.HostedAgent
import link.socket.ampere.propel.RunPolicy
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.RosterConfig

/**
 * The first two arms (AMPR-555): one seat on a large model, against a host on that model with two
 * workers on a small one.
 *
 * They differ in the roster and in which model does the steps. The policy is the same, and so is
 * the host's model, so the planning is done by the same model either way.
 */
object RunArms {

    const val SOLO_LARGE: String = "solo-large"
    const val TRIO_TIERED: String = "trio-tiered"

    // Getters, so that naming an arm does not initialise the model catalogue.
    val LARGE: AIModel_Claude get() = AIModel_Claude.Opus_5_6
    val SMALL: AIModel_Claude get() = AIModel_Claude.Haiku_5_5

    /** One cycle of at most five steps, so an arm cannot buy a better score with more work. */
    val POLICY: RunPolicy = RunPolicy(maxStepsPerCycle = 5)

    /** Every shipped arm over [transport], in the order a report lists them. */
    fun all(transport: UpstreamLlmClient): List<RunArm> = listOf(soloLarge(transport), trioTiered(transport))

    fun soloLarge(transport: UpstreamLlmClient): RunArm = arm(
        id = SOLO_LARGE,
        transport = transport,
        Seat("solo", LARGE, "You work alone. Plan the task, then carry out each step of your plan yourself."),
    )

    fun trioTiered(transport: UpstreamLlmClient): RunArm = arm(
        id = TRIO_TIERED,
        transport = transport,
        Seat("lead", LARGE, "You plan for two workers. Give the solver the working out and the checker the check."),
        Seat("solver", SMALL, "You work out the step you are given and show the working it takes."),
        Seat("checker", SMALL, "You check the result you are given against the task, and correct it when it is wrong."),
    )

    private class Seat(val role: String, val model: AIModel_Claude, val charter: String)

    /** The first of [seats] is the host. */
    private fun arm(id: String, transport: UpstreamLlmClient, vararg seats: Seat): RunArm = RunArm(
        id = id,
        roster = RosterConfig(
            host = RoleId(seats.first().role),
            roles = seats.map {
                // The seat's charter is what it is told; a role still has to name a prompt.
                RoleConfig(id = RoleId(it.role), title = it.role, instructions = PromptRef("run-bench.${it.role}", 1))
            },
        ),
        seats = seats.associate {
            RoleId(it.role) to HostedAgent(
                id = "$id-${it.role}",
                role = RoleId(it.role),
                charter = it.charter,
                aiConfiguration = AIConfiguration_Default(AIProvider_Anthropic, it.model),
                upstreamLlmClient = transport,
            )
        },
        policy = POLICY,
    )
}
