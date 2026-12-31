@file:Suppress("Wrapping", "PropertyWrapping", "MaxLineLength", "Indentation") // As upstream Sterna wrote it.

package app.gridlink.core.imap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * A push connection whose link is dropped without a FIN or a RST (#310): the server neither answers
 * nor closes, and nothing the client reads ever ends on its own. Hence `halfClosesAfterCut = false`:
 * the half-close [FakeImapServer] ends a cut with is an EOF, which no dropped link ever sends.
 */
class IdleSeesADeadConnectionTest {

    /** Logs in, selects, answers IDLE with [onIdle] (given the IDLE's ordinal) and DONE with [onDone]. */
    private fun server(
        cutAfter: (String) -> List<String>? = { null },
        onIdle: (Int) -> String = { "+ idling\r\n" },
        onDone: (idleTag: String) -> String = { "$it OK idle terminated\r\n" },
    ): FakeImapServer {
        var idleTag = ""
        var idles = 0
        return FakeImapServer(
            cutAfter = cutAfter,
            halfClosesAfterCut = false,
            responder = { tag, line ->
                when {
                    line.startsWith("SELECT") -> selectResponse(tag)
                    line.startsWith("IDLE") -> { idleTag = tag; onIdle(++idles) }
                    line == "DONE" -> onDone(idleTag)
                    else -> ok(tag)
                }
            },
        )
    }

    private fun connection(
        server: FakeImapServer,
        windowMs: Int,
        doneReadMs: Int,
        onChanged: () -> Unit = {},
        onClosed: () -> Unit,
    ) = ImapIdleConnection(
        client = ImapClient(),
        config = server.config,
        mailbox = "INBOX",
        onChanged = onChanged,
        onClosed = onClosed,
        idleWindowMs = windowMs,
        doneReadMs = doneReadMs,
    )

    private fun closeOffThread(connection: ImapIdleConnection) {
        Thread { connection.close() }.apply { isDaemon = true; start() }.join(10_000)
    }

    @Test(timeout = 60_000)
    fun `a server gone silent during IDLE is reported once, after the window and within the exit bound`() {
        val windowMs = 1_500
        val doneReadMs = 1_000
        server(cutAfter = { if (it == "IDLE") listOf("+ idling") else null }).use { server ->
            val closes = AtomicInteger()
            val closed = CountDownLatch(1)
            val closedAfterMs = AtomicLong(-1)
            val started = System.nanoTime()
            val connection = connection(server, windowMs, doneReadMs) {
                closedAfterMs.compareAndSet(-1, (System.nanoTime() - started) / 1_000_000)
                closes.incrementAndGet()
                closed.countDown()
            }
            try {
                val boundMs = windowMs + doneReadMs + LOGOUT_COURTESY_MS + MARGIN_MS
                val reported = closed.await(boundMs, TimeUnit.MILLISECONDS)
                assertTrue(
                    "onClosed() was not called within ${boundMs}ms of a server that went silent " +
                        "mid-IDLE: the push connection sits on a dead link and nothing reconnects it. " +
                        "Commands the server saw: ${server.commands}",
                    reported,
                )
                assertTrue(
                    "onClosed() came after ${closedAfterMs.get()}ms, before the ${windowMs}ms IDLE " +
                        "window had even run out: the silence was not what ended it",
                    closedAfterMs.get() >= windowMs,
                )
                Thread.sleep(500)
                assertEquals("onClosed() was called more than once for one loss", 1, closes.get())
            } finally {
                closeOffThread(connection)
            }
        }
    }

    @Test(timeout = 60_000)
    fun `an IDLE whose DONE is never answered fails within the exit bound and restores the socket timeout`() {
        val windowMs = 300
        val doneReadMs = 1_000
        server(cutAfter = { if (it == "DONE") emptyList() else null }).use { server ->
            val socket = Socket(server.config.host, server.config.port)
            val session = ImapSession(socket)
            session.readGreeting()
            session.login(server.config.username, server.config.password)
            session.select("INBOX")
            socket.soTimeout = 4_321

            val outcome = CompletableFuture<Result<Boolean>>()
            val started = System.nanoTime()
            Thread { outcome.complete(runCatching { session.idle(windowMs, doneReadMs) }) }
                .apply { isDaemon = true; start() }
            val waitMs = windowMs + doneReadMs + MARGIN_MS
            val result = try {
                outcome.get(waitMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                null
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000

            assertNotNull(
                "idle() was still waiting ${waitMs}ms after writing DONE to a server that never " +
                    "answered it: the read after DONE has no bound. Commands: ${server.commands}",
                result,
            )
            val error = result!!.exceptionOrNull()
            assertTrue(
                "idle() ended with $result on a DONE nobody answered: the caller is told the " +
                    "connection is fine and parks in the next IDLE on a dead link",
                error is ImapException,
            )
            assertTrue(
                "idle() gave up after ${elapsedMs}ms, before window + exit bound " +
                    "(${windowMs + doneReadMs}ms)",
                elapsedMs >= windowMs + doneReadMs - SCHEDULING_SLACK_MS,
            )
            assertEquals(
                "idle() left its own read bound on the socket after failing",
                4_321,
                socket.soTimeout,
            )
            runCatching { socket.close() }
        }
    }

    @Test(timeout = 60_000)
    fun `a healthy server over three windows is never reported closed and one EXISTS is one change`() {
        val windowMs = 700
        server(onIdle = { n -> if (n == 2) "+ idling\r\n* 7 EXISTS\r\n" else "+ idling\r\n" }).use { server ->
            val changes = AtomicInteger()
            val closes = AtomicInteger()
            val connection = connection(
                server,
                windowMs,
                doneReadMs = 5_000,
                onChanged = { changes.incrementAndGet() },
                onClosed = { closes.incrementAndGet() },
            )
            try {
                val waitMs = 3L * windowMs + MARGIN_MS
                val deadline = System.currentTimeMillis() + waitMs
                while (idlesSeen(server) < 4 && System.currentTimeMillis() < deadline) Thread.sleep(20)

                assertTrue(
                    "only ${idlesSeen(server)} IDLE in ${waitMs}ms with a ${windowMs}ms window: the " +
                        "window given to the connection is not the one it idles with",
                    idlesSeen(server) >= 4,
                )
                assertEquals("a healthy server was reported closed", 0, closes.get())
                assertEquals("one EXISTS was not exactly one change", 1, changes.get())
            } finally {
                closeOffThread(connection)
            }
            assertEquals("closing on purpose was reported as a loss", 0, closes.get())
        }
    }

    @Test(timeout = 60_000)
    fun `an EXISTS that arrives between DONE and its completion is a change`() {
        server(onDone = { "* 5 EXISTS\r\n$it OK idle terminated\r\n" }).use { server ->
            val session = server.session()
            session.select("INBOX")

            assertTrue(
                "idle() returned false although the server announced `* 5 EXISTS` before completing " +
                    "the IDLE: a message that lands as DONE goes out is never notified",
                session.idle(500, doneReadMs = 5_000),
            )
            session.close()
        }
    }

    @Test(timeout = 60_000)
    fun `closing on purpose during the bounded read after DONE reports nothing`() {
        server(cutAfter = { if (it == "DONE") emptyList() else null }).use { server ->
            val closed = CountDownLatch(1)
            val connection = connection(server, windowMs = 300, doneReadMs = 20_000) { closed.countDown() }
            val deadline = System.currentTimeMillis() + 10_000
            while ("DONE" !in server.commands.toList() && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertTrue("the client never wrote DONE: ${server.commands}", "DONE" in server.commands.toList())

            closeOffThread(connection)

            assertFalse(
                "onClosed() was called for a close we asked for while idle() waited on its DONE",
                closed.await(2, TimeUnit.SECONDS),
            )
        }
    }

    @Test(timeout = 60_000)
    fun `a SELECT the server never answers is a lost connection, not a wait without end`() {
        server(cutAfter = { if (it.startsWith("SELECT")) emptyList() else null }).use { server ->
            val closed = CountDownLatch(1)
            val connection = ImapIdleConnection(
                client = ImapClient(),
                config = server.config,
                mailbox = "INBOX",
                onChanged = {},
                onClosed = { closed.countDown() },
                selectReadMs = 500,
            )
            try {
                assertTrue(closed.await(500 + LOGOUT_COURTESY_MS + MARGIN_MS, TimeUnit.MILLISECONDS))
            } finally {
                closeOffThread(connection)
            }
        }
    }

    @Test(timeout = 60_000)
    fun `a server that takes the connection and never greets is a lost connection, and is let go`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { silent ->
            val closed = CountDownLatch(1)
            val connection = ImapIdleConnection(
                client = ImapClient(),
                config = MailServerConfig(
                    host = silent.inetAddress.hostAddress!!,
                    port = silent.localPort,
                    security = MailSecurity.NONE,
                    username = "u",
                    password = "p",
                ),
                mailbox = "INBOX",
                onChanged = {},
                onClosed = { closed.countDown() },
                openMs = 500,
            )
            try {
                silent.accept().use { peer ->
                    assertTrue(
                        "still waiting for the greeting of a server that says nothing",
                        closed.await(500 + MARGIN_MS, TimeUnit.MILLISECONDS),
                    )
                    peer.soTimeout = 5_000
                    assertEquals("the failed connection was left open", -1, peer.getInputStream().read())
                }
            } finally {
                closeOffThread(connection)
            }
        }
    }

    private fun idlesSeen(server: FakeImapServer) = server.commands.toList().count { it == "IDLE" }

    private companion object {
        /** What `ImapSession.close` may wait for its LOGOUT on a silent peer, paid before onClosed. */
        const val LOGOUT_COURTESY_MS = 5_000L
        const val MARGIN_MS = 5_000L
        const val SCHEDULING_SLACK_MS = 100L
    }
}
