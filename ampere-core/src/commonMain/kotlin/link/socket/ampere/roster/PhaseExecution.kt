package link.socket.ampere.roster

import kotlinx.serialization.Serializable
import link.socket.ampere.agents.domain.cognition.sparks.CognitivePhase
import link.socket.ampere.agents.domain.routing.capability.CapabilityRung
import link.socket.ampere.agents.domain.task.ExecutionAssignment

/**
 * What one seat's calls in one cognitive phase should run on, where that differs from the
 * rest of the seat's (AMPR-547). An entry of [RoleConfig.phases].
 *
 * Whatever is left null is the role's own.
 *
 * @property execution The model and effort of this phase's calls, taken field by field over
 *   [RoleConfig.execution]: an entry that sets only an effort keeps the role's model.
 * @property minimumRung The rung floor of this phase's calls, in place of
 *   [RoleConfig.minimumRung]. It may be lower than the role's, and is honoured because it is
 *   declared; a model named in [execution] lowers no floor. [CapabilityRung.ONE] or above.
 */
@Serializable
data class PhaseExecution(
    val execution: ExecutionAssignment? = null,
    val minimumRung: CapabilityRung? = null,
) {

    init {
        requireSeatFloor(minimumRung) { "A PhaseExecution" }
    }

    companion object {

        /**
         * A [PhaseExecution] built from a plain rung ordinal, for a caller that cannot write
         * a [CapabilityRung] — see [RoleConfig.of] for why Swift is one.
         */
        fun of(
            execution: ExecutionAssignment? = null,
            minimumRung: Int? = null,
        ): PhaseExecution = PhaseExecution(
            execution = execution,
            minimumRung = minimumRung?.let { CapabilityRung(it) },
        )
    }
}

/**
 * The model and effort a call of this seat in [phase] is made with: the phase's own, field
 * by field over the role's. Null when neither declares any.
 */
internal fun RoleConfig.executionFor(phase: CognitivePhase?): ExecutionAssignment? {
    val own = phases[phase]?.execution ?: return execution
    return ExecutionAssignment(
        model = own.model ?: execution?.model,
        effort = own.effort ?: execution?.effort,
    )
}

/**
 * Refuses a floor below [CapabilityRung.ONE]: rung ZERO serves display text only, and every
 * call a seat makes is a phase of the PROPEL loop (AMPR-372).
 */
internal fun requireSeatFloor(floor: CapabilityRung?, declaredBy: () -> String) {
    require(floor == null || floor >= CapabilityRung.ONE) {
        "${declaredBy()} declares minimumRung ${floor?.ordinal}, below ONE. Rung ZERO serves display " +
            "text only, and every call a seat makes is a phase of the PROPEL loop, so a seat's floor " +
            "is ONE or above (AMPR-372). Leave it unset to declare no floor."
    }
}
