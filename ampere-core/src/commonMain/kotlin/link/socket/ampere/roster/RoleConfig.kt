package link.socket.ampere.roster

import kotlinx.serialization.Serializable
import link.socket.ampere.agents.domain.cognition.sparks.CognitivePhase
import link.socket.ampere.agents.domain.routing.capability.CapabilityRung
import link.socket.ampere.agents.domain.task.ExecutionAssignment
import link.socket.ampere.agents.execution.tools.ToolId
import link.socket.ampere.probe.ProbeId

/**
 * One seat on a roster: what it is called, what it is told, what it may use, whose
 * output it reviews (AMPR-379), and how its calls should be run (AMPR-413).
 *
 * @property id The role's identity; also its sender id in a Room.
 * @property title The word the user sees.
 * @property instructions The versioned prompt this role runs under. A reference, not text:
 *   a hosted run resolves it through the `prompts` its host was given
 *   ([rosterRunHost][link.socket.ampere.propel.rosterRunHost], the bundled [RosterPrompts]
 *   by default) and stacks the text as the seat's first spark (AMPR-552). It does so only
 *   for a seat with no [HostedAgent.charter][link.socket.ampere.propel.HostedAgent.charter],
 *   which overrides it, and a reference that resolves to nothing adds nothing.
 * @property tools Tool ids the role may dispatch. Ids a consumer binds (a search
 *   plug, a calendar plug) are declared here even when Ampere ships no tool by that
 *   id, the way the role sparks already declare `web_search`; the roster states
 *   what the seat needs, the consumer wires it. Declared bare — the seat-namespaced
 *   form a plan step names is derived, see [seatTools].
 * @property reviews Roles whose card-bearing posts this role reviews before they
 *   reach the Room. The graph these edges form must be acyclic — see
 *   [reviewsAreAcyclic].
 * @property execution Which model, at what effort, this seat's calls should run
 *   (AMPR-413). Null — the default — declares no preference and whatever fills the
 *   seat keeps its own. A hosted run puts it on every model call the seat makes
 *   (AMPR-545): both reach routing as tags on a
 *   [RoutingContext][link.socket.ampere.agents.domain.routing.RoutingContext], and the
 *   effort is also the call's preferred reasoning. The model id is never resolved here, so
 *   it takes effect only through a routing rule that names its tag: see [withSeat].
 * @property minimumRung The lowest capability rung that may serve this seat's calls
 *   (AMPR-547). Null — the default — declares no floor. A declared one routes the seat's
 *   calls to the cheapest capable model of its relay's capability rules, unless an earlier
 *   rule names another; a route below the floor is refused, whichever rule picked it. A
 *   hosted seat that declares one needs a
 *   [cognitiveRelay][link.socket.ampere.propel.HostedAgent.cognitiveRelay], and
 *   `RunHost.open` refuses it without. [CapabilityRung.ONE] or above.
 * @property phases Where a cognitive phase differs from the rest of the seat (AMPR-547): a
 *   smaller model for PERCEIVE, a higher effort for PLAN. Each [PhaseExecution] is taken over
 *   [execution] and [minimumRung] on that phase's calls only. Only a floor declared here
 *   lowers [minimumRung]: a model named for a phase and routed below the floor in force is
 *   refused, so declare the phase's floor with it. A phase not listed, and a call made in no
 *   phase, run as the role says; an entry for a phase the seat never calls is unused.
 */
