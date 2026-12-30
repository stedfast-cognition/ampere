package link.socket.ampere.eval.run

import com.aallam.openai.api.chat.ChatCompletion
import com.aallam.openai.api.chat.ChatCompletionRequest
import com.aallam.openai.api.chat.ChatMessage
import com.aallam.openai.api.chat.ChatRole
import com.aallam.openai.api.core.FinishReason
import com.aallam.openai.api.model.ModelId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.runBlocking
import link.socket.ampere.domain.ai.configuration.AIConfiguration
import link.socket.ampere.llm.UpstreamLlmClient
import link.socket.ampere.llm.UpstreamRefusal
import link.socket.ampere.llm.UpstreamRefusedException
import link.socket.ampere.llm.decide.DeterministicDecisionClient
import link.socket.ampere.propel.RunStatus

/** AMPR-555 task 3: a recorded run replays offline to the same report, or says why it cannot. */
class RunBenchPlaybackTest {

    private object Unreachable : UpstreamLlmClient {
        override suspend fun call(request: ChatCompletionRequest, configuration: AIConfiguration): ChatCompletion =
            fail("a replay must not reach a transport")
    }

    private val cases = listOf(
        RunCase("sum", "Add two and two. ${FinalAnswerCheck.INSTRUCTION}", FinalAnswerCheck("4")),
        RunCase("product", "Multiply three by three. ${FinalAnswerCheck.INSTRUCTION}", FinalAnswerCheck("9")),
    )

    @Test
    fun `a recorded run replays to the same report`() = runBlocking<Unit> {
        val (recorded, calls) = record()
        assertEquals(calls, RecordedRunCall.decodeLines(RecordedRunCall.encodeLines(calls)))

        val replayed = replay(RecordedRunCall.decodeLines(RecordedRunCall.encodeLines(calls)))

        assertEquals(recorded, replayed)
        assertEquals(4, replayed.arm(RunArms.TRIO_TIERED).goalsMet)
        assertTrue(replayed.arms.all { it.wallClock.isPositive() })
    }

    @Test
    fun `a reply that was cut off replays as cut off`() = runBlocking<Unit> {
        val (recorded, calls) = record(perception = "[{\"observation\": \"the goal is" to FinishReason.Length)

        assertTrue(calls.any { it.finishReason == "length" })
        assertEquals(recorded, replay(calls))
    }

    @Test
    fun `a changed prompt is a stale recording`() = runBlocking<Unit> {
        val (_, calls) = record()
        val reworded = cases.map { it.copy(goal = it.goal.replace("three by three", "3 by 3")) }

        val stale = assertFailsWith<StaleRunRecordingException> { replay(calls, reworded) }

        assertTrue(
            "case 'product' on arm 'solo-large' repeat 0: call 0 of seat 'solo'" in stale.message!!,
            stale.message,
        )
    }

    @Test
    fun `a call with no recording and a recording with no call are both stale`() = runBlocking<Unit> {
        val (_, calls) = record()

        val missing = assertFailsWith<StaleRunRecordingException> { replay(calls.dropLast(1)) }
        assertTrue("was not recorded" in missing.message!!, missing.message)

        val extra = calls + calls.last().copy(index = calls.last().index + 1)
        val leftOver = assertFailsWith<StaleRunRecordingException> { replay(extra) }
        assertTrue("never made" in leftOver.message!!, leftOver.message)
    }

    @Test
    fun `a failed call and a refusal replay as they happened`() = runBlocking<Unit> {
        val refusal = UpstreamRefusal(retryCanHelp = false, code = "out_of_credit", status = 402)
        val (recorded, calls) = record { prompt ->
            when {
                "Add two and two" in prompt -> error("the socket closed")
                else -> throw UpstreamRefusedException(refusal, "no credit")
            }
        }

        assertEquals(setOf(null, refusal), calls.filter { it.error != null }.map { it.refusal }.toSet())
        assertTrue(recorded.records.all { it.status == RunStatus.Failed && !it.goalMet })
        // A failed call's latency is the run's own reading of the real clock, so it is left out.
        assertEquals(recorded.records.map(::withoutLatency), replay(calls).records.map(::withoutLatency))
    }

    @Test
    fun `a seat with a decision transport is refused rather than half replayed`() = runBlocking<Unit> {
        val judge = DeterministicDecisionClient(name = "judge") { _, question -> question.answerKeys.first() }
        val arm = RunArms.soloLarge(Unreachable).let { solo ->
            solo.copy(seats = solo.seats.mapValues { it.value.copy(upstreamDecisionClient = judge) })
        }
        val clock = PlaybackClock()
        assertFailsWith<IllegalArgumentException> {
            withRunHost(clock) { RunBench(it, RunPlayback(emptyList(), clock)).run(cases, listOf(arm)) }
        }
    }

    @Test
    fun `the digest ignores when a prompt was built and nothing else`() {
        fun digest(content: String) = requestDigest(
            ChatCompletionRequest(
                model = ModelId("m"),
                messages = listOf(
                    ChatMessage(
                        role = ChatRole.User,
                        content = content,
                    ),
                ),
            ),
        )
        assertEquals(
            digest("Generated at: 2026-12-29T10:00:00Z\nDue 2026-12-30T10:00:00Z"),
            digest("Generated at: 2027-01-02T03:04:05.678901Z\nDue 2026-12-30T10:00:00Z"),
        )
        assertNotEquals(
            digest("Generated at: 2026-12-29T10:00:00Z\nDue 2026-12-30T10:00:00Z"),
            digest("Generated at: 2026-12-29T10:00:00Z\nDue 2026-12-31T10:00:00Z"),
        )
    }

    private suspend fun record(
        perception: Pair<String, FinishReason> = "[]" to FinishReason.Stop,
        answer: (String) -> String = { if ("Add two and two" in it) "ANSWER: 4" else "ANSWER: 9" },
    ): Pair<RunBenchReport, List<RecordedRunCall>> {
        val clock = PlaybackClock()
        val recorder = RunRecorder()
        val transport = ScriptedTransport(clock, ScriptedTransport::seatsShownIn, perception, answer)
        val report = withRunHost(clock) { RunBench(it, recorder).run(cases, RunArms.all(transport), repeats = 2) }
        assertEquals(transport.calls.size, recorder.calls.size)
        return report to recorder.calls
    }

    private suspend fun replay(calls: List<RecordedRunCall>, cases: List<RunCase> = this.cases): RunBenchReport {
        val clock = PlaybackClock()
        return withRunHost(clock) {
            RunBench(it, RunPlayback(calls, clock)).run(cases, RunArms.all(Unreachable), repeats = 2)
        }
    }

    private fun withoutLatency(record: RunRecord) = listOf(
        record.key,
        record.status,
        record.outputs,
        record.error,
        record.usage?.total?.copy(latencyMs = 0),
    )
}
