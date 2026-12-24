package app.gridlink.core.dav

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Open-Xchange (`dav.mailbox.org`) CalDAV quirks:
 * 1. Multiple `<D:href>` elements inside `<C:calendar-home-set>` (personal + shared/subscribed).
 * 2. Subscribed webcal feeds advertising `<CS:subscribed/>` without `<C:calendar/>`.
 * 3. Virtual `Birthdays` / subscribed feeds answering an initial `sync-collection` REPORT with
 *    `207 Multi-Status` and 0 items (instead of 400/405/501), or omitting `<C:calendar-data>`
 *    in `calendar-multiget`.
 */
class DavClientMailboxOrgTest {
    private lateinit var server: MockWebServer
    private val client = DavClient()
    private val credentials = DavCredentials("alex@mailbox.org", "secret")
    private var routes: (RecordedRequest) -> MockResponse = { MockResponse().setResponseCode(HTTP_NOT_FOUND) }

    @Before fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = routes(request)
        }
        server.start()
    }

    @After fun tearDown() {
        server.shutdown()
    }

    private fun multiStatus(body: String): MockResponse = MockResponse()
        .setResponseCode(HTTP_MULTI_STATUS)
        .setHeader("Content-Type", "application/xml; charset=utf-8")
        .setBody(body)

    @Test
    fun `discover collects calendars across all calendar-home-set hrefs, deduplicated and including cs subscribed`() =
        runBlocking {
            routes = { request ->
                when (request.path) {
                    "/.well-known/caldav" -> wellKnownPrincipalResponse()
                    "/caldav/principals/alex/" ->
                        if ("calendar-home-set" in request.body.readUtf8()) {
                            multiHomeSetResponse()
                        } else {
                            MockResponse().setResponseCode(HTTP_NOT_FOUND)
                        }
                    "/caldav/home/personal/" -> personalHomeListingResponse()
                    "/caldav/home/subscriptions/" -> subscriptionsHomeListingResponse()
                    else -> MockResponse().setResponseCode(HTTP_NOT_FOUND)
                }
            }

            val found = client.discover(server.url("/").toString(), credentials, DavKind.CALENDAR)

            assertEquals(
                listOf("Calendar", "Birthdays", "German Holidays"),
                found.map { it.displayName },
            )
            assertEquals(
                listOf(
                    server.url("/caldav/25/").toString(),
                    server.url("/caldav/birthdays/").toString(),
                    server.url("/caldav/webcal-holidays/").toString(),
                ),
                found.map { it.url },
            )
        }

    @Test
    fun `empty 207 initial sync-collection falls back to readByDiff and hydrates null multiget bodies`() =
        runBlocking {
            val birthdayIcs = buildString {
                append("BEGIN:VCALENDAR\r\nVERSION:2.0\r\n")
                append("BEGIN:VEVENT\r\nUID:bday-clara\r\nSUMMARY:Clara Birthday\r\n")
                append("DTSTART;VALUE=DATE:19700412\r\nRRULE:FREQ=YEARLY\r\nEND:VEVENT\r\n")
                append("END:VCALENDAR\r\n")
            }
            routes = { request ->
                val body = request.body.readUtf8()
                when {
                    request.method == "REPORT" && "sync-collection" in body -> emptyVirtualSyncResponse()
                    request.method == "PROPFIND" && request.path == "/caldav/birthdays/" -> birthdaysListingResponse()
                    request.method == "REPORT" && "calendar-multiget" in body -> nullDataMultigetResponse()
                    request.method == "GET" && request.path == "/caldav/birthdays/clara.ics" ->
                        MockResponse().setResponseCode(HTTP_OK)
                            .setHeader("ETag", "\"v1\"")
                            .setBody(birthdayIcs)
                    else -> MockResponse().setResponseCode(HTTP_NOT_FOUND)
                }
            }

            val result = client.sync(
                collectionUrl = server.url("/caldav/birthdays/").toString(),
                credentials = credentials,
                kind = DavKind.CALENDAR,
                token = null,
            )

            assertNull("virtual collection fallback must not store the bogus sync-token", result.token)
            assertEquals(listOf("/caldav/birthdays/clara.ics"), result.changed.map { it.href })
            assertEquals("v1", result.changed.single().etag)
            assertTrue(result.changed.single().data.orEmpty().contains("SUMMARY:Clara Birthday"))
        }

    private fun wellKnownPrincipalResponse(): MockResponse = multiStatus(
        """
        <?xml version="1.0" encoding="utf-8"?>
        <D:multistatus xmlns:D="DAV:">
          <D:response>
            <D:href>/.well-known/caldav</D:href>
            <D:propstat><D:prop>
              <D:current-user-principal>
                <D:href>/caldav/principals/alex/</D:href>
              </D:current-user-principal>
            </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
          </D:response>
        </D:multistatus>
        """.trimIndent(),
    )

    private fun multiHomeSetResponse(): MockResponse = multiStatus(
        """
        <?xml version="1.0" encoding="utf-8"?>
        <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
          <D:response>
            <D:href>/caldav/principals/alex/</D:href>
            <D:propstat><D:prop>
              <C:calendar-home-set>
                <D:href>/caldav/home/personal/</D:href>
                <D:href>/caldav/home/subscriptions/</D:href>
              </C:calendar-home-set>
            </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
          </D:response>
        </D:multistatus>
        """.trimIndent(),
    )

    private fun personalHomeListingResponse(): MockResponse = multiStatus(
        """
        <?xml version="1.0" encoding="utf-8"?>
        <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
          <D:response>
            <D:href>/caldav/home/personal/</D:href>
            <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop>
            <D:status>HTTP/1.1 200 OK</D:status></D:propstat>
          </D:response>
          <D:response>
            <D:href>/caldav/25/</D:href>
            <D:propstat><D:prop>
              <D:displayname>Calendar</D:displayname>
              <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
            </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
          </D:response>
          <D:response>
            <D:href>/caldav/birthdays/</D:href>
            <D:propstat><D:prop>
              <D:displayname>Birthdays</D:displayname>
              <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
            </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
          </D:response>
        </D:multistatus>
        """.trimIndent(),
    )

    private fun subscriptionsHomeListingResponse(): MockResponse = multiStatus(
        """
        <?xml version="1.0" encoding="utf-8"?>
        <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav"
                       xmlns:CS="http://calendarserver.org/ns/">
          <D:response>
            <D:href>/caldav/home/subscriptions/</D:href>
            <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop>
            <D:status>HTTP/1.1 200 OK</D:status></D:propstat>
          </D:response>
          <D:response>
            <D:href>/caldav/25</D:href>
            <D:propstat><D:prop>
              <D:displayname>Calendar Duplicate</D:displayname>
              <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
            </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
          </D:response>
          <D:response>
            <D:href>/caldav/webcal-holidays/</D:href>
            <D:propstat><D:prop>
              <D:displayname>German Holidays</D:displayname>
              <D:resourcetype><D:collection/><CS:subscribed/></D:resourcetype>
            </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
          </D:response>
        </D:multistatus>
        """.trimIndent(),
    )

    private fun emptyVirtualSyncResponse(): MockResponse = multiStatus(
        """
        <?xml version="1.0" encoding="utf-8"?>
        <D:multistatus xmlns:D="DAV:">
          <D:response>
            <D:href>/caldav/birthdays/</D:href>
            <D:status>HTTP/1.1 200 OK</D:status>
          </D:response>
          <D:sync-token>http://open-xchange.com/sync/empty-virtual</D:sync-token>
        </D:multistatus>
        """.trimIndent(),
    )

    private fun birthdaysListingResponse(): MockResponse = multiStatus(
        """
        <?xml version="1.0" encoding="utf-8"?>
        <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
          <D:response>
            <D:href>/caldav/birthdays/</D:href>
            <D:propstat><D:prop>
              <D:resourcetype><D:collection/><C:calendar/></D:resourcetype>
            </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
          </D:response>
          <D:response>
            <D:href>/caldav/birthdays/clara.ics</D:href>
            <D:propstat><D:prop/></D:propstat>
          </D:response>
        </D:multistatus>
        """.trimIndent(),
    )

    private fun nullDataMultigetResponse(): MockResponse = multiStatus(
        """
        <?xml version="1.0" encoding="utf-8"?>
        <D:multistatus xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:caldav">
          <D:response>
            <D:href>/caldav/birthdays/clara.ics</D:href>
            <D:propstat><D:prop><D:getetag>"v1"</D:getetag></D:prop>
            <D:status>HTTP/1.1 200 OK</D:status></D:propstat>
            <D:propstat><D:prop><C:calendar-data/></D:prop>
            <D:status>HTTP/1.1 404 Not Found</D:status></D:propstat>
          </D:response>
        </D:multistatus>
        """.trimIndent(),
    )

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_MULTI_STATUS = 207
        const val HTTP_NOT_FOUND = 404
    }
}
