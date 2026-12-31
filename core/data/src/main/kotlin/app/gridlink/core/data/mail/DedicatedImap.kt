package app.gridlink.core.data.mail

import app.gridlink.core.imap.ImapConnectionLost
import app.gridlink.core.imap.ImapException
import app.gridlink.core.imap.ImapFolderHits
import app.gridlink.core.imap.ImapSearchCommand
import app.gridlink.core.imap.ImapSession
import app.gridlink.core.imap.searchFolders
import java.io.Closeable

/** One connection nobody else uses, dialled on first use and again after [drop]. */
internal class DedicatedImap(
    private val dial: () -> ImapSession,
    private val readTimeout: () -> Int,
) : Closeable {
    private var session: ImapSession? = null

    fun <T> ask(block: (ImapSession) -> T): T {
        val live = session ?: dial().also { session = it }
        return live.withReadTimeout(readTimeout()) { block(live) }
    }

    /** Forget a connection that can no longer be asked anything; the next [ask] dials a new one. */
    fun drop() {
        session?.abort()
        session = null
    }

    override fun close() {
        runCatching { session?.close() }
        session = null
    }
}

/**
 * One question put to folder after folder. A folder that fails costs its own answer only: when it
 * took the connection with it, the next folder gets a new one. Before, everything after the first
 * lost connection failed too, and a search looked finished having asked a fraction of the account.
 */
internal class ImapFolderWalk(
    private val command: ImapSearchCommand,
    private val requireAttachment: Boolean,
    private val limit: Int,
    private val stillWanted: () -> Boolean,
) {
    /** True when every one of [mailboxes] gave its whole answer. */
    fun over(link: DedicatedImap, mailboxes: List<String>, onHits: (ImapFolderHits) -> Unit): Boolean {
        var complete = true
        for (mailbox in mailboxes) {
            if (!stillWanted()) return false
            var answer = askFolder(link, mailbox)
            // Once more on a new connection when the old one was gone, but never after a timeout:
            // the same question would only take the same two minutes again.
            if (answer.failure is ImapConnectionLost && stillWanted()) answer = askFolder(link, mailbox)
            answer.failure?.let { android.util.Log.w("ImapSearch", "search failed in $mailbox: ${it.message}") }
            if (answer.unreachable) return false
            val hits = answer.hits
            if (hits != null && hits.messages.isNotEmpty()) onHits(hits)
            complete = complete && answer.failure == null && hits?.incomplete != true
        }
        return complete
    }

    private class Answer(val hits: ImapFolderHits?, val failure: Throwable?, val unreachable: Boolean = false)

    private fun askFolder(link: DedicatedImap, mailbox: String): Answer {
        var asked = false
        var failure: Throwable? = null
        val hits = try {
            link.ask { session ->
                asked = true
                session.searchFolders(
                    listOf(mailbox),
                    command,
                    requireAttachment,
                    limit,
                    stillWanted,
                    onFolderError = { _, error -> failure = error },
                )
            }
        } catch (dialling: Exception) {
            if (!asked && stillWanted()) return Answer(null, dialling, unreachable = true)
            throw dialling
        }
        // Anything but a plain refusal leaves the stream mid-answer or gone.
        val error = failure
        if (error != null && (error !is ImapException || error is ImapConnectionLost)) link.drop()
        return Answer(hits.firstOrNull(), error)
    }
}
