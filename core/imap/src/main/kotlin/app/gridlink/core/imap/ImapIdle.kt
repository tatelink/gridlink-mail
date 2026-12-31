package app.gridlink.core.imap

import java.io.Closeable

/**
 * Holds an IMAP connection in IDLE on a mailbox to push new-mail notifications.
 * Runs its own daemon thread because IDLE blocks. It leaves and re-enters IDLE every
 * [idleWindowMs], calls [onChanged] when mail arrives, and calls [onClosed] once if the connection
 * drops unexpectedly (so the owner can reconnect), a link that died silently included.
 * [close] tears the connection down without calling [onClosed].
 */
class ImapIdleConnection(
    private val client: ImapClient,
    private val config: MailServerConfig,
    private val mailbox: String,
    private val onChanged: () -> Unit,
    private val onClosed: () -> Unit,
    private val idleWindowMs: Int = IDLE_REFRESH_MS,
    private val doneReadMs: Int = IDLE_DONE_READ_MS,
    private val selectReadMs: Int = IDLE_SELECT_READ_MS,
    private val openMs: Int = IDLE_OPEN_MS,
) : Closeable {
    @Volatile private var running = true

    @Volatile private var session: ImapSession? = null

    @Volatile private var held = false

    @Volatile private var ended = false
    private val thread = Thread({ run() }, "imap-idle").apply { isDaemon = true; start() }

    private fun run() {
        try {
            val s = client.openSession(config, openMs)
            session = s
            s.withReadTimeout(selectReadMs) { s.select(mailbox) }
            held = true
            while (running) {
                val changed = s.idle(idleWindowMs, doneReadMs)
                if (!running) break
                if (changed) onChanged()
            }
        } catch (_: Throwable) {
            // Connection error or closed mid-IDLE; handled by onClosed below.
        } finally {
            ended = true
            runCatching { session?.close() }
            if (running) onClosed() // dropped unexpectedly — let the owner reconnect
        }
    }

    /** End the cycle now and say what the server made of it. Blocks; call it off the main thread. */
    fun requestCycleEnd(): CycleEnd {
        if (!running || ended) return CycleEnd.DROPPED
        val holding = session?.takeIf { held } ?: return CycleEnd.OPENING
        return holding.requestIdleEnd(doneReadMs)
    }

    override fun close() {
        running = false
        // Not `session.close()`: its LOGOUT would be written into the IDLE the other thread is in.
        session?.abort()
    }

    private companion object {
        /** Bounds how long a silently dropped link goes unseen, far inside RFC 2177's 29 minutes. */
        const val IDLE_REFRESH_MS = 4 * 60 * 1000
    }
}
