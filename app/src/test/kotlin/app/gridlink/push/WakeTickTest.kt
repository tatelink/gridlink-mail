@file:Suppress("Wrapping", "PropertyWrapping", "MaxLineLength", "Indentation") // As upstream Sterna wrote it.

package app.gridlink.push

import app.gridlink.core.data.account.AccountCredentials
import app.gridlink.core.data.account.MailProtocol
import app.gridlink.core.imap.CycleEnd
import app.gridlink.core.imap.CycleEnd.ANSWERED
import app.gridlink.core.imap.CycleEnd.BUSY
import app.gridlink.core.imap.CycleEnd.DROPPED
import app.gridlink.core.imap.CycleEnd.OPENING
import app.gridlink.core.imap.ImapClient
import app.gridlink.core.imap.ImapIdleConnection
import app.gridlink.core.imap.MailSecurity
import app.gridlink.core.imap.MailServerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The alarm that wakes the phone for the IMAP watches (#310), executed through [WakeTick] with a scripted phone:
 * when it is set and withdrawn, whom a ring asks, what it says and how long it keeps the phone awake. Not covered: that a sleeping phone
 * does ring, and that the time held awake is enough for a redial.
 */
class WakeTickTest {

    @Test fun `a ring asks every IMAP watch, inboxes and folders, and leaves a JMAP connection alone`() = runTest {
        val phone = Phone(this, imapLogins = setOf("a", "b"))
        phone.connections["a"] = phone.watch("a", ANSWERED)
        phone.connections["b"] = phone.watch("b", ANSWERED)
        val jmap = JmapHandle()
        phone.connections["jmap"] = jmap
        phone.folders += phone.ask("Lists", ANSWERED)
        phone.ring()
        assertEquals(listOf("a", "b", "Lists"), phone.asked)
        assertFalse("a JMAP connection was closed by a ring", jmap.closed)
        assertEquals(listOf(PushReconnect.wakeLine(listOf(ANSWERED, ANSWERED, ANSWERED), 0)), phone.lines)
    }

    /** The one test that sorts by the real type, on a watch its owner has closed: it answers without a network. */
    @Test fun `an IMAP watch is told from a JMAP connection by its type`() = runTest {
        val config = MailServerConfig("127.0.0.1", 1, MailSecurity.TLS, "u", "p")
        val imap = ImapIdleConnection(ImapClient(), config, "INBOX", {}, {}).also { it.close() }
        assertEquals(DROPPED, cycleEndOf(imap)?.invoke())
        val jmap = JmapHandle()
        assertEquals(null, cycleEndOf(jmap))
        assertFalse(jmap.closed)
    }

    @Test fun `the watches are asked side by side`() {
        val both = CountDownLatch(2)
        val meet = {
            both.countDown()
            if (both.await(10, TimeUnit.SECONDS)) ANSWERED else BUSY
        }
        val lines = runBlocking(Dispatchers.IO) {
            val phone = coroutineScope {
                Phone(this, imapLogins = setOf("a")).also {
                    it.connections["a"] = Watch(meet)
                    it.folders += meet
                    it.tick.ring()
                }
            }
            phone.lines
        }
        assertEquals("one request waited for the other's answer", listOf(PushReconnect.wakeLine(listOf(ANSWERED, ANSWERED), 0)), lines)
    }

    @Test fun `the phone is held awake before the receiver returns, ahead of any work`() = runTest {
        val phone = Phone(this, imapLogins = setOf("a"))
        phone.connections["a"] = phone.watch("a", ANSWERED)
        phone.events.clear()
        phone.tick.ring()
        assertEquals("ring() returned with the phone free to sleep", listOf("stay awake"), phone.events)
        runCurrent()
        assertEquals(listOf("stay awake", "set", "ask a", "log", "let sleep"), phone.events)
    }

    /** On a dispatcher that runs a launch in place, where work started first would show first. */
    @Test fun `the phone is held awake before the work is launched, not only before it runs`() {
        val phone = Phone(CoroutineScope(Dispatchers.Unconfined), imapLogins = setOf("a"))
        phone.connections["a"] = phone.watch("a", ANSWERED)
        phone.events.clear()
        phone.tick.ring()
        assertEquals(listOf("stay awake", "set", "ask a", "log", "let sleep"), phone.events)
    }

    /** Built without `endOf`, as the service builds it: every other test here scripts whom a ring asks. */
    @Test fun `a ring asks a real IMAP watch with nothing said of how`() {
        val config = MailServerConfig("127.0.0.1", 1, MailSecurity.TLS, "u", "p")
        val imap = ImapIdleConnection(ImapClient(), config, "INBOX", {}, {}).also { it.close() }
        val lines = mutableListOf<String>()
        WakeTick(
            CoroutineScope(Dispatchers.Unconfined),
            generationNow = { 1 },
            setAlarm = {},
            cancelAlarm = {},
            stayAwake = {},
            letSleep = {},
            networkUp = { true },
            connections = { mapOf("a" to imap) },
            isParked = { false },
            log = { lines += it },
        ).ring()
        assertEquals(
            listOf(
                "Push wake: asked 1 IMAP watch(es) to end their cycle, " +
                    "0 answered, 0 busy, 0 opening, 1 dropped, 0 reconnecting",
            ),
            lines,
        )
    }

    @Test fun `a request that throws counts as dropped, and the alarm, the others and the line survive it`() = runTest {
        val phone = Phone(this, imapLogins = setOf("a"))
        phone.connections["a"] = Watch { phone.events += "throw"; error("no socket") }
        phone.folders += phone.ask("Lists", ANSWERED)
        phone.events.clear()
        phone.ring()
        assertEquals(listOf("stay awake", "set", "throw", "ask Lists", "log"), phone.events)
        assertEquals(
            listOf(
                "Push wake: asked 2 IMAP watch(es) to end their cycle, " +
                    "1 answered, 0 busy, 0 opening, 1 dropped, 0 reconnecting",
            ),
            phone.lines,
        )
    }

    @Test fun `the phone may sleep at once only when every watch answered`() = runTest {
        assertTrue("every watch answered and the phone was kept awake", letsSleep(this, ANSWERED, ANSWERED))
        listOf(DROPPED, OPENING, BUSY).forEach {
            assertFalse("the phone was let asleep with a watch $it", letsSleep(this, ANSWERED, it))
            assertFalse("the phone was let asleep with a watch $it", letsSleep(this, it, ANSWERED))
        }
    }

    @Test fun `an IMAP login with no handle keeps the phone awake, a parked one or a JMAP one does not`() = runTest {
        val waiting = Phone(this, imapLogins = setOf("a", "b"))
        waiting.connections["a"] = waiting.watch("a", ANSWERED)
        waiting.ring()
        assertFalse("the phone was let asleep with a login waiting to redial", "let sleep" in waiting.events)
        assertEquals(listOf(PushReconnect.wakeLine(listOf(ANSWERED), reconnecting = 1)), waiting.lines)

        val parked = Phone(this, imapLogins = setOf("a", "b"))
        parked.connections["a"] = parked.watch("a", ANSWERED)
        parked.parked += "b"
        parked.ring()
        assertTrue("a parked login held the phone awake", "let sleep" in parked.events)
        assertEquals(listOf(PushReconnect.wakeLine(listOf(ANSWERED), reconnecting = 0)), parked.lines)

        val watched = listOf(account("a", MailProtocol.IMAP), account("jmap", MailProtocol.JMAP))
        val jmap = Phone(this, imapLogins = imapLogins(watched) { it })
        jmap.connections["a"] = jmap.watch("a", ANSWERED)
        jmap.ring()
        assertTrue("a JMAP login without a connection held the phone awake", "let sleep" in jmap.events)
    }

    @Test fun `the IMAP logins are the keys of the connections, not the accounts`() {
        val watched = listOf(
            account("own", MailProtocol.IMAP),
            account("sub", MailProtocol.IMAP),
            account("jmap", MailProtocol.JMAP),
            account("unknown", MailProtocol.IMAP),
        )
        val logins = mapOf("own" to "own", "sub" to "own", "jmap" to "jmap")
        assertEquals(setOf("own", "unknown"), imapLogins(watched) { logins[it] })
        assertEquals(emptySet<String>(), imapLogins(watched.filter { it.id == "jmap" }) { logins[it] })
    }

    @Test fun `with no network nothing keeps the phone awake, whatever the watches say`() = runTest {
        val phone = Phone(this, imapLogins = setOf("a", "b"))
        phone.network = false
        phone.connections["a"] = phone.watch("a", DROPPED)
        phone.events.clear()
        phone.ring()
        assertEquals(
            "let asleep once the requests are over, their bound stopping with the processor",
            listOf("stay awake", "set", "ask a", "log", "let sleep"),
            phone.events,
        )
    }

    @Test fun `a ring that finds nothing to ask or wait for lets the phone sleep and rings no more`() = runTest {
        val phone = Phone(this, imapLogins = emptySet())
        phone.events.clear()
        phone.ring()
        assertEquals(listOf("stay awake", "log", "let sleep"), phone.events)
        assertEquals(listOf(PushReconnect.wakeLine(emptyList(), 0)), phone.lines)
    }

    @Test fun `the alarm follows whether the arm watches an IMAP login`() = runTest {
        val phone = Phone(this, imapLogins = setOf("a"))
        assertEquals(listOf("set"), phone.events)
        phone.generation = 2
        phone.tick.arm(2, emptySet())
        assertEquals("the alarm outlived the last IMAP watch", listOf("set", "cancel"), phone.events)
    }

    @Test fun `a retired arm undoes nothing of the current one`() = runTest {
        val phone = Phone(this, imapLogins = setOf("a"))
        phone.generation = 2
        phone.tick.arm(1, emptySet())
        assertEquals("a retired arm withdrew the alarm", listOf("set"), phone.events)
        phone.tick.arm(2, emptySet())
        phone.tick.arm(1, setOf("a"))
        assertEquals("a retired arm brought the alarm back", listOf("set", "cancel"), phone.events)
    }

    @Test fun `nothing sets the alarm once the service has ended`() = runTest {
        val phone = Phone(this, imapLogins = setOf("a"))
        phone.tick.ring()
        phone.tick.end()
        runCurrent()
        phone.tick.arm(1, setOf("a"))
        assertEquals(listOf("set", "stay awake", "cancel", "log", "let sleep"), phone.events)
    }

    @Test fun `a ring setting the alarm while the service ends leaves none`() {
        assertEquals("cancel", lastAlarmMoveWhenWithdrawnDuring { it.ring() })
        assertEquals(
            "the arm that finds no IMAP login withdraws it as the end does",
            "cancel",
            lastAlarmMoveWhenWithdrawnDuring(withdraw = { it.arm(1, emptySet()) }) { it.ring() },
        )
    }

    @Test fun `an arm setting the alarm while the service ends leaves none`() {
        assertEquals("cancel", lastAlarmMoveWhenWithdrawnDuring { it.arm(1, setOf("a")) })
    }

    @Test fun `the line counts each answer in its place`() {
        assertEquals(
            "Push wake: asked 15 IMAP watch(es) to end their cycle, " +
                "1 answered, 2 busy, 4 opening, 8 dropped, 16 reconnecting",
            PushReconnect.wakeLine(
                List(1) { ANSWERED } + List(2) { BUSY } + List(4) { OPENING } + List(8) { DROPPED },
                reconnecting = 16,
            ),
        )
    }

    /**
     * Runs [withdraw] from another thread while [move] is setting the alarm, and gives that thread time to
     * overtake it: only a lock held across the decision and the alarm keeps the withdrawal last.
     */
    private fun lastAlarmMoveWhenWithdrawnDuring(
        withdraw: (WakeTick) -> Unit = { it.end() },
        move: (WakeTick) -> Unit,
    ): String? {
        val moves = Collections.synchronizedList(mutableListOf<String>())
        val ending = AtomicReference<Thread?>(null)
        val armed = AtomicBoolean(false)
        lateinit var tick: WakeTick
        runBlocking(Dispatchers.IO) {
            tick = WakeTick(
                this,
                generationNow = { 1 },
                setAlarm = {
                    if (armed.get()) ending.set(thread { withdraw(tick) }.also { it.join(300) })
                    moves += "set"
                },
                cancelAlarm = { moves += "cancel" },
                stayAwake = {},
                letSleep = {},
                networkUp = { true },
                connections = { emptyMap() },
                isParked = { false },
                    log = {},
            )
            tick.arm(1, setOf("a"))
            armed.set(true)
            move(tick)
        }
        ending.get()?.join(10_000)
        return moves.lastOrNull()
    }

    private fun letsSleep(scope: TestScope, inbox: CycleEnd, folder: CycleEnd): Boolean {
        val phone = Phone(scope, imapLogins = setOf("a"))
        phone.connections["a"] = phone.watch("a", inbox)
        phone.folders += phone.ask("Lists", folder)
        phone.tick.ring()
        scope.testScheduler.runCurrent()
        assertEquals("the ring asked nothing", listOf("a", "Lists"), phone.asked)
        return "let sleep" in phone.events
    }

    private fun account(id: String, protocol: MailProtocol) =
        AccountCredentials(server = "s", username = id, password = "p", id = id, protocol = protocol)

    private class Watch(val end: () -> CycleEnd) : Closeable {
        override fun close() = Unit
    }

    private class JmapHandle : Closeable {
        var closed = false
        override fun close() { closed = true }
    }

    /** A phone already armed at generation 1 on [imapLogins], and everything the tick did to it, in order. */
    private class Phone(private val scope: CoroutineScope, imapLogins: Set<String>) {
        var generation = 1
        var network = true
        val connections = LinkedHashMap<String, Closeable>()
        val folders = mutableListOf<() -> CycleEnd>()
        val parked = mutableSetOf<String>()
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val lines: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val asked: List<String> get() = events.filter { it.startsWith("ask ") }.map { it.removePrefix("ask ") }

        val tick = WakeTick(
            scope,
            generationNow = { generation },
            setAlarm = { events += "set" },
            cancelAlarm = { events += "cancel" },
            stayAwake = { events += "stay awake" },
            letSleep = { events += "let sleep" },
            networkUp = { network },
            connections = { connections + folders.mapIndexed { at, end -> ('e' + at).toString() to Watch(end) } },
            isParked = { it in parked },
            log = { events += "log"; lines += it },
            endOf = { (it as? Watch)?.end },
        ).also { it.arm(1, imapLogins) }

        fun ask(name: String, end: CycleEnd): () -> CycleEnd = { events += "ask $name"; end }

        fun watch(name: String, end: CycleEnd): Closeable = Watch(ask(name, end))

        fun ring() {
            tick.ring()
            (scope as TestScope).testScheduler.runCurrent()
        }
    }
}
