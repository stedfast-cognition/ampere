package link.socket.ampere.eval.run

import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import link.socket.ampere.domain.ai.model.AIModel_Claude

/**
 * AMPR-555 task 4: every goal's expected answer, worked out here from the goal's facts rather than
 * taken from the corpus, and the check that reads it. A weak check would spoil every comparison
 * made with it, so what it refuses is tested as closely as what it accepts.
 */
class RunBenchCorpusTest {

    @Test
    fun `every expected answer is the one the goal's facts give`() {
        val solved = mapOf(
            "workshop-schedule" to workshopSchedule(),
            "build-duration" to buildDuration(),
            "seating-order" to seatingOrder(),
            "stock-ledger" to stockLedger(),
            "working-days" to workingDays(),
            "divisor-count" to (1..200).count { (it % 3 == 0 || it % 5 == 0) && it % 4 != 0 }.toString(),
            "word-pipeline" to listOf("lantern", "harbor", "maple", "quartz", "ember", "violet", "fern")
                .filter { it.length % 2 == 0 }.map { it.reversed() }.sorted().joinToString("-"),
            "league-table" to leagueTable(),
        )
        assertEquals(solved, RunBenchCorpus.cases.associate { it.id to (it.check as FinalAnswerCheck).expected })
    }

    @Test
    fun `no goal gives its answer away and every goal asks for the line the check reads`() {
        assertTrue(RunBenchCorpus.cases.size >= 6)
        for (case in RunBenchCorpus.cases) {
            assertFalse((case.check as FinalAnswerCheck).expected in case.goal, case.id)
            assertTrue(case.goal.endsWith(FinalAnswerCheck.INSTRUCTION), case.id)
            assertFalse(case.check.isMet(listOf(case.goal)), "${case.id}: repeating the goal is not an answer")
        }
    }

    @Test
    fun `the check takes the last answer line whatever its dress`() {
        val check = FinalAnswerCheck("A, C, D")
        assertTrue(check.isMet(listOf("Working it out.\nANSWER: A, C, D")))
        assertTrue(check.isMet(listOf("**Answer:** `a,c , d`.")))
        assertTrue(check.isMet(listOf("ANSWER: B, E", "The first pass was greedy.\n- **ANSWER**: A, C, D")))
        assertTrue(check.isMet(listOf("ANSWER: A, C, D", "Checked: the answer above is right.")))
    }

    @Test
    fun `the check refuses an answer that is missing, buried, hedged or replaced`() {
        val check = FinalAnswerCheck("21")
        assertFalse(check.isMet(emptyList()))
        assertFalse(check.isMet(listOf("It takes 21 days.")))
        assertFalse(check.isMet(listOf("My ANSWER: 21")))
        assertFalse(check.isMet(listOf("ANSWER: 21 or 22")))
        assertFalse(check.isMet(listOf("ANSWER: 121")))
        assertFalse(check.isMet(listOf("ANSWER: 21", "ANSWER: 20")))
        assertFalse(check.isMet(listOf("ANSWER:")))
    }

    @Test
    fun `the shipped arms use models the catalogue still serves`() {
        assertTrue(listOf(RunArms.LARGE, RunArms.SMALL).all { it in AIModel_Claude.ALL_MODELS })
    }

    private fun workshopSchedule(): String {
        val jobs = mapOf("A" to (3 to 8), "B" to (4 to 9), "C" to (5 to 13), "D" to (2 to 3), "E" to (6 to 14))
        val picks = jobs.keys.fold(listOf(emptyList<String>())) { sets, job -> sets + sets.map { it + job } }
            .filter { pick -> pick.sumOf { jobs.getValue(it).first } <= 10 }
        val best = picks.maxOf { pick -> pick.sumOf { jobs.getValue(it).second } }
        return picks.single { pick -> pick.sumOf { jobs.getValue(it).second } == best }.joinToString(", ")
    }

    private fun buildDuration(): String {
        val survey = 2
        val frame = survey + 5 + 4 + 6
        val fitting = maxOf(frame, survey + 9) + 1
        return (maxOf(frame + 3, fitting) + 1).toString()
    }

    private fun seatingOrder(): String {
        fun orders(left: List<String>): List<List<String>> {
            if (left.isEmpty()) return listOf(emptyList())
            return left.flatMap { first ->
                orders(left - first).map { rest -> listOf(first) + rest }
            }
        }
        return orders(listOf("Ana", "Ben", "Cleo", "Dev")).single { row ->
            row.indexOf("Ben") in 1..2 &&
                row.indexOf("Cleo") + 1 == row.indexOf("Ana") &&
                row.indexOf("Dev") > row.indexOf("Ben")
        }.joinToString(", ")
    }

    private fun stockLedger(): String {
        val checked = 240 - 240 * 3 / 8 + 46
        val packed = checked - checked / 4 - 18
        return "${packed / 12}, ${packed % 12}"
    }

    private fun workingDays(): String {
        assertEquals(DayOfWeek.MONDAY, LocalDate.of(2027, 3, 1).dayOfWeek)
        val holidays = setOf(LocalDate.of(2027, 3, 17), LocalDate.of(2027, 3, 26))
        return generateSequence(LocalDate.of(2027, 3, 4)) { it.plusDays(1) }
            .filter { it.dayOfWeek !in setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY) && it !in holidays }
            .elementAt(16)
            .toString()
    }

    private fun leagueTable(): String {
        val results = listOf(
            Triple("Reds", "Blues", 2 to 1),
            Triple("Reds", "Greens", 0 to 0),
            Triple("Reds", "Golds", 1 to 3),
            Triple("Blues", "Greens", 2 to 0),
            Triple("Blues", "Golds", 1 to 1),
            Triple("Greens", "Golds", 3 to 1),
        )
        // Each team's games as goals for and against.
        val games = results
            .flatMap { (home, away, score) ->
                listOf(home to score, away to (score.second to score.first))
            }
            .groupBy({ it.first }, { it.second })

        fun points(team: String): Int = games.getValue(team).sumOf { (own, other) ->
            when {
                own > other -> 3L
                own == other -> 1L
                else -> 0L
            }
        }.toInt()
        val rank = compareByDescending(::points)
            .thenByDescending { team -> games.getValue(team).sumOf { it.first - it.second } }
            .thenByDescending { team -> games.getValue(team).sumOf { it.first } }
        return games.keys.sortedWith(rank).joinToString(", ")
    }
}
