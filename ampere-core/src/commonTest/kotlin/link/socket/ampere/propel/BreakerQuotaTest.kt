package link.socket.ampere.propel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Instant
import link.socket.ampere.agents.config.AgentActionAutonomy
import link.socket.ampere.agents.domain.event.CognitiveEvent
import link.socket.ampere.agents.domain.event.Event
import link.socket.ampere.agents.domain.event.EventSource
import link.socket.ampere.agents.domain.event.PlanEvent
import link.socket.ampere.agents.domain.event.ProviderCallCompletedEvent
import link.socket.ampere.agents.domain.outcome.StepOutcome
import link.socket.ampere.agents.domain.reasoning.ConfidenceSource
import link.socket.ampere.agents.domain.routing.local.InferenceLocality
import link.socket.ampere.agents.domain.status.TicketStatus
import link.socket.ampere.agents.events.DecodedRows
import link.socket.ampere.agents.events.StoredEvent
import link.socket.ampere.agents.events.UndecodableRow
import link.socket.ampere.agents.execution.request.ExecutionContext
import link.socket.ampere.agents.execution.tools.FunctionTool
import link.socket.ampere.agents.execution.tools.Tool
import link.socket.ampere.api.model.TokenUsage
import link.socket.ampere.field.Admission
import link.socket.ampere.field.Hardness
import link.socket.ampere.field.Rule
import link.socket.ampere.llm.decide.ModelSnapshot
import link.socket.ampere.plug.permission.UserGrants
import link.socket.ampere.time.MutableClock

/**
 * AMPR-445 (F14): the Breaker's quota rules, its transition rule, and the rule it refuses.
 *
 * Each quota is read from a run's record — here a scripted list of [StoredEvent]s standing
 * in for what the door would return — and trips once the spend *reaches* its limit, so each
 * is asserted under, at and over. The hosted run that feeds these rules from a real door is
 * the jvmTest `HostedRunQuotaTest`'s.
 */
class BreakerQuotaTest {

    // ==================== Tokens ====================

    @Test
    fun `a token spend under its limit passes`() = runTest {
        val admission = breaker(record(calls(400))).admit(STEP_TOOL, listOf(tokens(1_000)))

        assertEquals(Admission.Pass, admission.getOrThrow())
    }

    @Test
    fun `a token spend at its limit trips naming the quota and the limit and the spend`() = runTest {
        val admission = breaker(record(calls(400, 600))).admit(STEP_TOOL, listOf(tokens(1_000)))

        val trip = assertIs<Admission.Trip>(admission.getOrThrow())
        assertTrue(trip.reason.contains("token quota"), trip.reason)
        assertTrue(trip.reason.contains("limit of 1000"), trip.reason)
        assertTrue(trip.reason.contains("spent 1000 tokens"), trip.reason)
    }

    @Test
    fun `a token spend over its limit trips`() = runTest {
        val admission = breaker(record(calls(400, 600, 50))).admit(STEP_TOOL, listOf(tokens(1_000)))

        val trip = assertIs<Admission.Trip>(admission.getOrThrow())
        assertTrue(trip.reason.contains("spent 1050 tokens"), trip.reason)
    }

    @Test
    fun `tokens are input plus output and an unreported count adds nothing`() = runTest {
        val events = listOf(
            stored(1, providerCall(TokenUsage(inputTokens = 300, outputTokens = 200))),
            stored(2, providerCall(TokenUsage(inputTokens = null, outputTokens = 100))),
            stored(3, providerCall(TokenUsage())),
        )

        val under = breaker(record(events)).admit(STEP_TOOL, listOf(tokens(601))).getOrThrow()
        val at = breaker(record(events)).admit(STEP_TOOL, listOf(tokens(600))).getOrThrow()

        assertEquals(Admission.Pass, under)
        assertIs<Admission.Trip>(at)
    }

    @Test
    fun `a decision call counts once however many judgments it left`() = runTest {
        val events = listOf(
            stored(1, providerCall(TokenUsage(inputTokens = 300, outputTokens = 100))),
            stored(2, judgment(callId = "decide-1", questionId = "goal_met")),
            stored(3, judgment(callId = "decide-1", questionId = "lesson")),
        )

        val under = breaker(record(events)).admit(STEP_TOOL, listOf(tokens(451), cost(0.126))).getOrThrow()
        val tokens = breaker(record(events)).admit(STEP_TOOL, listOf(tokens(450))).getOrThrow()
        val cost = breaker(record(events)).admit(STEP_TOOL, listOf(cost(0.125))).getOrThrow()

        assertEquals(Admission.Pass, under)
        assertIs<Admission.Trip>(tokens)
        assertIs<Admission.Trip>(cost)
    }

