package link.socket.ampere.eval.run

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import link.socket.ampere.trace.CallUsage
import org.junit.jupiter.api.Assumptions.abort

/**
 * AMPR-555: the committed live recordings, replayed offline to the numbers the README reports.
 *
 * A stale recording skips this test and says why; it does not fail it. Any change to a phase
 * prompt makes these recordings stale, and recording again costs money, so a failure here would
 * put a bill on every such change. That a stale recording never replays is `RunBenchPlaybackTest`'s
 * to prove. USD is not pinned: a price change in the catalogue moves it.
 */
class RunBenchRecordedTest {

    @Test
    fun `the committed recordings replay to the reported numbers`() = runBlocking<Unit> {
        val calls = listOf(RunArms.SOLO_LARGE, RunArms.TRIO_TIERED).flatMap { arm ->
            val path = "/run/${RunBenchLive.RECORDED_DIR}/$arm.jsonl"
            RecordedRunCall.decodeLines(assertNotNull(javaClass.getResource(path), path).readText())
        }
        val clock = PlaybackClock()
        // Never called: a playback stands in front of every seat.
        val unused = ScriptedTransport(clock, ScriptedTransport::seatsShownIn) { error("a replay called a transport") }

        val report = try {
            withRunHost(clock) { host ->
                RunBench(host, RunPlayback(calls, clock)).run(
                    cases = RunBenchCorpus.cases,
                    arms = RunArms.all(unused),
                    repeats = RunBenchLive.DEFAULT_REPEATS,
                )
            }
        } catch (stale: StaleRunRecordingException) {
            abort<RunBenchReport>(stale.message)
        }

        val solo = report.arm(RunArms.SOLO_LARGE)
        val trio = report.arm(RunArms.TRIO_TIERED)
        assertEquals(24 to 24, solo.goalsMet to solo.runs)
        assertEquals(22 to 24, trio.goalsMet to trio.runs)
        assertEquals(listOf<Long>(97, 129_996, 33_369), solo.total.counts())
        assertEquals(listOf<Long>(96, 126_118, 61_705), trio.total.counts())
        assertEquals(
            listOf(0, 2).map { RunKey("word-pipeline", RunArms.TRIO_TIERED, it) },
            report.records.filterNot { it.goalMet }.map { it.key },
        )
        assertTrue(report.arms.all { it.unknownUsage == 0 && it.unpricedRuns == 0 })
        assertEquals(emptyList(), unused.calls.toList())
        println(report.render())
    }

    private fun CallUsage.counts(): List<Long> = listOf(modelCalls.toLong(), inputTokens, outputTokens)
}
