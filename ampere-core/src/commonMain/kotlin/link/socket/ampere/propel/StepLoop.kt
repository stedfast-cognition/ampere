package link.socket.ampere.propel

import link.socket.ampere.api.AmpereStableApi

/**
 * Whether a plan step that nominates no tool may call its seat's tools while it is carried out
 * (AMPR-556).
 *
 * A plan names the tool of each step before any of them has run, so a step whose next move
 * depends on what a tool just returned had to be another step, and another cycle's PLAN. Under
 * [Bounded] such a step is a short conversation instead: the model calls the tools it needs,
 * reads what they return, and answers when it can.
 *
 * It is about tool-less steps alone. A step that nominates a tool runs that tool once, as ever.
 */
@AmpereStableApi
sealed interface StepLoop {

    /** A tool-less step is one model call with no tools. The default. */
    data object Off : StepLoop

    /**
     * A tool-less step may take several model turns, calling the tools of the seat that runs
     * it, within the caps set here.
     *
     * **What is offered.** The seat's function tools that declare an
     * [argumentSchema][link.socket.ampere.agents.execution.tools.FunctionTool.argumentSchema]
     * and have no parameter strategy. A seat with none, or one whose transport does not carry
     * tools ([carriesTools][link.socket.ampere.llm.UpstreamLlmClient.carriesTools]), runs the
     * step as under [Off].
     *
     * **What is checked.** Each turn after the first, and each tool call, is admitted by the
     * Breaker against the run's quotas and rules, and each call goes to
     * [PlanGate.reviewLoopCall]. A trip fails the step. A tool that is held on a person ends the
     * step as held, and the conversation up to there is not kept.
     *
     * **How it ends.** With the first reply that calls no tool, whose text is the step's
     * result. When a cap leaves room for one more turn only, that turn may not call tools. A
     * step whose last turn says nothing, or that has no room left for one, fails and names the
     * cap.
     *
     * **What it costs.** Up to [maxTurns] calls a step, each reading the whole conversation so
     * far. The seat's `CognitiveConfig.outputBudgets.reasoningStep` caps what one turn writes.
     *
     * @property maxTurns The most model turns one step may take, its answer included.
     * @property maxTokens The most tokens one step may spend, input and output of every turn
     *   added up. A turn is sent only if it fits at its largest, so set this to several times
     *   the seat's output cap. What a transport does not report is estimated.
     * @property toolResultChars How many characters of one tool result the model is shown. A
     *   longer one keeps its opening and its end.
     */
    data class Bounded(
        val maxTurns: Int = 8,
        val maxTokens: Int = 100_000,
        val toolResultChars: Int = 4_000,
    ) : StepLoop {

        init {
            require(maxTurns >= 2) {
                "a step that calls a tool takes a turn to call it and a turn to answer; got maxTurns = $maxTurns"
            }
            require(maxTokens > 0) { "a looping step spends at least one token; got maxTokens = $maxTokens" }
            require(toolResultChars > 0) {
                "a clipped tool result has at least one character; got toolResultChars = $toolResultChars"
            }
        }
    }
}

/**
 * What a hosted run hands a step that may loop (AMPR-556).
 *
 * @property bounds The caps.
 * @property gate Who approves each call: the run's own wrapper, which asks one question at a
 *   time and marks the run stopped.
 * @property showingExternal Told just before a turn that shows the model an `External` result,
 *   for [HostedRun.readExternalContent].
 */
internal class StepLoopControls(
    val bounds: StepLoop.Bounded,
    val gate: PlanGate,
    val showingExternal: () -> Unit,
)
