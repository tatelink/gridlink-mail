package app.gridlink.core.jmap

import app.gridlink.core.jmap.model.JmapSession
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

/** The push service tells a session with no push endpoint apart by the exception's type (#327). */
class EventSourceNotAdvertisedTest {
    private lateinit var server: MockWebServer
    private val client = JmapClient()

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After fun tearDown() {
        runCatching { server.shutdown() }
    }

    @Test fun `a session with no eventSourceUrl throws the dedicated type and sends nothing`() {
        val session = JmapSession(apiUrl = server.url("/jmap/api/").toString(), eventSourceUrl = null)

        val failure = assertThrows(EventSourceNotAdvertisedException::class.java) {
            client.openEventSource(session, BearerAuth("token"), onStateChange = {}, onClosed = {})
        }

        assertEquals("Server does not advertise an eventSourceUrl", failure.message)
        assertEquals(0, server.requestCount)
    }
}
