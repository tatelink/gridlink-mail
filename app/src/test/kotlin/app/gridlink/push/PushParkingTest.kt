package app.gridlink.push

import app.gridlink.core.jmap.EventSourceNotAdvertisedException
import app.gridlink.core.jmap.JmapException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * GitHub #51: a login whose session advertises no `eventSourceUrl` is parked for the generation
 * instead of being retried every five seconds.
 */
class PushParkingTest {

    /** "sub" is reached through login "login", which is parked; "other" belongs to a login that is not. */
    private val grouped = mapOf("login" to "login", "sub" to "login", "other" to "other-login")

    private class Handle : Closeable {
        var closed = false
        override fun close() { closed = true }
    }

    @Test fun `a session with no push endpoint is not retried`() {
        assertFalse(PushController.isWatchFailureRetryable(EventSourceNotAdvertisedException()))
    }

    @Test fun `every other failure is retried`() {
        val retried = listOf(
            IOException("socket closed"),
            JmapException("unavailable", httpCode = 503),
            JmapException("unauthorized", httpCode = 401),
            JmapException("no status"),
            RuntimeException("anything"),
            UnknownHostException("offline"),
            JmapException("timed out", cause = SocketTimeoutException()),
        )
        retried.forEach {
            assertTrue("expected a retry for $it", PushController.isWatchFailureRetryable(it))
        }
    }

    @Test fun `a sub-account is not parked under its own id`() {
        assertFalse(isCarriedByParkedLogin("sub", grouped, parked = mapOf("sub" to 1)))
    }

    @Test fun `the next arm forgets the parked logins with the connections and the grouping`() {
        val handle = Handle()
        val connections = mutableMapOf("other-login" to handle)
        val carriedBy = grouped.toMutableMap()
        val parked = mutableMapOf("login" to 1)
        assertTrue(isCarriedByParkedLogin("sub", carriedBy, parked))

        resetArmState(connections, carriedBy, parked, mutableMapOf())

        assertEquals(emptyMap<String, Int>(), parked)
        assertEquals(emptyMap<String, Handle>(), connections)
        assertEquals(emptyMap<String, String>(), carriedBy)
        assertTrue("the open handle was not closed", handle.closed)
        assertFalse(isCarriedByParkedLogin("sub", carriedBy, parked))
    }

    @Test fun `a retired generation leaves the current generation's parking of the same login in place`() {
        val parked = mutableMapOf("login" to 5)
        assertTrue(unparkIfRetired(parked, "login", gen = 4, current = 5))
        assertEquals(mapOf("login" to 5), parked)
    }

    @Test fun `a retired generation takes its own parking back out`() {
        val parked = mutableMapOf("login" to 4, "other-login" to 4)
        assertTrue(unparkIfRetired(parked, "login", gen = 4, current = 5))
        assertEquals(mapOf("other-login" to 4), parked)
    }

    @Test fun `the current generation keeps its parking and says so`() {
        val parked = mutableMapOf("login" to 5)
        assertFalse(unparkIfRetired(parked, "login", gen = 5, current = 5))
        assertEquals(mapOf("login" to 5), parked)
    }

    @Test fun `every login parked stops the service`() {
        assertTrue(allLoginsParked(grouped, parked = mapOf("login" to 1, "other-login" to 1)))
    }

    @Test fun `a parked login beside a held one keeps the service`() {
        assertFalse(allLoginsParked(grouped, parked = mapOf("login" to 1)))
    }

    /** "other-login" is retrying or not tried yet: it has no handle and is not parked, which is the same here. */
    @Test fun `a parked login beside one that is retrying keeps the service`() {
        val carriedBy = mapOf("login" to "login", "sub" to "login", "retrying" to "retrying-login")
        assertFalse(allLoginsParked(carriedBy, parked = mapOf("login" to 1)))
    }

    @Test fun `an arm that groups nothing is not all parked`() {
        assertFalse(allLoginsParked(emptyMap(), parked = emptyMap()))
        assertFalse(allLoginsParked(emptyMap(), parked = mapOf("login" to 1)))
    }

    @Test fun `every account of a parked login reads as parked and none of them as connected`() {
        val parked = mapOf("login" to 1)
        assertTrue(isCarriedByParkedLogin("login", grouped, parked))
        assertTrue(isCarriedByParkedLogin("sub", grouped, parked))
        assertFalse(isCarriedByParkedLogin("other", grouped, parked))
        assertFalse(isCarriedByOpenConnection("login", grouped, openConnections = emptySet()))
    }
}
