package link.socket.ampere.agents.domain.event

import kotlinx.datetime.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import link.socket.ampere.agents.domain.RunId
import link.socket.ampere.agents.domain.Urgency
import link.socket.ampere.propel.CoordinatorDigest
import link.socket.ampere.propel.DelegationReport

/**
 * One seat of a hosted run handing work to a run of its own (AMPR-550).
 *
 * Both events are published through the delegating seat's door under the *parent's* run id, and
 * are the only link between the two records: the child's events are filed under [childRunId]
 * and name no parent. `Delegated` is on the record before the child opens, so a child that
 * spent anything is always findable from its parent. A `Delegated` with no [Returned] is a
 * child that is still running, is held, or was cancelled with its parent.
 *
 * Lives in `agents.domain.event` because [Event] is sealed: every subtype has to share its
 * module and package.
 */
@Serializable
sealed interface DelegationEvent : Event {

    /** The run the work was handed to. */
    val childRunId: RunId

    /** The run that handed it over: the same value as the envelope's run. */
    val runId: RunId

    /**
     * A seat briefed a child run, which is about to open.
     *
     * @property digest The brief, whole: everything the child was told about the work.
     * @property seat The delegating seat's role, whose own quota the child's spend counts against.
     * @property depth How many delegations deep the child is: 1 for a child of a run a consumer
     *   opened.
     * @property maxDepth The deepest any run below this one may be.
     * @property readExternalContent Whether the parent had put outside content in front of a model
     *   by then, which is what the child starts with.
     */
    @Serializable
    @SerialName("DelegationEvent.Delegated")
    data class Delegated(
        override val eventId: EventId,
        override val childRunId: RunId,
        override val runId: RunId,
        val digest: CoordinatorDigest,
        val seat: String,
        val depth: Int,
        val maxDepth: Int,
        val readExternalContent: Boolean,
        override val eventSource: EventSource,
        override val timestamp: Instant,
        override val urgency: Urgency = Urgency.LOW,
    ) : DelegationEvent {

        override val eventType: EventType = EVENT_TYPE

        override fun getSummary(
            formatUrgency: (Urgency) -> String,
            formatSource: (EventSource) -> String,
        ): String = buildString {
            append("Delegated '${digest.problem.take(SUMMARY_CHARS)}' to run $childRunId")
            append(" ${formatUrgency(urgency)}")
            append(" from ${formatSource(eventSource)}")
        }

        companion object {
            const val EVENT_TYPE: EventType = "DelegationDelegated"
        }
    }

    /**
     * A child run finished and handed back its report.
     *
     * @property report The report whole; the delegating step's result is its bounded rendering.
     */
    @Serializable
    @SerialName("DelegationEvent.Returned")
    data class Returned(
        override val eventId: EventId,
        override val childRunId: RunId,
        override val runId: RunId,
        val report: DelegationReport,
        override val eventSource: EventSource,
        override val timestamp: Instant,
        override val urgency: Urgency = Urgency.LOW,
    ) : DelegationEvent {

        override val eventType: EventType = EVENT_TYPE

        override fun getSummary(
            formatUrgency: (Urgency) -> String,
            formatSource: (EventSource) -> String,
        ): String = buildString {
            append("Run $childRunId returned ${report.status.name}")
            append(": ${report.done.size} done, ${report.unresolved.size} unresolved")
            append(" ${formatUrgency(urgency)}")
            append(" from ${formatSource(eventSource)}")
        }

        companion object {
            const val EVENT_TYPE: EventType = "DelegationReturned"
        }
    }

    companion object {
        private const val SUMMARY_CHARS = 80
    }
}