    // ==================== Cost ====================

    @Test
    fun `a cost under its limit passes and at its limit trips naming the quota and the spend`() = runTest {
        val events = listOf(stored(1, pricedCall(0.25)), stored(2, pricedCall(0.5)))

        val under = breaker(record(events)).admit(STEP_TOOL, listOf(cost(1.0))).getOrThrow()
        val at = breaker(record(events)).admit(STEP_TOOL, listOf(cost(0.75))).getOrThrow()

        assertEquals(Admission.Pass, under)
        val trip = assertIs<Admission.Trip>(at)
        assertTrue(trip.reason.contains("cost quota"), trip.reason)
        assertTrue(trip.reason.contains("run '$RUN_ID' has spent 0.75 USD"), trip.reason)
        assertTrue(trip.reason.contains("limit of 0.75"), trip.reason)
    }

    @Test
    fun `a call recorded with no cost adds nothing to a cost quota`() = runTest {
        val unpriced = breaker(record(calls(1_000_000))).admit(STEP_TOOL, listOf(cost(0.01))).getOrThrow()

        assertEquals(Admission.Pass, unpriced)
    }

    // ==================== One seat ====================

    @Test
    fun `a seat quota counts only that seat's calls`() = runTest {
        val events = listOf(
            stored(1, pricedCall(4.0, seat = "planner")),
            stored(2, pricedCall(0.25, seat = "scout")),
            stored(3, pricedCall(0.25, seat = "scout", agentId = "the-agent-that-took-the-seat-over")),
        )

        suspend fun admit(rule: Rule.Quota) =
            breaker(record(events)).admit(STEP_TOOL, listOf(rule to Hardness.HARD)).getOrThrow()

        // Each priced call is 100 tokens.
        assertEquals(Admission.Pass, admit(Rule.Quota.Cost(limitUsd = 0.51, seat = "scout")))
        assertEquals(Admission.Pass, admit(Rule.Quota.Tokens(limit = 201, seat = "scout")))
        assertEquals(Admission.Pass, admit(Rule.Quota.Cost(limitUsd = 0.01, seat = "a seat that made no call")))
        assertIs<Admission.Trip>(admit(Rule.Quota.Cost(limitUsd = 0.5, seat = "scout")))
        val trip = assertIs<Admission.Trip>(admit(Rule.Quota.Tokens(limit = 200, seat = "scout")))
        assertTrue(trip.reason.contains("seat 'scout' of run '$RUN_ID' has spent 200 tokens"), trip.reason)
    }

    // ==================== Time ====================

    @Test
    fun `elapsed time under its limit passes`() = runTest {
        val admission = breaker(record(calls(10)), clock = clockAt(START + 9.minutes))
            .admit(STEP_TOOL, listOf(time(10.minutes)))

        assertEquals(Admission.Pass, admission.getOrThrow())
    }

    @Test
    fun `elapsed time at its limit trips naming the quota and the limit and the spend`() = runTest {
        val admission = breaker(record(calls(10)), clock = clockAt(START + 10.minutes))
            .admit(STEP_TOOL, listOf(time(10.minutes)))

        val trip = assertIs<Admission.Trip>(admission.getOrThrow())
        assertTrue(trip.reason.contains("wall-clock quota"), trip.reason)
        assertTrue(trip.reason.contains("run for 10m"), trip.reason)
        assertTrue(trip.reason.contains("limit of 10m"), trip.reason)
    }

    @Test
    fun `elapsed time over its limit trips`() = runTest {
        val admission = breaker(record(calls(10)), clock = clockAt(START + 25.minutes))
            .admit(STEP_TOOL, listOf(time(10.minutes)))

        assertIs<Admission.Trip>(admission.getOrThrow())
    }

    @Test
    fun `elapsed time is measured from the first recorded event and not the latest`() = runTest {
        val events = listOf(
            stored(1, providerCall(TokenUsage()), recordedAt = START),
            stored(2, providerCall(TokenUsage()), recordedAt = START + 8.minutes),
        )

        val admission = breaker(record(events), clock = clockAt(START + 10.minutes))
            .admit(STEP_TOOL, listOf(time(10.minutes)))

        assertIs<Admission.Trip>(admission.getOrThrow())
    }

