package link.socket.ampere.roster

import link.socket.ampere.agents.domain.routing.ExecutionTags
import link.socket.ampere.agents.domain.routing.RoutingContext
import link.socket.ampere.agents.domain.task.EffortLevel
import link.socket.ampere.domain.ai.model.AIModelFeatures.RelativeReasoning

/**
 * This context with [seat]'s model and effort on it (AMPR-413): its [RoleConfig.execution],
 * or on a call whose [phase][RoutingContext.phase] has an entry in [RoleConfig.phases], that
 * phase's over it (AMPR-547).
 *
 * The one seam between a roster and the relay. A hosted run applies it to every model call
 * its seats make, inside `AgentLLMService` (AMPR-545), so a hosted seat needs nothing more.
 * A consumer's own loop builds its `RoutingContext` the way it already does and passes it
 * through here before the call. Either way a seat's declared model and effort are on every
 * call made as that seat and on no other seat's.
 *
 * The seat's tags are added to whatever the context already carries. A declared effort is
 * also the call's [preferredReasoning][RoutingContext.preferredReasoning], which is what the
 * request's reasoning effort is chosen from, unless the call asked for a level of its own.
 * Nothing is replaced, because the phase, the agent and what a call asks for are facts about
 * the call, not about the seat. A seat that declares no execution for the call returns
 * the context unchanged — not one carrying empty tags — so a call made as a seat with
 * no preference routes exactly as the same call made outside a roster, which is what
 * "the runner's own default applies" has to mean.
 *
 * A rung floor is not put on here: `AgentLLMService` merges it for a service built for the
 * seat, and a loop that calls through any other service states its own requirement.
 */
fun RoutingContext.withSeat(seat: RoleConfig): RoutingContext =
    seat.executionFor(phase)?.let { execution ->
        copy(
            tags = tags + ExecutionTags.of(execution),
            preferredReasoning = preferredReasoning ?: execution.effort?.toRelativeReasoning(),
        )
    } ?: this

private fun EffortLevel.toRelativeReasoning(): RelativeReasoning = when (this) {
    EffortLevel.LOW -> RelativeReasoning.LOW
    EffortLevel.MEDIUM -> RelativeReasoning.NORMAL
    EffortLevel.HIGH -> RelativeReasoning.HIGH
}
