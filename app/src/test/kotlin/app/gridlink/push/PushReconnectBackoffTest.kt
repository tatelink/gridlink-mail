@file:Suppress("Wrapping", "PropertyWrapping", "MaxLineLength", "Indentation") // As upstream Sterna wrote it.

package app.gridlink.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.File

/**
 * A login that keeps failing waits longer before each retry, from 5 s up to 5 min, and starts over
 * once a handle has been held 45 s: nothing tells the service that a connection came up, so the time
 * a handle was held is the only sign that one lived. The decisions and the reset are executed; their
 * wiring in [PushService] is pinned here and in `PushWatchTest` and `PushParkingTest`. Not covered:
 * the `delay` itself, and that a connection held 45 s had really come up.
 */
class PushReconnectBackoffTest {

    @Test fun `the wait doubles from 5 s at each failure in a row`() {
        assertEquals(
            listOf(5_000L, 10_000L, 20_000L, 40_000L, 80_000L, 160_000L),
            (1..6).map { PushReconnect.reconnectDelayMillis(it) },
        )
    }

    @Test fun `the wait stops at 5 min`() {
        listOf(7, 8, 64, 65, 1_000, Int.MAX_VALUE).forEach {
            assertEquals("failure $it", 300_000L, PushReconnect.reconnectDelayMillis(it))
        }
    }

    @Test fun `no failure counted waits 5 s`() {
        listOf(0, -1, Int.MIN_VALUE).forEach {
            assertEquals("failure $it", 5_000L, PushReconnect.reconnectDelayMillis(it))
        }
    }

    @Test fun `a failure with no handle adds one`() {
        assertEquals(1, PushReconnect.nextFailureCount(previous = 0, heldMillis = null))
        assertEquals(4, PushReconnect.nextFailureCount(previous = 3, heldMillis = null))
    }

    @Test fun `a handle closed before 45 s adds one`() {
        assertEquals(4, PushReconnect.nextFailureCount(previous = 3, heldMillis = 0L))
        assertEquals(4, PushReconnect.nextFailureCount(previous = 3, heldMillis = 44_999L))
    }

    @Test fun `a handle held 45 s starts the series again`() {
        assertEquals(1, PushReconnect.nextFailureCount(previous = 3, heldMillis = 45_000L))
        assertEquals(1, PushReconnect.nextFailureCount(previous = 200, heldMillis = 3_600_000L))
    }

    @Test fun `the count neither overflows nor starts below one`() {
        assertEquals(Int.MAX_VALUE, PushReconnect.nextFailureCount(previous = Int.MAX_VALUE, heldMillis = null))
        assertEquals(1, PushReconnect.nextFailureCount(previous = Int.MIN_VALUE, heldMillis = null))
    }

    private class Handle : Closeable {
        override fun close() = Unit
    }

    @Test fun `the next arm forgets every login's failures`() {
        val connections = mutableMapOf("held-login" to Handle())
        val carriedBy = mutableMapOf("a" to "held-login", "b" to "waiting-login")
        val parked = mutableMapOf("parked-login" to 2)
        val failures = mutableMapOf("waiting-login" to 5, "other-login" to 1)

        resetArmState(connections, carriedBy, parked, failures)

        assertEquals(emptyMap<String, Int>(), failures)
        assertEquals(emptyMap<String, Int>(), parked)
    }

    /** Reads a state built here: that the service really leaves no handle is the pins' job. */
    @Test fun `a login with no handle and no parking reads as neither, and keeps the service`() {
        val carriedBy = mapOf("a" to "waiting-login", "b" to "parked-login")
        val parked = mapOf("parked-login" to 1)
        assertFalse(isCarriedByOpenConnection("a", carriedBy, openConnections = emptySet()))
        assertFalse(isCarriedByParkedLogin("a", carriedBy, parked))
        assertFalse(allLoginsParked(carriedBy, parked))
        assertTrue(shouldPollInbox(pushConnected = false, linked = false))
    }

    @Test fun `the wait line names the login, the wait in seconds and the failure's rank`() {
        assertEquals(
            "Push for login acc-1 failed 3 time(s) in a row, next attempt in 20 s",
            PushReconnect.reconnectScheduledLine("acc-1", delayMillis = 20_000L, failures = 3),
        )
    }

    @Test fun `a retired generation counts nothing, even into a count the next arm just cleared`() {
        val cleared = mutableMapOf<String, Int>()
        assertEquals(null, countFailureIfCurrent(cleared, "login", heldMillis = null, gen = 4, current = 5))
        assertEquals(emptyMap<String, Int>(), cleared)
        val counting = mutableMapOf("login" to 3)
        assertEquals(null, countFailureIfCurrent(counting, "login", heldMillis = null, gen = 4, current = 5))
        assertEquals(mapOf("login" to 3), counting)
    }

    @Test fun `the current generation counts the failure into the login's entry`() {
        val failures = mutableMapOf("other-login" to 6)
        assertEquals(1, countFailureIfCurrent(failures, "login", heldMillis = null, gen = 5, current = 5))
        assertEquals(2, countFailureIfCurrent(failures, "login", heldMillis = 10_000L, gen = 5, current = 5))
        assertEquals(mapOf("other-login" to 6, "login" to 2), failures)
        assertEquals(1, countFailureIfCurrent(failures, "login", heldMillis = 45_000L, gen = 5, current = 5))
        assertEquals(mapOf("other-login" to 6, "login" to 1), failures)
    }

    @Test fun `the failures are written in four places and nowhere else`() {
        assertEquals(
            "a write to the failures added anywhere else, a remove once the handle is opened for one, " +
                "puts every JMAP login back on the 5 s retry, its handle being returned before the server answers",
            listOf(
                "private val failures = ConcurrentHashMap<String, Int>()",
                "resetArmState(connections, carriedBy, parked, failures)",
                "val failed = countFailureIfCurrent(failures, loginId, heldMillis, gen, generation) ?: return",
                "resetArmState(connections, carriedBy, parked, failures)",
                "failures: MutableMap<String, Int>,",
                "failures.clear()",
                "failures: MutableMap<String, Int>,",
                "return failures.compute(loginId) { _, previous -> PushReconnect.nextFailureCount(previous ?: 0, heldMillis) } ?: 1",
            ),
            pushServiceCode().filter { Regex("\\bfailures\\b").containsMatchIn(it) },
        )
    }

    @Test fun `the held time is read on the monotonic clock, and nowhere else`() {
        val source = pushServiceCode()
        assertEquals(
            listOf("private val clock: () -> Long = SystemClock::elapsedRealtime"),
            source.filter { "elapsedRealtime" in it || "currentTimeMillis" in it || "nanoTime" in it },
        )
        assertEquals(
            listOf(
                "val held = heldSince.get()?.let { clock() - it }",
                "heldSince.set(clock())",
            ),
            source.filter { "clock()" in it },
        )
    }

    private fun pushServiceCode(): List<String> =
        File(repoRoot, "app/src/main/kotlin/app/gridlink/push/PushService.kt").readLines().map { it.trim() }
            .filterNot { it.isEmpty() || it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }

    private companion object {
        val repoRoot: File by lazy {
            generateSequence(File("").absoluteFile) { it.parentFile }
                .firstOrNull { File(it, "app/src/main/res/values/strings.xml").isFile }
                ?: error("cannot locate the checkout from ${File("").absolutePath}")
        }
    }
}
