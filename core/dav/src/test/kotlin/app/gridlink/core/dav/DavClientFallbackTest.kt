package app.gridlink.core.dav

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

/**
 * Discovery on a server with no `/.well-known` (GitHub #50): the root is asked next, and a path the
 * user typed is asked before either.
 */
class DavClientFallbackTest {
    private lateinit var server: MockWebServer
    private val client = DavClient()
    private val credentials = DavCredentials("ada@example.org", "secret")
    private val asked = mutableListOf<String>()
    private var answers: Map<String, MockResponse> = emptyMap()

    @Before fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                synchronized(asked) { asked += path }
                return answers[path] ?: MockResponse().setResponseCode(404)
            }
        }
        server.start()
    }

    @After fun tearDown() = server.shutdown()

    private fun discover(path: String, kind: DavKind) = runBlocking {
        client.discover(server.url(path).toString(), credentials, kind)
    }

    private fun home(at: String, kind: DavKind): MockResponse {
        val (ns, name) = when (kind) {
            DavKind.CALENDAR -> "urn:ietf:params:xml:ns:caldav" to "calendar-home-set"
            DavKind.ADDRESS_BOOK -> "urn:ietf:params:xml:ns:carddav" to "addressbook-home-set"
        }
        return xml("<D:href>$at</D:href>", "<X:$name xmlns:X=\"$ns\"><D:href>/home/</D:href></X:$name>")
    }

    private fun listing(kind: DavKind): MockResponse {
        val type = when (kind) {
            DavKind.CALENDAR -> "<X:calendar xmlns:X=\"urn:ietf:params:xml:ns:caldav\"/>"
            DavKind.ADDRESS_BOOK -> "<X:addressbook xmlns:X=\"urn:ietf:params:xml:ns:carddav\"/>"
        }
        return xml("<D:href>/home/one/</D:href>", "<D:resourcetype><D:collection/>$type</D:resourcetype>")
    }

    private fun xml(href: String, prop: String) = MockResponse().setResponseCode(207)
        .setHeader("Content-Type", "application/xml; charset=utf-8")
        .setBody(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\"><D:response>$href" +
                "<D:propstat><D:prop>$prop</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>" +
                "</D:response></D:multistatus>",
        )

    @Test fun `no well-known path falls back to the root, for both kinds`() {
        for (kind in DavKind.entries) {
            asked.clear()
            answers = mapOf("/" to home("/", kind), "/home/" to listing(kind))
            assertEquals(listOf(server.url("/home/one/").toString()), discover("/", kind).map { it.url })
            assertEquals(listOf("/${kind.wellKnown.trimStart('/')}", "/", "/home/"), asked)
        }
    }

    @Test fun `a path the user typed is asked first`() {
        val kind = DavKind.ADDRESS_BOOK
        answers = mapOf("/remote/dav/" to home("/remote/dav/", kind), "/home/" to listing(kind))
        assertEquals(1, discover("/remote/dav", kind).size)
        assertEquals(listOf("/remote/dav/", "/home/"), asked)
    }

    @Test fun `a typed path that is not DAV still reaches the well-known one`() {
        val kind = DavKind.ADDRESS_BOOK
        val page = MockResponse().setResponseCode(200).setBody("<!DOCTYPE html><html><body>Sign in<br></html>")
        answers = mapOf(
            "/webmail/" to page,
            "/.well-known/carddav" to home("/.well-known/carddav", kind),
            "/home/" to listing(kind),
        )
        assertEquals(1, discover("/webmail/", kind).size)
        assertEquals(listOf("/webmail/", "/.well-known/carddav", "/home/"), asked)
    }

    @Test fun `a refused password is asked once and not tried elsewhere`() {
        answers = mapOf("/.well-known/caldav" to MockResponse().setResponseCode(401))
        val e = assertThrows(DavException::class.java) { discover("/", DavKind.CALENDAR) }
        assertEquals(401, e.code)
        assertEquals(listOf("/.well-known/caldav"), asked)
    }

    @Test fun `when nothing answers the first failure is the one reported`() {
        answers = mapOf("/" to MockResponse().setResponseCode(405))
        val e = assertThrows(DavException::class.java) { discover("/", DavKind.CALENDAR) }
        assertEquals(404, e.code)
    }
}
