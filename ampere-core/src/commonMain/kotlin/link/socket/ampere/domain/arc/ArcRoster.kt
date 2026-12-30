package link.socket.ampere.domain.arc

import link.socket.ampere.agents.domain.cognition.Spark
import link.socket.ampere.agents.domain.cognition.sparks.DefaultPhaseSparkLibrary
import link.socket.ampere.agents.domain.cognition.sparks.SparkRegistry
import link.socket.ampere.agents.execution.tools.ToolId
import link.socket.ampere.api.AmpereExperimentalApi
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.llm.UpstreamLlmClient
import link.socket.ampere.memory.MemoryStore
import link.socket.ampere.propel.HostedAgent
import link.socket.ampere.roster.PromptRef
import link.socket.ampere.roster.RoleConfig
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.RosterConfig
import link.socket.ampere.roster.SeatTool
import link.socket.ampere.util.systemFileSystem
import okio.Path.Companion.toPath

/**
 * This Arc as the roster of a hosted run (AMPR-559): one role per agent, in declared order.
 *
 * With [seats] and [rolePrompts] it is everything a
 * [RunHost][link.socket.ampere.propel.RunHost] needs from an Arc:
 *
 * ```kotlin
 * val host = rosterRunHost(createEventApi, agentScope, prompts = arc.rolePrompts())
 * val run = host.open(arc.toRoster(), arc.seats(projectDirPath, model, transport), goal, tools)
 * ```
 *
 * The host, which plans, is the first role of [OrchestrationConfig.order], or the first agent
 * when there is no order. Past that the order is not a schedule: the plan decides which seat
 * works, and when. A role's tools are the ones its role spark asks for, of which a run wires
 * only those it is given. [ArcConfig.concurrency] is a policy of [AmpereRuntime]'s and says
 * nothing about a roster.
 *
 * What a hosted run could not honour is refused, never dropped.
 *
 * Suspends to read the bundled sparks, so it runs on targets that cannot block.
 *
 * @throws IllegalArgumentException if the Arc has no agents, two agents with one role, an
 *   `order` entry that names no role, an orchestration other than
 *   [OrchestrationType.SEQUENTIAL], a `minimumRung` of its own or an agent's, or a model name
 *   no bundled model has. Roles are compared ignoring case.
 */
@AmpereExperimentalApi
suspend fun ArcConfig.toRoster(): RosterConfig {
    requireCompilable()
    val sparks = DefaultPhaseSparkLibrary.load()
    val host = orchestration.order.firstOrNull()?.let(::agentNamed) ?: agents.first()
    return RosterConfig(
        host = host.roleId,
        roles = agents.map { agent ->
            RoleConfig(
                id = agent.roleId,
                title = agent.role,
                instructions = promptRefFor(agent),
                tools = sparks.roleSparkFor(agent).requestedToolIds,
                execution = agent.execution,
            )
        },
    )
}

/**
 * What this Arc's roles are told, as the `prompts` a
 * [rosterRunHost][link.socket.ampere.propel.rosterRunHost] is built with (AMPR-559).
 *
 * Answers the reference [toRoster] gives a role with its [ArcAgentConfig.instructions], and
 * null for a role with none or a reference that is not this Arc's.
 */
@AmpereExperimentalApi
fun ArcConfig.rolePrompts(): (PromptRef) -> String? {
    val texts = agents.associate { promptRefFor(it) to it.instructions }
    return { ref -> texts[ref] }
}

/**
 * Who fills each seat of [toRoster]'s roster (AMPR-559): one agent per role, with the sparks an
 * [AmpereRuntime] run stacks — the project's, the role's, then the agent's own.
 *
 * A role that names a model runs on that model; every other role runs on [aiConfiguration]. No
 * seat gets a relay, so no routing rule moves a call elsewhere.
 *
 * @param projectDirPath The project the seats are told about, read from its `AGENTS.md` and
 *   `README.md` when it has them. Where the run may write is the `workspace` it is opened with.
 * @param upstreamLlmClient Where every seat's model calls go.
 * @param memory What every seat recalls from and stores to. Null gives them no memory.
 * @throws IllegalArgumentException for whatever [toRoster] refuses.
 */