    @Test
    fun `a run with nothing on the record has spent no time`() = runTest {
        val admission = breaker(record(emptyList()), clock = clockAt(START + 1_000.minutes))
            .admit(STEP_TOOL, listOf(time(1.minutes)))

        assertEquals(Admission.Pass, admission.getOrThrow())
    }

    // ==================== Count ====================

    @Test
    fun `an executed step count under its limit passes`() = runTest {
        val admission = breaker(record(completedSteps(2))).admit(STEP_TOOL, listOf(stepQuota(limit = 3)))

        assertEquals(Admission.Pass, admission.getOrThrow())
    }

    @Test
    fun `an executed step count at its limit trips naming the quota and the limit and the spend`() = runTest {
        val admission = breaker(record(completedSteps(3))).admit(STEP_TOOL, listOf(stepQuota(limit = 3)))

        val trip = assertIs<Admission.Trip>(admission.getOrThrow())
        assertTrue(trip.reason.contains("step quota"), trip.reason)
        assertTrue(trip.reason.contains("executed 3 steps"), trip.reason)
        assertTrue(trip.reason.contains("limit of 3"), trip.reason)
    }

    @Test
    fun `an executed step count over its limit trips`() = runTest {
        val admission = breaker(record(completedSteps(5))).admit(STEP_TOOL, listOf(stepQuota(limit = 3)))

        assertIs<Admission.Trip>(admission.getOrThrow())
    }

    @Test
    fun `only completed steps are counted`() = runTest {
        val events = calls(100, 100, 100) + completedSteps(1, firstSequence = 10)

        val admission = breaker(record(events)).admit(STEP_TOOL, listOf(stepQuota(limit = 2)))

        assertEquals(Admission.Pass, admission.getOrThrow())
    }

    @Test
    fun `a count of anything but steps is a failure`() = runTest {
        val rule = Rule.Quota.Count(limit = 3, of = "files") to Hardness.HARD

        val admission = breaker(record(completedSteps(1))).admit(STEP_TOOL, listOf(rule))

        val failure = assertIs<IllegalStateException>(admission.exceptionOrNull())
        assertTrue(failure.message.orEmpty().contains("files"), "got '${failure.message}'")
    }

    // ==================== The record ====================

    @Test
    fun `a quota for a Breaker with no run is a failure`() = runTest {
        val breaker = Breaker(
            userGrants = { UserGrants() },
            actorId = AGENT_ID,
            runId = null,
            runEvents = record(calls(10)),
        )

        val admission = breaker.admit(STEP_TOOL, listOf(tokens(1_000)))

        assertTrue(admission.isFailure, "a quota for no run is never a pass")
    }

    @Test
    fun `a record that could not be read is a failure and never a pass`() = runTest {
        val breaker = breaker(runEvents = { Result.failure(IllegalStateException("the store is closed")) })

        val admission = breaker.admit(STEP_TOOL, listOf(tokens(1_000)))

        val failure = assertIs<IllegalStateException>(admission.exceptionOrNull())
        assertTrue(failure.message.orEmpty().contains("the store is closed"), "got '${failure.message}'")
    }

    @Test
    fun `a record with an undecodable row is a failure because its spend is unknown`() = runTest {
        val rows = DecodedRows(
            calls(10),
            undecodable = listOf(UndecodableRow(rowId = "row-from-a-newer-build", reason = "unknown event type")),
        )
        val breaker = breaker(runEvents = { Result.success(rows) })

        val admission = breaker.admit(STEP_TOOL, listOf(tokens(1_000)))

        val failure = assertIs<IllegalStateException>(admission.exceptionOrNull())
        assertTrue(failure.message.orEmpty().contains("cannot decode"), "got '${failure.message}'")
    }

    @Test
    fun `the record is read once however many quotas an admission holds`() = runTest {
        var reads = 0
        val breaker = breaker(
            runEvents = { _ ->
                reads++
                Result.success(DecodedRows(calls(10) + completedSteps(1, firstSequence = 5)))
            },
        )

        val admission = breaker.admit(STEP_TOOL, listOf(tokens(1_000), time(10.minutes), stepQuota(limit = 3)))

        assertEquals(Admission.Pass, admission.getOrThrow())
        assertEquals(1, reads)
    }

