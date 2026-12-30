package link.socket.ampere.eval.run

/**
 * The first goals (AMPR-555). Each is constructed, needs no tool, and has one right answer that
 * [RunBenchCorpusTest] works out for itself, so a miss is the run's and not the corpus's.
 *
 * They are picked to take several steps and to have a wrong answer that is easy to reach: the
 * greedy pick, the holiday forgotten, the tie broken by the wrong rule. A goal every arm meets
 * compares nothing.
 *
 * A changed goal or id makes every recording of it stale.
 */
internal object RunBenchCorpus {

    val cases: List<RunCase> = listOf(
        case(
            id = "workshop-schedule",
            expected = "A, C, D",
            goal = """
                A workshop has 10 hours left this week and five jobs it could take. Each job is done whole or not
                at all, and no two overlap. Job A takes 3 hours and earns 8. Job B takes 4 hours and earns 9. Job C
                takes 5 hours and earns 13. Job D takes 2 hours and earns 3. Job E takes 6 hours and earns 14.
                Which jobs earn the most in the time left? Give their letters in alphabetical order, separated by
                commas.
            """,
        ),
        case(
            id = "build-duration",
            expected = "21",
            goal = """
                A cabin is built from these tasks, each in days: survey 2; permits 5, after the survey; foundation
                4, after the permits; frame 6, after the foundation; window delivery 9, after the survey; window
                fitting 1, after both the frame and the window delivery; roof 3, after the frame; inspection 1,
                after both the roof and the window fitting. Any number of tasks can run side by side. What is the
                fewest days from the start of the survey to the end of the inspection? Give the number alone.
            """,
        ),
        case(
            id = "seating-order",
            expected = "Cleo, Ana, Ben, Dev",
            goal = """
                Ana, Ben, Cleo and Dev sit in a row of four seats, numbered 1 to 4 from left to right. Ben is not in
                an end seat. Cleo is in the seat directly to the left of Ana. Dev is somewhere to the right of Ben.
                Who sits where? Give the four names from seat 1 to seat 4, separated by commas.
            """,
        ),
        case(
            id = "stock-ledger",
            expected = "10, 9",
            goal = """
                A store starts with 240 lamps. It ships three eighths of them. It then receives 46 more. A check
                finds a quarter of the lamps then in stock damaged, and they are thrown away. Another 18 go back to
                the supplier. The rest are packed in boxes of 12. How many full boxes are there, and how many lamps
                are left over? Give the two numbers in that order, separated by a comma.
            """,
        ),
        case(
            id = "working-days",
            expected = "2027-03-30",
            goal = """
                1 March 2027 is a Monday. A job takes 17 working days and its first working day is Thursday 4 March
                2027. Working days are Monday to Friday, except that 17 March and 26 March 2027 are holidays. On
                what date is its last working day? Give the date as YYYY-MM-DD.
            """,
        ),
        case(
            id = "divisor-count",
            expected = "70",
            goal = """
                How many whole numbers from 1 to 200, both included, are divisible by 3 or by 5 but are not
                divisible by 4? Give the number alone.
            """,
        ),
        case(
            id = "word-pipeline",
            expected = "nref-robrah-teloiv-ztrauq",
            goal = """
                Take these words: lantern, harbor, maple, quartz, ember, violet, fern. Keep only the words with an
                even number of letters. Reverse the letters of each word you kept. Put the reversed words in
                alphabetical order. Join them with hyphens, in lower case.
            """,
        ),
        case(
            id = "league-table",
            expected = "Blues, Golds, Greens, Reds",
            goal = """
                Four teams each played the others once: Reds 2-1 Blues, Reds 0-0 Greens, Reds 1-3 Golds, Blues 2-0
                Greens, Blues 1-1 Golds, Greens 3-1 Golds. A win is 3 points and a draw is 1. Teams level on points
                are ranked by goal difference, and teams still level by goals scored, higher first in both. Give the
                teams from first to last, separated by commas.
            """,
        ),
    )

    private fun case(id: String, expected: String, goal: String) = RunCase(
        id = id,
        goal = goal.trimIndent().replace("\n", " ") + " " + FinalAnswerCheck.INSTRUCTION,
        check = FinalAnswerCheck(expected),
    )
}
