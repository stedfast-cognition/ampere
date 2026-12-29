package link.socket.ampere.trace

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.datetime.Instant
import link.socket.ampere.agents.domain.cognition.sparks.CognitivePhase
import link.socket.ampere.agents.domain.event.CognitiveEvent
import link.socket.ampere.agents.domain.event.Event
import link.socket.ampere.agents.domain.event.EventSource
import link.socket.ampere.agents.domain.event.ProviderCallCompletedEvent
import link.socket.ampere.agents.domain.reasoning.ConfidenceSource
import link.socket.ampere.agents.domain.routing.local.InferenceLocality
import link.socket.ampere.agents.events.StoredEvent
import link.socket.ampere.api.model.TokenUsage
import link.socket.ampere.data.DEFAULT_JSON
import link.socket.ampere.llm.decide.ModelSnapshot

/** AMPR-543: the one fold from a run's record to what the run cost. */
class RunUsageTest {

    @Test
    fun `calls add up in total and per agent phase and model`() {
        val usage = RunUsage.of(
            stored(
                call(
                    agentId = "seat-host",
                    seat = "planner",
                    phase = CognitivePhase.PLAN,
                    modelId = SONNET,
                    usage = TokenUsage(1_000, 100, 0.02, cacheReadInputTokens = 600, cacheWriteInputTokens = 50),
                    latencyMs = 400,
                ),
                call(
                    agentId = "seat-scout",
                    seat = "scout",
                    phase = CognitivePhase.EXECUTE,
                    modelId = HAIKU,
                    usage = TokenUsage(200, 20, 0.001),
                    latencyMs = 100,
                ),
                call(
                    agentId = "seat-host",
                    seat = "planner",
                    phase = CognitivePhase.EXECUTE,
                    modelId = SONNET,
                    usage = TokenUsage(500, 50, 0.01),
                    latencyMs = 200,
                ),
            ),
        )

        assertEquals(3, usage.total.modelCalls)
        assertEquals(0, usage.total.decisionCalls)
        assertEquals(1_700, usage.total.inputTokens)
        assertEquals(170, usage.total.outputTokens)
        assertEquals(600, usage.total.cacheReadInputTokens)
        assertEquals(50, usage.total.cacheWriteInputTokens)
        assertEquals(0.031, assertNotNull(usage.total.estimatedUsd), absoluteTolerance = 1e-9)
        assertEquals(700, usage.total.latencyMs)

        assertEquals(
            listOf(Triple("seat-host", "planner", 1_500L), Triple("seat-scout", "scout", 200L)),
            usage.byAgent.map { Triple(it.agentId, it.seat, it.usage.inputTokens) },
        )
        assertEquals(
            listOf(CognitivePhase.PLAN to 1_000L, CognitivePhase.EXECUTE to 700L),
            usage.byPhase.map { it.phase to it.usage.inputTokens },
        )
        assertEquals(
            listOf(SONNET to 1_500L, HAIKU to 200L),
            usage.byModel.map { it.modelId to it.usage.inputTokens },
        )
        // 1s between recorded rows, whatever the calls' own latencies were.
        assertEquals(2_000, usage.wallClockMs)
    }

    @Test
    fun `two judgments of one decision call count once`() {
        val usage = RunUsage.of(
            stored(
                judgment(callId = "decide-1", questionId = "goal_met"),
                judgment(callId = "decide-1", questionId = "lesson"),
                judgment(callId = "decide-2", questionId = "goal_met"),
            ),
        )

        assertEquals(0, usage.total.modelCalls)
        assertEquals(2, usage.total.decisionCalls)
        assertEquals(574, usage.total.inputTokens)
        assertEquals(824, usage.total.latencyMs)
        assertEquals("jev-1.13.0", usage.byModel.single().modelId)
        assertEquals("planner", usage.byAgent.single().seat)
    }

    @Test
    fun `a decision a model answered does not count that model's time twice`() {
        // `ModelBackedDecisionClient` books its spend on the provider call and none on the judgment.
        val usage = RunUsage.of(
            stored(
                call(usage = TokenUsage(100, 10, 0.001), latencyMs = 412),
                judgment(callId = "decide-1", questionId = "goal_met")
                    .copy(source = ConfidenceSource.SELF_REPORTED, distribution = null, usage = TokenUsage()),
            ),
        )

        assertEquals(1, usage.total.modelCalls)
        assertEquals(1, usage.total.decisionCalls)
        assertEquals(100, usage.total.inputTokens)
        assertEquals(412, usage.total.latencyMs)
    }