    @Test
    fun `an admission with no quota reads nothing`() = runTest {
        var reads = 0
        val breaker = breaker(
            runEvents = { _ ->
                reads++
                Result.success(DecodedRows(emptyList()))
            },
        )

        val admission = breaker.admit(STEP_TOOL, emptyList())

        assertEquals(Admission.Pass, admission.getOrThrow())
        assertEquals(0, reads)
    }

    @Test
    fun `a step that nominates no tool is admitted against the quotas`() = runTest {
        val admission = breaker(record(calls(1_000))).admit(tool = null, rules = listOf(tokens(1_000)))

        assertIs<Admission.Trip>(admission.getOrThrow())
    }

    @Test
    fun `an access policy for a step that nominates no tool is a failure`() = runTest {
        val rule = Rule.AccessPolicy(setOf("anything")) to Hardness.HARD

        val admission = breaker(record(emptyList())).admit(tool = null, rules = listOf(rule))

        assertTrue(admission.isFailure, "a rule with nothing to check against is never a pass")
    }

    // ==================== Requirements and Transition ====================

    @Test
    fun `requirements handed to the Breaker are a failure routed to verification`() = runTest {
        val rule = Rule.Requirements() to Hardness.HARD

        val admission = breaker(record(emptyList())).admit(STEP_TOOL, listOf(rule))

        val failure = assertIs<IllegalStateException>(admission.exceptionOrNull())
        assertTrue(failure.message.orEmpty().contains("Requirements"), "got '${failure.message}'")
        assertTrue(failure.message.orEmpty().contains("verification"), "got '${failure.message}'")
    }

    @Test
    fun `a transition handed to admit is a failure because a step proposes no status change`() = runTest {
        val rule = TicketStatus.asTransitionRule() to Hardness.HARD

        val admission = breaker(record(emptyList())).admit(STEP_TOOL, listOf(rule))

        assertTrue(admission.isFailure, "a transition with no proposed change is never a pass")
    }

    @Test
    fun `an allowed transition passes`() {
        val rule = Rule.Transition(mapOf("Ready" to setOf("In Progress")))

        assertEquals(Admission.Pass, Breaker.admitTransition(rule, from = "Ready", to = "In Progress"))
    }

    @Test
    fun `a transition the rule does not list trips naming the move`() {
        val rule = Rule.Transition(mapOf("Ready" to setOf("In Progress")))

        val trip = assertIs<Admission.Trip>(Breaker.admitTransition(rule, from = "Ready", to = "Done"))
        assertTrue(trip.reason.contains("'Ready' may not move to 'Done'"), trip.reason)
        assertTrue(trip.reason.contains("In Progress"), trip.reason)
    }

    @Test
    fun `the ticket transition rule is validTransitions for every status`() {
        val rule = TicketStatus.asTransitionRule()

        assertEquals(TicketStatus.values.map { it.name }.toSet(), rule.allowed.keys)
        TicketStatus.values.forEach { status ->
            assertEquals(
                status.validTransitions().map { it.name }.toSet(),
                rule.allowed.getValue(status.name),
                "allowed moves from ${status.name}",
            )
        }
    }

    @Test
    fun `ticket transitions are decided by the Breaker evaluation`() {
        val rule = TicketStatus.asTransitionRule()

        TicketStatus.values.forEach { from ->
            TicketStatus.values.forEach { to ->
                val admitted = Breaker.admitTransition(rule, from = from.name, to = to.name) == Admission.Pass
                assertEquals(to in from.validTransitions(), admitted, "${from.name} to ${to.name}")
                assertEquals(admitted, from.canTransitionTo(to), "${from.name} to ${to.name}")
            }
        }
    }

    @Test
    fun `a state the rule does not list may move nowhere`() {
        val rule = Rule.Transition(mapOf("Ready" to setOf("In Progress")))

        assertIs<Admission.Trip>(Breaker.admitTransition(rule, from = "Archived", to = "Ready"))
    }

    // ==================== Fixtures ====================

    private fun breaker(
        runEvents: suspend (String) -> Result<DecodedRows<StoredEvent>>,
        clock: MutableClock = clockAt(START),
    ): Breaker = Breaker(
        userGrants = { UserGrants() },
        actorId = AGENT_ID,
        runId = RUN_ID,
        runEvents = runEvents,
        clock = clock,
    )

