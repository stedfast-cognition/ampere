package link.socket.ampere.agents.execution.dispatch

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Writes a ticket into a worktree the way the operator's tooling already does
 * (AMPR-308, Context §4): the body and synced comments as one markdown file at
 * `.context/attachments/<source>-<uuid>/[<SOURCE>]-<identifier>.md`.
 *
 * Matching the existing convention is the point. An agent dispatched by hand reads
 * its ticket from exactly that path (verified in the AMPR-288 ethnography), so an
 * agent dispatched by the Switchboard gets the same input and the same repository
 * contract — `AGENTS.md` decides which concept cells it reads, never the dispatcher
 * (operator answer 6).
 *
 * Each of the ticket's blockers gets a file too (AMPR-535), in a `blockers/` directory
 * beside the ticket's own: what the blocking work found is background the ticket was
 * waiting for. Only the agent reads those files.
 *
 * Every file is staged and renamed into place, so an agent never reads half a ticket.
 */
class TicketContext(private val conventions: DispatchConventions) {

    /** The context file's path relative to the worktree root. */
    fun relativePath(ticket: DispatchTicket): String {
        val prefix = conventions.attachmentPrefix
        val key = (ticket.uuid ?: ticket.identifier).replace(UNSAFE, "-")
        val name = ticket.identifier.replace(UNSAFE, "-")
        return "$CONTEXT_DIRECTORY/$prefix-$key/[${prefix.uppercase()}]-$name.md"
    }

    /** The path of [blockerId]'s file for [ticket], relative to the worktree root. */
    fun blockerRelativePath(ticket: DispatchTicket, blockerId: String): String {
        val name = blockerId.replace(UNSAFE, "-")
        val directory = relativePath(ticket).substringBeforeLast('/')
        return "$directory/$BLOCKERS_DIRECTORY/[${conventions.attachmentPrefix.uppercase()}]-$name.md"
    }

    /** Write [ticket] and its [comments] into [worktree]. Returns the file written. */
    fun materialize(worktree: Path, ticket: DispatchTicket, comments: List<TicketComment>?): Path =
        write(worktree, relativePath(ticket), render(ticket, comments))

    /** Write [blocker]'s file for [ticket] into [worktree]. Returns the file written. */
    fun materializeBlocker(worktree: Path, ticket: DispatchTicket, blocker: BlockerContext): Path =
        write(worktree, blockerRelativePath(ticket, blocker.id), renderBlocker(ticket, blocker))

    private fun write(worktree: Path, relative: String, text: String): Path {
        val target = worktree.resolve(relative).normalize()
        require(target.startsWith(worktree.normalize())) { "the context path escapes the worktree: $target" }
        Files.createDirectories(target.parent)
        val staged = Files.createTempFile(target.parent, ".ticket-", ".tmp")
        try {
            Files.writeString(staged, text)
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(staged)
        }
        return target
    }

    /**
     * The file's contents.
     *
     * @param comments Null when they could not be read — said so in the file rather
     *   than written as an empty thread, so the agent does not take "no comments"
     *   for a fact.
     */
    fun render(ticket: DispatchTicket, comments: List<TicketComment>?): String = buildString {
        appendLine("# ${ticket.identifier}: ${ticket.title}")
        appendLine()
        ticket.url?.let {
            appendLine("**URL:** $it")
            appendLine()
        }
        appendLine("**Status:** ${ticket.statusName}")
        if (ticket.labels.isNotEmpty()) appendLine("**Labels:** ${ticket.labels.sorted().joinToString()}")
        appendLine()
        appendLine("## Description")
        appendLine()
        appendLine(ticket.description?.trimEnd() ?: "_No description._")
        appendLine()
        append(renderComments(comments))
    }

    private fun renderComments(comments: List<TicketComment>?): String = buildString {
        appendLine("## Comments")
        when {
            comments == null -> {
                appendLine()
                appendLine("_The comments could not be read when this file was written._")
            }

            comments.isEmpty() -> {
                appendLine()
                appendLine("_No comments._")
            }

            else -> comments.forEach { comment ->
                appendLine()
                appendLine("### ${comment.author ?: "unknown"} - ${comment.createdAt}")
                appendLine()
                appendLine(comment.body.trimEnd())
            }
        }
    }

    /**
     * A blocker's file: what it is to [ticket] first, so the agent does not take a
     * second ticket for a second task, then the blocker as [render] writes any ticket,
     * then its agent's closing message when there is one.
     */
    fun renderBlocker(ticket: DispatchTicket, blocker: BlockerContext): String = buildString {
        val id = blocker.id
        appendLine("# Background for ${ticket.identifier}: its blocker $id")
        appendLine()
        val closed = blocker.ticket?.let { "and closed as '${it.statusName}'" }
            ?: "but how it closed could not be read"
        appendLine("$id blocked ${ticket.identifier}, $closed. This file is background, not a task.")
        appendLine()
        if (blocker.ticket == null) {
            appendLine("_The ticket $id could not be read when this file was written._")
            appendLine()
            append(renderComments(blocker.comments))
        } else {
            append(render(blocker.ticket, blocker.comments))
        }
        blocker.closingMessage?.let { message ->
            appendLine()
            appendLine("## Closing message of the agent that worked on $id")
            appendLine()
            appendLine(message.trimEnd())
        }
    }

    companion object {

        /** Where blocker files go, beside the ticket's own file. */
        const val BLOCKERS_DIRECTORY: String = "blockers"

        /** The gitignored directory the operator's tooling writes ticket context into. */
        const val CONTEXT_DIRECTORY: String = ".context/attachments"

        private val UNSAFE = Regex("[^A-Za-z0-9._-]+")
    }
}

/**
 * What could be read about one blocker of a dispatched ticket.
 *
 * @property ticket Null when it could not be read.
 * @property comments Null when they could not be read.
 * @property closingMessage What the agent that last worked on it said as it finished,
 *   when this supervisor host still has it.
 */
data class BlockerContext(
    val id: String,
    val ticket: DispatchTicket?,
    val comments: List<TicketComment>?,
    val closingMessage: String? = null,
)