@AmpereExperimentalApi
suspend fun ArcConfig.seats(
    projectDirPath: String,
    aiConfiguration: AIConfiguration,
    upstreamLlmClient: UpstreamLlmClient,
    memory: MemoryStore? = null,
): Map<RoleId, HostedAgent> {
    requireCompilable()
    val sparks = DefaultPhaseSparkLibrary.load()
    val projectSpark = ProjectContextExtractor(projectDirPath.toPath(), systemFileSystem)
        .extract()
        .toProjectSpark()
    val additionalSparks = AdditionalSparkResolver(sparks)
    return agents.associate { agent ->
        agent.roleId to HostedAgent(
            id = "arc-$name-${agent.role}",
            role = agent.roleId,
            sparks = buildList {
                add(projectSpark)
                add(SeatRoleSpark.of(sparks.roleSparkFor(agent), agent.roleId))
                agent.sparks.mapTo(this, additionalSparks::resolve)
            },
            aiConfiguration = agent.execution?.model?.let(::bundledModelConfiguration) ?: aiConfiguration,
            upstreamLlmClient = upstreamLlmClient,
            memory = memory,
            affinity = RoleSparkResolver.resolve(agent.role).affinity,
        )
    }
}

/**
 * A role spark on the seat it was compiled for: the same spark, permitting each of its tools
 * under the seat's own id for it as well.
 *
 * A seat's tools are named `<seat>/<tool>` ([SeatTool]) and a role spark permits bare ids, so
 * unchanged it would withdraw every tool the seat has. The bare ids stay, because an MCP tool
 * keeps its own.
 */
private class SeatRoleSpark(
    private val spark: Spark,
    override val allowedTools: Set<ToolId>,
) : Spark by spark {

    companion object {
        fun of(spark: Spark, seat: RoleId): Spark {
            val permitted = spark.allowedTools ?: return spark
            return SeatRoleSpark(spark, permitted + permitted.map { SeatTool(seat, it).id })
        }
    }
}

private val ArcAgentConfig.roleId: RoleId get() = RoleId(role)

private fun ArcConfig.promptRefFor(agent: ArcAgentConfig): PromptRef =
    PromptRef(id = "arc/$name/${agent.role}", version = 1)

private fun ArcConfig.agentNamed(role: String): ArcAgentConfig? =
    agents.firstOrNull { it.role.equals(role, ignoreCase = true) }

private fun SparkRegistry.roleSparkFor(agent: ArcAgentConfig): Spark {
    val id = RoleSparkResolver.resolve(agent.role).sparkId
    return roleSparkById(id) ?: error("Missing bundled role spark '$id' for role '${agent.role}'")
}

/** Refuses two of [agents] with one role, compared ignoring case. */
internal fun requireDistinctRoles(agents: List<ArcAgentConfig>) {
    val repeated = agents.groupBy { it.role.lowercase() }.filterValues { it.size > 1 }.keys
    require(repeated.isEmpty()) {
        "An arc has one agent per role; declared more than once: ${repeated.joinToString()}"
    }
}

private fun ArcConfig.requireCompilable() {
    require(agents.isNotEmpty()) { "Arc '$name' has no agents, so there is nobody to run it" }
    requireDistinctRoles(agents)
    require(orchestration.type == OrchestrationType.SEQUENTIAL) {
        "Arc '$name' declares ${orchestration.type} orchestration; a hosted run takes only " +
            "${OrchestrationType.SEQUENTIAL}"
    }
    val unknown = orchestration.order.filter { agentNamed(it) == null }
    require(unknown.isEmpty()) {
        "Arc '$name' orders roles it has no agent for: ${unknown.joinToString()}. " +
            "Its roles: ${agents.joinToString { it.role }}"
    }
    require(minimumRung == null) { "Arc '$name' declares a minimumRung. $FLOOR_REFUSED" }
    agents.forEach { agent ->
        require(agent.minimumRung == null) {
            "Role '${agent.role}' of arc '$name' declares a minimumRung. $FLOOR_REFUSED"
        }
        agent.execution?.model?.let { model ->
            requireNotNull(bundledModelConfiguration(model)) {
                "Role '${agent.role}' of arc '$name' names model '$model', which is not a bundled " +
                    "model. Use a model's wire name, such as 'claude-opus-5-6'."
            }
        }
    }
}

private const val FLOOR_REFUSED =
    "Only a relay holds a floor, and the seats of an arc have none: name the role's model instead."
