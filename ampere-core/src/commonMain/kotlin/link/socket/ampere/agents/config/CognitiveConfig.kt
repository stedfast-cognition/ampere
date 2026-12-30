package link.socket.ampere.agents.config

import kotlinx.serialization.Serializable
import link.socket.ampere.agents.domain.cognition.sparks.CognitivePhase

/**
 * Configuration for cognitive-loop behavior and related prompt shaping.
 */
@Serializable
data class CognitiveConfig(
    val phaseSparks: PhaseSparkConfig = PhaseSparkConfig(),
    val reasoningSteps: ReasoningStepConfig = ReasoningStepConfig(),
    val outputBudgets: OutputBudgets = OutputBudgets(),
)

/**
 * The most output tokens each of the loop's own model calls may produce (AMPR-546).
 *
 * A budget shapes one call. It is not a quota: nothing is counted across calls and
 * reaching one ends no run, only the reply that reached it. `RunQuotas` is what ends a
 * hosted run.
 *
 * **A larger budget also raises the reasoning effort** a thinking model is sent, because
 * the effort a call gets is bounded by the output its cap affords: at most `low` up to
 * 2,000 tokens, at most `medium` up to 8,000, and up to `high` above that. Raise a budget
 * because the answer itself is longer (a plan of many steps), never to make room for
 * thinking: the model spends the cap on thought first, and the call costs more on every
 * model it might route to.
 *
 * The calls that fill in a tool's parameters are not budgeted here; each tool's
 * `ParameterStrategy.maxTokens` caps its own.
 *
 * @property perceive Caps the PERCEIVE call, which returns a few short insights.
 * @property plan Caps the PLAN call. The reply is JSON, and one that does not parse, as
 *   when it is cut off at its cap, becomes the one-step fallback plan. An agent that plans
 *   many steps, or states long tool arguments inline, may need more than the default.
 * @property learn Caps the LEARN call that extracts knowledge from outcomes.
 * @property reasoningStep Caps the EXECUTE call that carries out a plan step nominating no
 *   tool. Its text is the step's result, so it is the largest of the four.
 */
@Serializable
data class OutputBudgets(
    val perceive: Int = DEFAULT_PERCEIVE,
    val plan: Int = DEFAULT_PLAN,
    val learn: Int = DEFAULT_LEARN,
    val reasoningStep: Int = DEFAULT_REASONING_STEP,
) {

    init {
        require(perceive > 0) { "the perceive output budget is at least one token; got $perceive" }
        require(plan > 0) { "the plan output budget is at least one token; got $plan" }
        require(learn > 0) { "the learn output budget is at least one token; got $learn" }
        require(reasoningStep > 0) {
            "the reasoningStep output budget is at least one token; got $reasoningStep"
        }
    }

    companion object {
        const val DEFAULT_PERCEIVE: Int = 500
        const val DEFAULT_PLAN: Int = 1000
        const val DEFAULT_LEARN: Int = 1000
        const val DEFAULT_REASONING_STEP: Int = 4000
    }
}

/**
 * Configuration for the plan steps that nominate no tool (AMPR-407).
 *
 * The planning prompt invites them — `"toolToUse": "tool ID or null if no
 * specific tool"` — so a plan like *"1. decide the approach, 2. write the
 * file"* is a plan the planner is entitled to produce. Step 1 is work the
 * executing seat does by thinking, and [execute] is what makes it happen: one
 * model call under `EXECUTE`, whose text becomes the step's result and is
 * carried into the steps after it.
 *
 * [execute] defaults to `true` because the alternative default — returning
 * success without doing anything — is a silent lie about work that was never
 * done, which is the bug this configuration closed. A host that wants
 * reasoning steps to be free has to say so.
 *
 * What a reasoning step is told about the steps before it is not configured
 * here: it reads the same prior-results chain every tool step's parameter
 * strategy renders (AMPR-408, AMPR-412), so there is one carrier and one
 * rendering for both kinds of step.
 *
 * @property execute Carries out a tool-less step as one model call by the
 *   executing agent. With it off, such a step succeeds without a call and
 *   without a result, which is what every release before AMPR-407 did: that is
 *   only honest when the host's planner never emits reasoning steps, or when
 *   the host wants them treated as notes rather than work.
 */
@Serializable
data class ReasoningStepConfig(
    val execute: Boolean = true,
)

/**
 * Configuration for optional PhaseSparks during the PROPEL cycle.
 *
 * [enabled] is the master switch: with it off the manager does nothing at all,
 * which is the default for every caller that does not opt in. With it on, the
 * two behaviours it used to fuse are independently addressable (AMPR-387):
 * [publishBrackets] makes the phase boundaries observable, and
 * [injectPhaseSparks] adds the phase guidance to the system prompt. Both
 * default to on, so turning [enabled] on alone reproduces the pre-AMPR-387
 * behaviour; setting `injectPhaseSparks = false` brackets a run silently,
 * leaving the agent's prompt exactly as it would be with phase sparks off.
 *
 * The `AMPERE_PHASE_SPARKS` environment variable is a developer override that
 * forces all three on regardless of what is configured here.
 *
 * @property enabled Enables phase handling when true; nothing happens when false.
 * @property phases The phases that should receive PhaseSparks when enabled.
 * @property publishBrackets Publishes `CognitivePhaseEvent.PhaseEntered` /
 *   `PhaseExited` at phase boundaries. Requires a door on the agent — with no
 *   event api wired there is nothing to publish through.
 * @property injectPhaseSparks Pushes `PhaseSpark` prompt content (and any
 *   declarative phase sparks selected from the agent's library) onto the spark
 *   stack for the duration of the phase. Off, the agent's system prompt is
 *   byte-for-byte what it would be with [enabled] off — including the per-phase
 *   sections its role and language sparks would otherwise contribute.
 */
@Serializable
data class PhaseSparkConfig(
    val enabled: Boolean = false,
    val phases: Set<CognitivePhase> = enumValues<CognitivePhase>().toSet(),
    val publishBrackets: Boolean = true,
    val injectPhaseSparks: Boolean = true,
)
