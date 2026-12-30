package link.socket.ampere.propel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import link.socket.ampere.field.Hardness
import link.socket.ampere.field.Rule
import link.socket.ampere.roster.RoleId

/** What [RunQuotas] and [SeatQuota] accept, and the rules they become (AMPR-445, AMPR-544). */
class RunQuotasTest {

    @Test
    fun `run quotas become one Hard rule each and none for none`() {
        val quotas = RunQuotas(tokens = 5_000, wallClock = 30.minutes, steps = 12, usd = 1.5)

        assertEquals(
            listOf(
                Rule.Quota.Tokens(5_000) to Hardness.HARD,
                Rule.Quota.Time(30.minutes) to Hardness.HARD,
                Rule.Quota.Count(limit = 12, of = RunQuotas.STEPS) to Hardness.HARD,
                Rule.Quota.Cost(1.5) to Hardness.HARD,
            ),
            quotas.asRules(),
        )
        assertTrue(RunQuotas.None.asRules().isEmpty())
    }

    @Test
    fun `a seat quota becomes rules naming its seat and is not among the run's`() {
        val scout = SeatQuota(role = SCOUT, tokens = 2_000, usd = 0.25)

        assertEquals(
            listOf(
                Rule.Quota.Tokens(limit = 2_000, seat = "scout") to Hardness.HARD,
                Rule.Quota.Cost(limitUsd = 0.25, seat = "scout") to Hardness.HARD,
            ),
            scout.asRules(),
        )
        assertTrue(SeatQuota(role = SCOUT).asRules().isEmpty())
        assertTrue(RunQuotas(seats = listOf(scout)).asRules().isEmpty())
    }

    @Test
    fun `a role has one seat quota`() {
        RunQuotas(seats = listOf(SeatQuota(SCOUT, usd = 1.0), SeatQuota(RoleId("planner"), usd = 1.0)))

        val refused = assertFailsWith<IllegalArgumentException> {
            RunQuotas(seats = listOf(SeatQuota(SCOUT, usd = 1.0), SeatQuota(SCOUT, tokens = 100)))
        }

        assertTrue(refused.message.orEmpty().contains("scout"), "got '${refused.message}'")
    }

    @Test
    fun `a USD quota is a positive and finite amount`() {
        listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY).forEach { usd ->
            assertFailsWith<IllegalArgumentException>("$usd") { RunQuotas(usd = usd) }
            assertFailsWith<IllegalArgumentException>("$usd") { SeatQuota(role = SCOUT, usd = usd) }
        }
    }

    @Test
    fun `a seat's token quota allows at least one token`() {
        assertFailsWith<IllegalArgumentException> { SeatQuota(role = SCOUT, tokens = 0) }
    }

    private companion object {
        val SCOUT = RoleId("scout")
    }
}
