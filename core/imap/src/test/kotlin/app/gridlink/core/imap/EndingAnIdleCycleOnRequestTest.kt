@file:Suppress("Wrapping", "PropertyWrapping", "MaxLineLength", "Indentation") // As upstream Sterna wrote it.

package app.gridlink.core.imap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * The owner of a watch asking it, from another thread, to end its IDLE cycle now: the IDLE window is
 * counted by a clock that stops while the phone sleeps, so a dead link is only found by an owner that
 * wakes up and asks. Windows are long wherever the request, and not the window, must be what acts.
 *
 * The server having seen `IDLE` does not say the client has read the `+`: [request] asks again while
 * the answer is `BUSY`, which writes nothing.
 */
class EndingAnIdleCycleOnRequestTest {

    /** What the watch told its owner. */
    private class Owner {
        val changes = AtomicInteger()
        val flagChanges = AtomicInteger()
        val closes = AtomicInteger()
        val refusals = AtomicInteger()
        val closed = CountDownLatch(1)

        fun losses() = closes.get() + refusals.get()
    }

    /** Selects, grants IDLE with [onIdle] (given its ordinal), completes it on DONE with [onDone], and counts the DONE no IDLE was open for. */
    private class Server(
        cutAfter: (String) -> List<String>? = { null },
        halfClosesAfterCut: Boolean = false,
        onSelect: (String) -> String = { selectResponse(it) },
        onIdle: (tag: String, n: Int) -> String = { _, _ -> "+ idling\r\n" },
        onDone: (tag: String, n: Int) -> String = { tag, _ -> "$tag OK idle terminated\r\n" },
    ) : AutoCloseable {
        val strayDones = AtomicInteger()
        private var openIdle: String? = null
        private var idles = 0

        val fake = FakeImapServer(
            cutAfter = cutAfter,
            halfClosesAfterCut = halfClosesAfterCut,
            responder = { tag, line ->
                when {
                    line.startsWith("SELECT") -> onSelect(tag)
                    line == "IDLE" -> { openIdle = tag; onIdle(tag, ++idles) }
                    line == "DONE" -> {
                        val ended = openIdle
                        openIdle = null
                        if (ended == null) { strayDones.incrementAndGet(); "" } else onDone(ended, idles)
                    }
                    else -> ok(tag)
                }
            },
        )

        /** What came after the login: the SELECT, then the cycles. */
        fun cycles(): List<String> = fake.commands.toList().dropWhile { !it.startsWith("SELECT") }.drop(1)

        fun seen(line: String): Int = cycles().count { it == line }

        fun awaitSeen(line: String, times: Int = 1) {
            val deadline = System.nanoTime() + WAIT_MS * 1_000_000
            while (seen(line) < times && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue("the server never saw $times $line: ${fake.commands}", seen(line) >= times)
        }

        override fun close() = fake.close()
    }

    private fun watch(
        server: Server,
        owner: Owner,
        windowMs: Int = LONG_MS,
        doneReadMs: Int = LONG_MS,
        onChanged: () -> Unit = {},
    ) = ImapIdleConnection(
        client = ImapClient(),
        config = server.fake.config,
        mailbox = "INBOX",
        onChanged = { owner.changes.incrementAndGet(); onChanged() },
        onClosed = { owner.closes.incrementAndGet(); owner.closed.countDown() },
        idleWindowMs = windowMs,
        doneReadMs = doneReadMs,
    )

    private class Answer(val end: CycleEnd, val tookMs: Long)

    /** One request, off the test thread; null if it is still blocked after [withinMs]. */
    private fun requestOnce(watch: ImapIdleConnection, withinMs: Long = WAIT_MS): Answer? {
        val answer = CompletableFuture<Answer>()
        Thread {
            val started = System.nanoTime()
            val end = watch.requestCycleEnd()
            answer.complete(Answer(end, (System.nanoTime() - started) / 1_000_000))
        }.apply { isDaemon = true; start() }
        return try {
            answer.get(withinMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            null
        }
    }

    /** Requests until one finds the watch in IDLE, or [WAIT_MS] is spent; the last answer either way. */
    private fun request(watch: ImapIdleConnection): Answer? {
        val deadline = System.nanoTime() + WAIT_MS * 1_000_000
        while (true) {
            val answer = requestOnce(watch)
            if (answer?.end != CycleEnd.BUSY || System.nanoTime() > deadline) return answer
            Thread.sleep(5)
        }
    }

    /** Closes the watch and waits for the server to read the end of the stream: every byte written is then in its list. */
    private fun closeAndDrain(watch: ImapIdleConnection, server: Server) {
        watch.close()
        server.fake.awaitDone()
    }

    @Test(timeout = 60_000)
    fun `a request on a link that died in silence drops it, and the owner is told once`() {
        Server(cutAfter = { if (it == "IDLE") listOf("+ idling") else null }).use { server ->
            val owner = Owner()
            val doneReadMs = 300
            val watch = watch(server, owner, doneReadMs = doneReadMs)
            try {
                server.awaitSeen("IDLE")
                val asked = System.nanoTime()
                val answer = request(watch)
                assertEquals("a request on a dead link", CycleEnd.DROPPED, answer?.end)
                assertTrue(
                    "dropped after ${answer!!.tookMs}ms: a slow server had not been given its ${doneReadMs}ms",
                    answer.tookMs >= doneReadMs,
                )
                assertTrue("the owner was never told of the dead link", owner.closed.await(BOUND_MS, TimeUnit.MILLISECONDS))
                val tookMs = (System.nanoTime() - asked) / 1_000_000
                assertTrue("the owner was told ${tookMs}ms after the request", tookMs < BOUND_MS)
                server.fake.awaitDone()
                Thread.sleep(QUIET_MS)
                assertEquals("onClosed for one loss", 1, owner.closes.get())
                assertEquals("onNotHeld for a mailbox that was held", 0, owner.refusals.get())
                assertEquals(listOf("IDLE", "DONE"), server.cycles())
                assertEquals("a request on a watch that has ended", CycleEnd.DROPPED, requestOnce(watch)?.end)
            } finally {
                watch.close()
            }
        }
    }

    @Test(timeout = 60_000)
    fun `a link that ends while the request waits is dropped at once, not at the bound`() {
        Server(cutAfter = { if (it == "DONE") emptyList() else null }, halfClosesAfterCut = true).use { server ->
            val owner = Owner()
            val watch = watch(server, owner)
            try {
                server.awaitSeen("IDLE")
                val answer = request(watch)
                assertEquals(CycleEnd.DROPPED, answer?.end)
                assertTrue("the request outlived the link by ${answer!!.tookMs}ms", answer.tookMs < BOUND_MS)
                assertTrue("the owner was never told", owner.closed.await(BOUND_MS, TimeUnit.MILLISECONDS))
                Thread.sleep(QUIET_MS)
                assertEquals(1, owner.losses())
            } finally {
                watch.close()
            }
        }
    }

    @Test(timeout = 60_000)
    fun `a request on a living link is answered and the watch idles again, as often as asked`() {
        Server().use { server ->
            val owner = Owner()
            val watch = watch(server, owner)
            try {
                server.awaitSeen("IDLE")
                assertEquals(CycleEnd.ANSWERED, request(watch)?.end)
                server.awaitSeen("IDLE", times = 2)
                assertEquals(listOf("IDLE", "DONE", "IDLE"), server.cycles())
                assertEquals("the second request", CycleEnd.ANSWERED, request(watch)?.end)
                server.awaitSeen("IDLE", times = 3)
                closeAndDrain(watch, server)
                assertEquals(listOf("IDLE", "DONE", "IDLE", "DONE", "IDLE"), server.cycles())
                assertEquals("a living link was reported lost", 0, owner.losses())
                assertEquals("nothing happened in the mailbox", 0, owner.changes.get() + owner.flagChanges.get())
            } finally {
                watch.close()
            }
        }
    }

    @Test(timeout = 60_000)
    fun `an EXISTS between the requested DONE and its answer reaches the owner`() {
        Server(onDone = { tag, n -> (if (n == 1) "* 11 EXISTS\r\n" else "") + "$tag OK idle terminated\r\n" }).use { server ->
            val owner = Owner()
            val watch = watch(server, owner)
            try {
                server.awaitSeen("IDLE")
                assertEquals(CycleEnd.ANSWERED, request(watch)?.end)
                server.awaitSeen("IDLE", times = 2)
                assertEquals("a message announced on the way out of IDLE was never notified", 1, owner.changes.get())
                assertEquals(CycleEnd.ANSWERED, request(watch)?.end)
                server.awaitSeen("IDLE", times = 3)
                assertEquals("one EXISTS is one change", 1, owner.changes.get())
                closeAndDrain(watch, server)
                assertEquals(listOf("IDLE", "DONE", "IDLE", "DONE", "IDLE"), server.cycles())
                assertEquals(0, owner.losses())
            } finally {
                watch.close()
            }
        }
    }

    @Test(timeout = 60_000)
    fun `a request while a callback runs finds the watch busy and writes nothing`() {
        val inCallback = CountDownLatch(1)
        val release = CountDownLatch(1)
        Server(onIdle = { _, n -> if (n == 1) "+ idling\r\n* 11 EXISTS\r\n" else "+ idling\r\n" }).use { server ->
            val owner = Owner()
            val watch = watch(server, owner, onChanged = { inCallback.countDown(); release.await() })
            try {
                assertTrue("the EXISTS never reached the owner", inCallback.await(WAIT_MS, TimeUnit.MILLISECONDS))
                assertEquals(CycleEnd.BUSY, requestOnce(watch)?.end)
                release.countDown()
                assertEquals("once the callback has returned", CycleEnd.ANSWERED, request(watch)?.end)
                server.awaitSeen("IDLE", times = 3)
                closeAndDrain(watch, server)
                assertEquals(listOf("IDLE", "DONE", "IDLE", "DONE", "IDLE"), server.cycles())
                assertEquals(0, owner.losses())
            } finally {
                release.countDown()
                watch.close()
            }
        }
    }

    @Test(timeout = 60_000)
    fun `a request before the SELECT is answered finds the watch opening and writes nothing`() {
        val release = CountDownLatch(1)
        Server(onSelect = { release.await(); selectResponse(it) }).use { server ->
            val owner = Owner()
            val watch = watch(server, owner)
            try {
                val deadline = System.nanoTime() + WAIT_MS * 1_000_000
                while (server.fake.commands.toList().none { it.startsWith("SELECT") } && System.nanoTime() < deadline) Thread.sleep(5)
                assertTrue("no SELECT: ${server.fake.commands}", server.fake.commands.toList().any { it.startsWith("SELECT") })
                assertEquals(CycleEnd.OPENING, requestOnce(watch)?.end)
                release.countDown()
                server.awaitSeen("IDLE")
                assertEquals("once the mailbox is held", CycleEnd.ANSWERED, request(watch)?.end)
                server.awaitSeen("IDLE", times = 2)
                closeAndDrain(watch, server)
                assertEquals(listOf("IDLE", "DONE", "IDLE"), server.cycles())
                assertEquals(0, owner.losses())
            } finally {
                release.countDown()
                watch.close()
            }
        }
    }

    @Test(timeout = 60_000)
    fun `a request before the continuation of IDLE finds the watch busy and writes nothing`() {
        val release = CountDownLatch(1)
        Server(onIdle = { _, _ -> release.await(); "+ idling\r\n" }).use { server ->
            val owner = Owner()
            val watch = watch(server, owner)
            try {
                server.awaitSeen("IDLE")
                assertEquals(CycleEnd.BUSY, requestOnce(watch)?.end)
                release.countDown()
                assertEquals("once the IDLE is granted", CycleEnd.ANSWERED, request(watch)?.end)
                server.awaitSeen("IDLE", times = 2)
                closeAndDrain(watch, server)
                assertEquals(listOf("IDLE", "DONE", "IDLE"), server.cycles())
                assertEquals(0, owner.losses())
            } finally {
                release.countDown()
                watch.close()
            }
        }
    }

    /** With an EXISTS ahead of the missing `+`, the other thing that ends a cycle and must not end this one. */
    @Test(timeout = 60_000)
    fun `an IDLE never granted ends as a lost link, without a DONE`() {
        Server(onIdle = { _, _ -> "* 11 EXISTS\r\n" }).use { server ->
            val owner = Owner()
            val watch = watch(server, owner, windowMs = 300, doneReadMs = 300)
            try {
                assertTrue("the owner was never told", owner.closed.await(WAIT_MS, TimeUnit.MILLISECONDS))
                server.fake.awaitDone()
                assertEquals("DONE written before the continuation: ${server.cycles()}", 0, server.seen("DONE"))
                assertEquals("IDLE asked again on a link that never granted it", 1, server.seen("IDLE"))
                Thread.sleep(QUIET_MS)
                assertEquals(1, owner.losses())
            } finally {
                watch.close()
            }
        }
    }

    @Test(timeout = 60_000)
    fun `a link that dies before the continuation of IDLE is lost at the answer bound, not at the window`() {
        Server(cutAfter = { if (it == "IDLE") emptyList() else null }).use { server ->
            val owner = Owner()
            val watch = watch(server, owner, doneReadMs = 300)
            try {
                server.awaitSeen("IDLE")
                assertTrue(
                    "the owner heard nothing ${BOUND_MS}ms after an IDLE never granted, ${LONG_MS}ms window: ${server.cycles()}",
                    owner.closed.await(BOUND_MS, TimeUnit.MILLISECONDS),
                )
                server.fake.awaitDone()
                assertEquals("DONE written before the continuation: ${server.cycles()}", 0, server.seen("DONE"))
                Thread.sleep(QUIET_MS)
                assertEquals(1, owner.closes.get())
                assertEquals("the mailbox was held", 0, owner.refusals.get())
            } finally {
                watch.close()
            }
        }
    }

    /** Status lines without end, and never a `+`: a bound counted from the last line read would never run out. */
    private class ChattySocket : Socket() {
        val writes: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
        private val endsAt = System.nanoTime() + 2 * BOUND_MS * 1_000_000

        override fun getInputStream(): InputStream = object : InputStream() {
            override fun read(): Int = throw UnsupportedOperationException("the session reads through a buffer")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (System.nanoTime() > endsAt) return -1
                Thread.sleep(20)
                val line = "* OK Still here\r\n".toByteArray(Charsets.ISO_8859_1)
                line.copyInto(b, off)
                return line.size
            }
        }

        override fun getOutputStream(): OutputStream = object : OutputStream() {
            override fun write(b: Int) { writes += String(byteArrayOf(b.toByte()), Charsets.ISO_8859_1) }
            override fun write(b: ByteArray, off: Int, len: Int) { writes += String(b, off, len, Charsets.ISO_8859_1) }
        }

        override fun getSoTimeout(): Int = 0
        override fun setSoTimeout(millis: Int) = Unit
    }

    @Test(timeout = 60_000)
    fun `status lines ahead of a continuation that never comes do not prolong the wait for it`() {
        val socket = ChattySocket()
        val started = System.nanoTime()
        val failure = runCatching { ImapSession(socket).idle(LONG_MS, doneReadMs = 300) }.exceptionOrNull()
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("an IDLE never granted ended with $failure", failure is ImapException)
        assertTrue("idle() waited ${tookMs}ms for the continuation, 300ms bound", tookMs in 300 until BOUND_MS)
        assertEquals(listOf("a1 IDLE\r\n"), socket.writes.toList())
    }

    @Test(timeout = 60_000)
    fun `an EXISTS ahead of the continuation reaches the owner and the watch idles again`() {
        Server(onIdle = { _, n -> if (n == 1) "* 11 EXISTS\r\n+ idling\r\n" else "+ idling\r\n" }).use { server ->
            val owner = Owner()
            val watch = watch(server, owner)
            try {
                server.awaitSeen("IDLE", times = 2)
                assertEquals("a message announced before the continuation", 1, owner.changes.get())
                closeAndDrain(watch, server)
                assertEquals(listOf("IDLE", "DONE", "IDLE"), server.cycles())
                assertEquals(0, owner.losses())
            } finally {
                watch.close()
            }
        }
    }

    @Test(timeout = 60_000)
    fun `a window that ends while the requested DONE is unanswered writes no second one`() {
        val windowMs = 700
        Server(onDone = { tag, _ -> Thread.sleep(windowMs + 300L); "$tag OK idle terminated\r\n" }).use { server ->
            val owner = Owner()
            val watch = watch(server, owner, windowMs = windowMs)
            try {
                server.awaitSeen("IDLE")
                assertEquals(CycleEnd.ANSWERED, request(watch)?.end)
                server.awaitSeen("IDLE", times = 2)
                closeAndDrain(watch, server)
                assertEquals("a DONE with no IDLE open: ${server.cycles()}", 0, server.strayDones.get())
                assertEquals(0, owner.losses())
            } finally {
                watch.close()
            }
        }
    }

    @Test(timeout = 60_000)
    fun `a request while the window's own DONE is unanswered writes no second one`() {
        val release = CountDownLatch(1)
        Server(onDone = { tag, _ -> release.await(); "$tag OK idle terminated\r\n" }).use { server ->
            val owner = Owner()
            val watch = watch(server, owner, windowMs = 300)
            try {
                server.awaitSeen("DONE")
                assertEquals(CycleEnd.BUSY, requestOnce(watch)?.end)
                release.countDown()
                server.awaitSeen("IDLE", times = 2)
                closeAndDrain(watch, server)
                assertEquals("a DONE with no IDLE open: ${server.cycles()}", 0, server.strayDones.get())
                assertEquals(0, owner.losses())
            } finally {
                release.countDown()
                watch.close()
            }
        }
    }

    /** The pause sweeps across the window, so that some cycles end by the request, some by the window, and some by both at once. */
    @Test(timeout = 60_000)
    fun `requests and window ends that collide leave one DONE per IDLE`() {
        Server().use { server ->
            val owner = Owner()
            val watch = watch(server, owner, windowMs = 50)
            try {
                server.awaitSeen("IDLE")
                var answered = 0
                repeat(80) { i ->
                    when (val end = requestOnce(watch)?.end) {
                        CycleEnd.ANSWERED -> answered++
                        CycleEnd.BUSY -> Unit
                        else -> assertEquals("request $i on a living link", CycleEnd.ANSWERED, end)
                    }
                    Thread.sleep(i * 7L % 90)
                }
                closeAndDrain(watch, server)
                assertTrue("no request ever found the watch in IDLE", answered > 0)
                assertTrue("no window ever ended a cycle, nothing collided", server.seen("DONE") > answered)
                assertEquals("DONE with no IDLE open", 0, server.strayDones.get())
                assertEquals(0, owner.losses())
            } finally {
                watch.close()
            }
        }
    }

    @Test(timeout = 60_000)
    fun `closing the watch frees a request that waits, and reports nothing`() {
        Server(cutAfter = { if (it == "IDLE") listOf("+ idling") else null }).use { server ->
            val owner = Owner()
            val watch = watch(server, owner)
            try {
                server.awaitSeen("IDLE")
                val pending = CompletableFuture<CycleEnd>()
                Thread { pending.complete(request(watch)?.end) }.apply { isDaemon = true; start() }
                server.awaitSeen("DONE")
                assertFalse("the request did not wait for the answer: $pending", pending.isDone)

                val started = System.nanoTime()
                watch.close()
                val end = try {
                    pending.get(BOUND_MS, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    null
                }
                val tookMs = (System.nanoTime() - started) / 1_000_000
                assertEquals("the request, ${tookMs}ms after the close, ${LONG_MS}ms bound", CycleEnd.DROPPED, end)
                server.fake.awaitDone()
                Thread.sleep(QUIET_MS)
                assertEquals("a close the owner asked for was reported to it", 0, owner.losses())
                assertEquals("a request on a closed watch", CycleEnd.DROPPED, requestOnce(watch)?.end)
                assertEquals(listOf("IDLE", "DONE"), server.cycles())
            } finally {
                watch.close()
            }
        }
    }

    @Test(timeout = 60_000)
    fun `an IDLE the server refuses ends the watch once, without asking again`() {
        assertEndsUnasked { tag -> "$tag NO [UNAVAILABLE] not now\r\n" }
    }

    @Test(timeout = 60_000)
    fun `an IDLE the server ends by itself ends the watch once, without asking again`() {
        assertEndsUnasked { tag -> "+ idling\r\n$tag OK idle terminated\r\n" }
    }

    private fun assertEndsUnasked(onIdle: (String) -> String) {
        Server(onIdle = { tag, _ -> onIdle(tag) }).use { server ->
            val owner = Owner()
            val watch = watch(server, owner)
            try {
                val told = owner.closed.await(BOUND_MS, TimeUnit.MILLISECONDS)
                assertTrue(
                    "the owner heard nothing ${BOUND_MS}ms after the server completed an IDLE nobody ended: ${server.cycles()}",
                    told,
                )
                server.fake.awaitDone()
                assertEquals("IDLE written again at a server that will not hold it", 1, server.seen("IDLE"))
                assertEquals("DONE written for an IDLE already completed", 0, server.seen("DONE"))
                Thread.sleep(QUIET_MS)
                assertEquals(1, owner.closes.get())
                assertEquals("the mailbox was held", 0, owner.refusals.get())
            } finally {
                watch.close()
            }
        }
    }

    private companion object {
        /** A window or an answer bound that must never be what ends the wait. */
        const val LONG_MS = 60_000
        const val WAIT_MS = 5_000L
        const val BOUND_MS = 2_000L
        const val QUIET_MS = 300L
    }
}
