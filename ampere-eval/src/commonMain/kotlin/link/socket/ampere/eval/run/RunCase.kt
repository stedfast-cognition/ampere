package link.socket.ampere.eval.run

import link.socket.ampere.propel.HostedAgent
import link.socket.ampere.propel.RunPolicy
import link.socket.ampere.roster.RoleId
import link.socket.ampere.roster.Roster

/**
 * One goal a hosted run is opened for, and how to tell whether the run met it (AMPR-555).
 *
 * @property id Unique within a corpus. A recorded call is filed under it, so it stays put when
 *   the corpus around it changes.
 * @property goal The goal's text, given to the run as it is.
 * @property check Reads the run's step outputs. It is the only thing that says the goal was met.
 */
data class RunCase(
    val id: String,
    val goal: String,
    val check: RunCheck,
) {
    init {
        require(id.isNotBlank()) { "A run case needs an id" }
        require(goal.isNotBlank()) { "Run case '$id' needs a goal" }
    }
}

/**
 * Whether a run met its goal, decided from what its steps produced.
 *
 * Deterministic, and never a reading of `RunStatus`: a run ends `Succeeded` when no step failed,
 * which says nothing about whether the answer was right.
 */
fun interface RunCheck {

    /** @param outputs The text of every step that produced one, oldest first. */
    fun isMet(outputs: List<String>): Boolean
}

/**
 * Met when the last `ANSWER:` line the run wrote holds [expected].
 *
 * The last one, because a run's later step may correct an earlier one, and so that a run which
 * lists several candidates is held to the one it settled on. An answer in prose, with no such
 * line, is not met: the goal's text has to ask for the line ([INSTRUCTION]).
 *
 * Case, Markdown emphasis, a closing full stop and the spacing around commas are not compared.
 */
data class FinalAnswerCheck(val expected: String) : RunCheck {

    init {
        require(normalise(expected).isNotEmpty()) { "A final answer check needs an answer to expect" }
    }

    override fun isMet(outputs: List<String>): Boolean = answerIn(outputs) == normalise(expected)

    companion object {
        /** What a goal checked this way asks for. */
        const val INSTRUCTION: String =
            "Finish with the result on a line of its own, in the form `ANSWER: <result>`."

        private val ANSWER_LINE = Regex("""^[\s>*_`#-]*ANSWER[\s*_`]*:(.*)$""", RegexOption.IGNORE_CASE)
        private val MARKUP = Regex("[*_`]")
        private val AROUND_COMMA = Regex("""\s*,\s*""")
        private val SPACES = Regex("""\s+""")

        /** The last answer [outputs] state, normalised, or null when they state none. */
        internal fun answerIn(outputs: List<String>): String? = outputs
            .flatMap { it.lines() }
            .mapNotNull { ANSWER_LINE.find(it)?.groupValues?.get(1) }
            .lastOrNull()
            ?.let(::normalise)

        private fun normalise(answer: String): String = answer
            .replace(MARKUP, "")
            .replace(AROUND_COMMA, ",")
            .replace(SPACES, " ")
            .trim()
            .removeSuffix(".")
            .trim()
            .lowercase()
    }
}

/**
 * One way of running a goal: who the seats are, what each is filled with, and the run's policy.
 *
 * Two arms over one corpus are the comparison. Everything that differs between them is here;
 * the goals, the checks and the budget are shared.
 *
 * @property id Names the arm in the report and in a recording.
 * @property seats Who fills each seat. A seat's `memory` outlives a run, so an arm that gives
 *   one lets an earlier case help a later one.
 */
data class RunArm(
    val id: String,
    val roster: Roster,
    val seats: Map<RoleId, HostedAgent>,
    val policy: RunPolicy = RunPolicy(),
) {
    init {
        require(id.isNotBlank()) { "A run arm needs an id" }
        require(roster.host in seats) { "Run arm '$id' does not fill its host seat '${roster.host.value}'" }
    }
}

/** Which run of a bench this is: one case, on one arm, one zero-based repeat. */
data class RunKey(
    val caseId: String,
    val armId: String,
    val repeat: Int,
) {
    override fun toString(): String = "case '$caseId' on arm '$armId' repeat $repeat"
}