@Serializable
data class RoleConfig(
    val id: RoleId,
    val title: String,
    val instructions: PromptRef,
    val tools: Set<ToolId> = emptySet(),
    val reviews: Set<RoleId> = emptySet(),
    val execution: ExecutionAssignment? = null,
    val minimumRung: CapabilityRung? = null,
    val phases: Map<CognitivePhase, PhaseExecution> = emptyMap(),
) {

    init {
        requireSeatFloor(minimumRung) { "Role '${id.value}'" }
    }

    /**
     * This seat's [tools], each namespaced to it.
     *
     * The form a plan step names, so that sharing a tool with another seat stays
     * unambiguous about who runs it. See [SeatTool].
     */
    fun seatTools(): Set<SeatTool> = tools.mapTo(mutableSetOf()) { SeatTool(id, it) }

    companion object {

        /**
         * A [RoleConfig] built from plain ids, for a caller that cannot write a [RoleId].
         *
         * [RoleId] is an inline value class, which the Objective-C export erases to
         * `Any?` and whose companion it does not export at all, so Swift can neither
         * construct one nor name the type. A roster the consumer cannot author on the
         * platform it renders on is not authorable, so every parameter here is a type
         * Swift can build: [minimumRung] is a [CapabilityRung]'s ordinal, because that is
         * an inline value class too. Kotlin callers should use the constructor.
         */
        fun of(
            id: String,
            title: String,
            instructions: PromptRef,
            tools: Set<ToolId> = emptySet(),
            reviews: Set<String> = emptySet(),
            execution: ExecutionAssignment? = null,
            minimumRung: Int? = null,
            phases: Map<CognitivePhase, PhaseExecution> = emptyMap(),
        ): RoleConfig = RoleConfig(
            id = RoleId(id),
            title = title,
            instructions = instructions,
            tools = tools,
            reviews = reviews.mapTo(mutableSetOf()) { RoleId(it) },
            execution = execution,
            minimumRung = minimumRung?.let { CapabilityRung(it) },
            phases = phases,
        )
    }
}

/**
 * The set of roles that plans and tends one project, and the seats a binding over a
 * Room names.
 *
 * A roster is a value, not a service: it says who the seats are and how they relate.
 * Which agent fills a seat, and what it does when it gets there, is the consumer's.
 *
 * Only [all] and [host] are a roster's to answer. A reviewing seat is optional
 * (AMPR-409): a roster with one seat, or whose consumer runs no Probes, has nobody to
 * review and nothing to review, and should not have to invent an Inspector to satisfy
 * this interface. [RosterConfig] is the authorable implementation.
 */
interface Roster {

    /** Every role, in a stable order. */
    fun all(): List<RoleConfig>

    /** The role that hosts the Room: opens its threads, posts status, and DMs the human. */
    val host: RoleId

    /**
     * The role that runs Probes and posts `Verdict` cards; it reviews the roles it
     * names. Null — the default — when the roster has no reviewing seat, and a Room
     * reads that as "no verdict threads": there is no seat to post the card or close
     * the thread, so there is no verdict conversation to hold.
     */
    val verifier: RoleId? get() = null

    /**
     * The role that can resolve a verdict reached by [probeId] — the seat a verdict
     * thread is assigned to when it opens. Null — the default — when no seat can
     * settle that Probe's verdicts, and a thread nobody owns does not open either.
     */
    fun resolverFor(probeId: ProbeId): RoleId? = null

    fun byId(id: RoleId): RoleConfig? = all().firstOrNull { it.id == id }

    /** The role that reviews [author]'s cards, or null when they reach the Room directly. */
    fun reviewerOf(author: RoleId): RoleId? = all().firstOrNull { author in it.reviews }?.id

    /**
     * The seat that runs [qualifiedToolId] — the `<seat>/<tool>` form a plan step
     * names (AMPR-413) — or null when no seat on this roster does.
     *
     * Null covers three different mistakes deliberately: a bare id that names no seat,
     * a seat this roster does not hold, and a tool the named seat never declared. All
     * three mean the step cannot be dispatched as written, which is the only answer the
     * caller can act on.
     */
    fun seatRunning(qualifiedToolId: ToolId): RoleConfig? =
        SeatTool.parse(qualifiedToolId)?.let { seatTool ->
            byId(seatTool.seat)?.takeIf { seatTool.tool in it.tools }
        }
}

/**
 * True when following [RoleConfig.reviews] edges never leads back to the role you
 * started from. A cycle would mean two roles each waiting on the other's review,
 * and no card ever reaching the Room.
 *
 * Edges to roles not on the list are ignored: a dangling reviewer is a different
 * defect (nobody fills the seat), not a cycle.
 */
fun List<RoleConfig>.reviewsAreAcyclic(): Boolean {
    val byId = associateBy { it.id }
    val visiting = mutableSetOf<RoleId>()
    val done = mutableSetOf<RoleId>()

    fun cyclesFrom(role: RoleId): Boolean {
        if (role in done) return false
        if (!visiting.add(role)) return true
        val cyclic = byId[role]?.reviews.orEmpty().any { reviewed -> reviewed in byId && cyclesFrom(reviewed) }
        visiting -= role
        done += role
        return cyclic
    }

    return none { cyclesFrom(it.id) }
}