    /** A record that returns [events] for [RUN_ID] and refuses any other run. */
    private fun record(events: List<StoredEvent>): suspend (String) -> Result<DecodedRows<StoredEvent>> = { runId ->
        assertEquals(RUN_ID, runId, "the Breaker reads the run it was built for")
        Result.success(DecodedRows(events))
    }

    private fun clockAt(now: Instant): MutableClock = MutableClock(now)

    /** One completed provider call per entry, each spending that many tokens (split input/output), from [START]. */
    private fun calls(vararg tokens: Int): List<StoredEvent> = tokens.mapIndexed { index, total ->
        stored(
            sequence = index + 1L,
            event = providerCall(TokenUsage(inputTokens = total / 2, outputTokens = total - total / 2)),
        )
    }

    /** [count] completed plan steps, sequenced from [firstSequence]. */
    private fun completedSteps(count: Int, firstSequence: Long = 1): List<StoredEvent> = (0 until count).map { index ->
        stored(
            sequence = firstSequence + index,
            event = PlanEvent.PlanStepCompleted(
                eventId = "step-completed-$index",
                planId = "plan",
                stepId = "step-$index",
                stepDescription = "step $index",
                stepIndex = index,
                totalSteps = count,
                outcome = StepOutcome.Success(
                    id = "step-$index",
                    stepDescription = "step $index",
                    startTimestamp = START,
                    endTimestamp = START,
                    details = "done",
                ),
                eventSource = EventSource.Agent(AGENT_ID),
                timestamp = START,
                runId = RUN_ID,
            ),
        )
    }

    /** One 100-token call that reported it cost [usd]. */
    private fun pricedCall(usd: Double, seat: String? = null, agentId: String = AGENT_ID) =
        providerCall(TokenUsage(inputTokens = 60, outputTokens = 40, estimatedCost = usd))
            .copy(seat = seat, agentId = agentId)

    /** One judgment of a decision-endpoint call that used 50 tokens and cost 0.125 USD. */
    private fun judgment(callId: String, questionId: String) = CognitiveEvent.JudgmentRecorded(
        eventId = "judgment-$callId-$questionId",
        timestamp = START,
        eventSource = EventSource.Agent(AGENT_ID),
        agentId = AGENT_ID,
        callId = callId,
        questionId = questionId,
        questionVersion = "v1",
        questionType = "noul",
        stateDigest = "digest",
        answer = "true",
        source = ConfidenceSource.MEASURED,
        modelSnapshot = ModelSnapshot(providerId = "test-endpoint", modelId = "test-decision-model"),
        locality = InferenceLocality.CLOUD,
        latencyMs = 1,
        usage = TokenUsage(inputTokens = 45, outputTokens = 5, estimatedCost = 0.125),
    )

    private fun providerCall(usage: TokenUsage) = ProviderCallCompletedEvent(
        eventId = "call-${usage.hashCode()}",
        timestamp = START,
        eventSource = EventSource.Agent(AGENT_ID),
        workflowId = RUN_ID,
        agentId = AGENT_ID,
        providerId = "anthropic",
        modelId = "test-model",
        usage = usage,
        latencyMs = 1,
        success = true,
    )

    private fun stored(
        sequence: Long,
        event: Event,
        recordedAt: Instant = START,
    ) = StoredEvent(
        event = event,
        sequence = sequence,
        recordedAt = recordedAt,
        causedBy = null,
        runId = RUN_ID,
    )

    private fun tokens(limit: Long) = Rule.Quota.Tokens(limit) to Hardness.HARD

    private fun cost(limitUsd: Double) = Rule.Quota.Cost(limitUsd) to Hardness.HARD

    private fun time(limit: Duration) = Rule.Quota.Time(limit) to Hardness.HARD

    private fun stepQuota(limit: Int) = Rule.Quota.Count(limit = limit, of = RunQuotas.STEPS) to Hardness.HARD

    private companion object {
        const val AGENT_ID = "breaker-quota-test-agent"
        const val RUN_ID = "run-under-quota"

        val START: Instant = Instant.parse("2026-10-11T12:00:00Z")

        val STEP_TOOL: Tool<*> = FunctionTool<ExecutionContext>(
            id = "search",
            name = "search",
            description = "test tool",
            requiredAgentAutonomy = AgentActionAutonomy.FULLY_AUTONOMOUS,
            executionFunction = { error("the Breaker never runs a tool") },
        )
    }
}
