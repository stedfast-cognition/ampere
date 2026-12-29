package link.socket.ampere.agents.domain.knowledge

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable
import link.socket.ampere.agents.domain.outcome.OutcomeId
import link.socket.ampere.agents.domain.reasoning.Confidence
import link.socket.ampere.agents.domain.reasoning.IdeaId
import link.socket.ampere.agents.domain.reasoning.PerceptionId
import link.socket.ampere.agents.domain.reasoning.PlanId
import link.socket.ampere.agents.domain.task.TaskId

/**
 * A past attempt at solving a similar problem.
 * Used for learning from previous memories.
 */
@Serializable
sealed class Knowledge {

    /** Description of the approach that was tried during this attempt */
    abstract val approach: String

    /** Description of how the approach+outcome can improve efficiency for another agent  */
    abstract val learnings: String

    /** The time when this attempt was made */
    abstract val timestamp: Instant

    /**
     * How confident the model that distilled this was, as it reported it; null when it said
     * nothing. Carried here rather than written into [learnings] (F10, C15): prose cannot be
     * queried, and the store writes this to its `confidence` column as the F10 mapping.
     */
    abstract val confidence: Confidence?

    @Serializable
    data class FromIdea(
        val ideaId: IdeaId,
        override val approach: String,
        override val learnings: String,
        override val timestamp: Instant,
        override val confidence: Confidence? = null,
    ) : Knowledge()

    /**
     * @property notes What was said *about* the lesson (AMPR-531). Set, [learnings] is the lesson
     *   itself, a sentence a person can read alone. Null, [learnings] is whatever its writer put
     *   there: every row older than the field, and every writer that keeps no notes.
     */
    @Serializable
    data class FromOutcome(
        val outcomeId: OutcomeId,
        override val approach: String,
        override val learnings: String,
        override val timestamp: Instant,
        override val confidence: Confidence? = null,
        val notes: LessonNotes? = null,
    ) : Knowledge()

    @Serializable
    data class FromPerception(
        val perceptionId: PerceptionId,
        override val approach: String,
        override val learnings: String,
        override val timestamp: Instant,
        override val confidence: Confidence? = null,
    ) : Knowledge()

    @Serializable
    data class FromPlan(
        val planId: PlanId,
        override val approach: String,
        override val learnings: String,
        override val timestamp: Instant,
        override val confidence: Confidence? = null,
    ) : Knowledge()

    @Serializable
    data class FromTask(
        val taskId: TaskId,
        override val approach: String,
        override val learnings: String,
        override val timestamp: Instant,
        override val confidence: Confidence? = null,
    ) : Knowledge()
}

/**
 * The notes behind a lesson, kept out of the sentence it teaches (AMPR-531).
 *
 * Until then they were written into `learnings` as labelled prose ("Reasoning: …"), and the
 * sentence sat in `approach`, so a surface listing what was learned showed the notes.
 *
 * @property evidenceCount How many executions support the lesson. The one note every lesson has,
 *   which is what lets a stored row say it has notes at all.
 * @property reasoning Why the pattern emerged and why it matters, or null when nothing said.
 * @property advice What to do differently because of it, or null when nothing said.
 */
@Serializable
data class LessonNotes(
    val evidenceCount: Int,
    val reasoning: String? = null,
    val advice: String? = null,
)

/**
 * [Knowledge.learnings] with the lesson's advice after it, for a model's prompt (AMPR-531).
 *
 * The advice is the half of a lesson an agent acts on, and it reached prompts while it was still
 * part of `learnings`. A surface for a person reads `learnings` alone.
 */
internal val Knowledge.learningsWithAdvice: String
    get() {
        val advice = (this as? Knowledge.FromOutcome)?.notes?.advice ?: return learnings
        return "$learnings\nAdvice: $advice"
    }
