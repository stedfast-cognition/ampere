package link.socket.ampere.eval.run

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.runBlocking
import link.socket.ampere.agents.domain.reasoning.Plan
import link.socket.ampere.propel.PlanDecision
import link.socket.ampere.propel.PlanGate
import link.socket.ampere.propel.RunPolicy
import link.socket.ampere.propel.RunStatus
import link.socket.ampere.trace.CallUsage
import link.socket.ampere.trace.RunUsage

/**
 * AMPR-555 task 1: two arms over two goals through the production run host, on a transport with a
 * fixed price, so every number in the report is one this file can state.
 */
class RunBenchTest {

    private val clock = PlaybackClock()
    private val cases = listOf(
        RunCase("sum", "Add two and two. ${FinalAnswerCheck.INSTRUCTION}", FinalAnswerCheck("4")),
        RunCase("product", "Multiply three by three. ${FinalAnswerCheck.INSTRUCTION}", FinalAnswerCheck("9")),
    )

    /** Right about the sum everywhere; right about the product only where a checker looks at it. */
    private val transport = ScriptedTransport(clock, ScriptedTransport::seatsShownIn) { prompt ->
        when {
            "Add two and two" in prompt -> "ANSWER: 4"
            "by checker" in prompt.substringAfter("Step to carry out:").lines().first() -> "ANSWER: 9"
            else -> "ANSWER: 6"
        }
    }

    @Test
    fun `each arm's goals met, cost and seats are the scripted ones`() = runBlocking<Unit> {
        val report = withRunHost(clock) { RunBench(it).run(cases, RunArms.all(transport)) }

        val solo = report.arm(RunArms.SOLO_LARGE)
        assertEquals(2, solo.runs)
        assertEquals(1, solo.goalsMet)
        // PERCEIVE, PLAN and one step, twice, all on the large model.
        assertEquals(cost(modelCalls = 6, input = 6_000, output = 600, usd = 3.0), solo.total)
        assertEquals(mapOf<String?, CallUsage>("solo" to solo.total), solo.bySeat)
        assertEquals(3.0, solo.usdPerGoalMet)

        val trio = report.arm(RunArms.TRIO_TIERED)
        assertEquals(2, trio.goalsMet)
        assertEquals(cost(modelCalls = 8, input = 4_800, output = 480, usd = 2.5), trio.total)
        assertEquals(
            mapOf<String?, CallUsage>(
                "lead" to cost(modelCalls = 4, input = 4_000, output = 400, usd = 2.0),
                "solver" to cost(modelCalls = 2, input = 400, output = 40, usd = 0.25),
                "checker" to cost(modelCalls = 2, input = 400, output = 40, usd = 0.25),
            ),
            trio.bySeat,
        )
        assertEquals(1.25, trio.usdPerGoalMet)
        assertEquals(transport.calls.size, solo.total.modelCalls + trio.total.modelCalls)

        // The first event of a run is stamped after its first call at the latest.
        for (arm in report.arms) {
            val all = arm.total.latencyMs.milliseconds
            assertTrue(arm.wallClock > all / 2 && arm.wallClock <= all, "${arm.wallClock} of $all")
        }
    }

    @Test
    fun `a run that succeeded with the wrong answer did not meet its goal`() = runBlocking<Unit> {
        val report = withRunHost(clock) {
            RunBench(it).run(cases, listOf(RunArms.soloLarge(transport)))
        }

        val missed = report.records.single { !it.goalMet }
        assertEquals("product", missed.key.caseId)
        assertEquals(RunStatus.Succeeded, missed.status)
        assertEquals(listOf("ANSWER: 6"), missed.outputs)
        assertTrue("not met: case 'product' on arm 'solo-large' repeat 0, run Succeeded" in report.render())
    }

    @Test
    fun `a report writes small amounts out`() {
        val usage = RunUsage(total = cost(modelCalls = 1, input = 1, output = 1, usd = 0.0007))
        val record = RunRecord(RunKey("c", "a", 0), goalMet = true, status = RunStatus.Succeeded, usage = usage)
        assertTrue("| $0.0007 | $0.0007 |" in RunBenchReport(listOf("a"), listOf(record)).render())
    }

    @Test
    fun `repeats are runs of their own and a budget reads each one`() = runBlocking<Unit> {
        val seen = mutableListOf<RunKey>()
        val report = withRunHost(clock) {
            RunBench(it).run(
                cases = cases.take(1),
                arms = RunArms.all(transport),
                repeats = 2,
                budget = UsageBudget(maxUsd = 1.3),
                onRecord = { record -> seen += record.key },
            )
        }

        assertEquals(report.records.map { it.key }, seen)
        assertEquals(listOf(0, 1, 0, 1), seen.map { it.repeat })
        // 1.50 a run against 1.25.
        assertEquals(2, report.arm(RunArms.SOLO_LARGE).overBudget)
        assertEquals(0, report.arm(RunArms.TRIO_TIERED).overBudget)
        assertFalse(assertNotNull(report.records.first().budget).passed)
    }

    @Test
    fun `a run that throws is a record and the bench goes on`() = runBlocking<Unit> {
        val broken = object : PlanGate {
            override suspend fun review(plan: Plan): PlanDecision = error("the gate is broken")
        }
        val arm = RunArms.soloLarge(transport)
        val report = withRunHost(clock) {
            RunBench(it).run(
                cases = cases.take(1),
                arms = listOf(arm.copy(id = "broken", policy = RunPolicy(planGate = broken)), arm),
            )
        }

        val threw = report.records.first()
        assertEquals("IllegalStateException: the gate is broken", threw.error)
        assertNull(threw.status)
        assertFalse(threw.goalMet)
        assertEquals(1, report.arm("broken").unknownUsage)
        assertEquals(1, report.arm(RunArms.SOLO_LARGE).goalsMet)
    }

    private fun cost(modelCalls: Int, input: Long, output: Long, usd: Double) = CallUsage(
        modelCalls = modelCalls,
        inputTokens = input,
        outputTokens = output,
        estimatedUsd = usd,
        latencyMs = modelCalls * ScriptedTransport.LATENCY_MS,
    )
}