    @Test
    fun `a failed call counts and an unreported cost stays unknown`() {
        val usage = RunUsage.of(stored(call(usage = TokenUsage(), latencyMs = 30, success = false)))

        assertEquals(1, usage.total.modelCalls)
        assertEquals(0, usage.total.inputTokens)
        assertEquals(30, usage.total.latencyMs)
        assertNull(usage.total.estimatedUsd, "nothing reported a cost, which is not the same as free")
    }

    @Test
    fun `a call no model is known to have served names none`() {
        val usage = RunUsage.of(stored(call(success = false).copy(transportChoosesModel = true)))

        assertNull(usage.byModel.single().providerId)
        assertNull(usage.byModel.single().modelId)
        assertEquals(1, usage.byModel.single().usage.modelCalls)
    }

    @Test
    fun `a call recorded without its seat joins the one seat its agent fills`() {
        val usage = RunUsage.of(
            stored(
                call(agentId = "seat-host", seat = null),
                call(agentId = "seat-host", seat = "planner"),
                call(agentId = "loner", seat = null),
            ),
        )

        assertEquals(
            listOf(Triple("seat-host", "planner", 2), Triple("loner", null, 1)),
            usage.byAgent.map { Triple(it.agentId, it.seat, it.usage.modelCalls) },
        )
    }

    @Test
    fun `calls that named no phase come last`() {
        val usage = RunUsage.of(stored(call(phase = null), call(phase = CognitivePhase.LEARN), call()))

        assertEquals(listOf(CognitivePhase.PLAN, CognitivePhase.LEARN, null), usage.byPhase.map { it.phase })
    }

    @Test
    fun `no events is no usage`() {
        assertEquals(RunUsage(), RunUsage.of(emptyList()))
    }

    @Test
    fun `usage round trips through JSON`() {
        val usage = RunUsage.of(stored(call(), judgment(callId = "decide-1", questionId = "goal_met")))

        val encoded = DEFAULT_JSON.encodeToString(RunUsage.serializer(), usage)

        assertEquals(usage, DEFAULT_JSON.decodeFromString(RunUsage.serializer(), encoded))
    }

    /** [events] as one run's rows, recorded a second apart. */
    private fun stored(vararg events: Event): List<StoredEvent> = events.mapIndexed { index, event ->
        StoredEvent(
            event = event,
            sequence = index + 1L,
            recordedAt = Instant.fromEpochMilliseconds(START_MS + index * 1_000L),
            causedBy = null,
            runId = RUN_ID,
        )
    }

    private fun call(
        agentId: String = "seat-host",
        seat: String? = "planner",
        phase: CognitivePhase? = CognitivePhase.PLAN,
        modelId: String = SONNET,
        usage: TokenUsage = TokenUsage(10, 1, 0.001),
        latencyMs: Long = 10,
        success: Boolean = true,
    ) = ProviderCallCompletedEvent(
        eventId = "call",
        timestamp = Instant.fromEpochMilliseconds(START_MS),
        eventSource = EventSource.Agent(agentId),
        workflowId = RUN_ID,
        agentId = agentId,
        cognitivePhase = phase,
        providerId = "anthropic",
        modelId = modelId,
        usage = usage,
        latencyMs = latencyMs,
        success = success,
        seat = seat,
    )

    private fun judgment(callId: String, questionId: String) = CognitiveEvent.JudgmentRecorded(
        eventId = "judgment-$callId-$questionId",
        timestamp = Instant.fromEpochMilliseconds(START_MS),
        eventSource = EventSource.Agent("seat-host"),
        agentId = "seat-host",
        callId = callId,
        questionId = questionId,
        questionVersion = "v1",
        questionType = "noul",
        stateDigest = "digest",
        answer = "true",
        distribution = mapOf("true" to 0.8, "false" to 0.2),
        confidence = 0.8,
        source = ConfidenceSource.MEASURED,
        modelSnapshot = ModelSnapshot(providerId = "typesafe", modelId = "jev-1.13.0"),
        locality = InferenceLocality.CLOUD,
        latencyMs = 412,
        usage = TokenUsage(inputTokens = 287, outputTokens = 20, estimatedCost = 0.000012),
        cognitivePhase = CognitivePhase.OBSERVE,
        seat = "planner",
    )

    private companion object {
        const val RUN_ID = "run-1"
        const val START_MS = 1_000_000L
        const val SONNET = "claude-sonnet-5"
        const val HAIKU = "claude-haiku-4-5"
    }
}
