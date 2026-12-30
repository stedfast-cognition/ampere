package link.socket.ampere.agents.execution.dispatch

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.datetime.Instant
import link.socket.ampere.agents.execution.dispatch.FakeDispatchWorkSource.Companion.ticket
import link.socket.ampere.canon.CanonWorkStatus

/** The blocker files a dispatched agent reads beside its ticket (AMPR-535). */
class TicketContextTest {

    private val context = TicketContext(FakeDispatchWorkSource.CONVENTIONS)
    private val blocked = ticket("AMPR-2", blockers = listOf("AMPR-1"))
    private val blocker = ticket("AMPR-1", status = CanonWorkStatus.DONE, description = "Find the cache key.")
    private val comments = listOf(
        TicketComment("c1", "It is the run id.", Instant.fromEpochSeconds(1_700_000_000), "Operator"),
    )

    @Test
    fun `a blocker's file sits in a blockers directory beside the ticket's own`() {
        val directory = context.relativePath(blocked).substringBeforeLast('/')
        assertEquals("$directory/blockers/[LINEAR]-AMPR-1.md", context.blockerRelativePath(blocked, "AMPR-1"))
        assertFalse("/../" in context.blockerRelativePath(blocked, "../../../../escape"))
    }

    @Test
    fun `it opens by saying what it blocked, how it closed and that it is not a task`() {
        val text = context.renderBlocker(blocked, BlockerContext("AMPR-1", blocker, comments, "All done."))

        assertEquals(
            listOf(
                "# Background for AMPR-2: its blocker AMPR-1",
                "",
                "AMPR-1 blocked AMPR-2, and closed as 'Done'. This file is background, not a task.",
            ),
            text.lines().take(3),
        )
        assertTrue(context.render(blocker, comments) in text, "the blocker reads as any ticket does")
        assertTrue(text.trimEnd().endsWith("All done."), text)
    }

    @Test
    fun `a missing closing message leaves no section for one`() {
        val text = context.renderBlocker(blocked, BlockerContext("AMPR-1", blocker, comments))
        assertFalse("Closing message" in text, text)
    }

    @Test
    fun `what could not be read is said, and a closing message still follows`() {
        val text = context.renderBlocker(blocked, BlockerContext("AMPR-1", null, null, "All done."))
        assertTrue("how it closed could not be read" in text, text)
        assertTrue("The ticket AMPR-1 could not be read" in text, text)
        assertTrue("not a task" in text, text)
        assertTrue(text.trimEnd().endsWith("All done."), text)

        val noTicket = context.renderBlocker(blocked, BlockerContext("AMPR-1", null, comments))
        assertTrue("It is the run id." in noTicket, "comments that were read are kept: $noTicket")

        val noComments = context.renderBlocker(blocked, BlockerContext("AMPR-1", blocker, null))
        assertTrue("The comments could not be read" in noComments, noComments)
    }
}
