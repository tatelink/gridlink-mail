package app.gridlink.core.data.mail

import app.gridlink.core.data.account.AccountCredentials
import app.gridlink.core.data.account.ConnectionSecurity
import app.gridlink.core.data.account.MailEndpoint
import app.gridlink.core.data.account.MailProtocol
import app.gridlink.core.imap.ImapClient
import app.gridlink.core.imap.ImapSearchCriteria
import app.gridlink.core.imap.SmtpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Progressive whole-account IMAP search across many subfolders, on a dedicated short-lived
 * connection that does not block behind an in-flight background folder sync.
 */
class ImapProgressiveSearchTest {

    @Test
    fun `progressive search emits cumulative sorted partial results after each matching folder`() = runBlocking {
        MultiConnectionImap { _, tag, line, state ->
            when {
                line.startsWith("SELECT") -> {
                    state.selected = line.removePrefix("SELECT ").trim('"')
                    selectOk(tag)
                }
                line.startsWith("UID SEARCH") -> when (state.selected) {
                    "INBOX" -> "* SEARCH $OLDER_UID\r\n$tag OK search done\r\n"
                    "EmptySubfolder" -> "* SEARCH\r\n$tag OK search done\r\n"
                    "Projects/2026" -> "* SEARCH $NEWER_UID\r\n$tag OK search done\r\n"
                    else -> "* SEARCH\r\n$tag OK search done\r\n"
                }
                line.startsWith("UID FETCH $OLDER_UID") ->
                    fetchHit(tag, OLDER_UID, "Mon, 15 Jun 2026 10:00:00 +0000", "Older inbox match")
                line.startsWith("UID FETCH $NEWER_UID") ->
                    fetchHit(tag, NEWER_UID, "Wed, 17 Jun 2026 16:00:00 +0000", "Newer project match")
                else -> "$tag OK done\r\n"
            }
        }.use { server ->
            val emissions = mutableListOf<List<String>>()
            val hits = runProgressiveImapSearch(
                imap = newService(),
                credentials = server.credentials,
                folders = listOf("INBOX", "EmptySubfolder", "Projects/2026", "TrailingEmpty"),
                criteria = ImapSearchCriteria(text = "match"),
                requireAttachment = false,
                limit = SEARCH_LIMIT,
                onProgress = { partial ->
                    assertFalse("partial emissions must remain incomplete", partial.complete)
                    emissions += partial.emails.map { it.subject.orEmpty() }
                },
            )

            // Only the 2 folders with matches emit; the 2 empty subfolders produce no redundant emissions,
            // and the 2nd emission sorts the newer Projects/2026 hit ahead of the older INBOX hit.
            assertEquals(
                listOf(
                    listOf("Older inbox match"),
                    listOf("Newer project match", "Older inbox match"),
                ),
                emissions,
            )
            assertTrue(hits.complete)
            assertEquals(
                listOf("Newer project match", "Older inbox match"),
                hits.messages.map { it.subject },
            )
        }
    }

    @Test
    fun `search opens its own connection instead of blocking behind an active folder sync`() = runBlocking {
        val syncEnteredList = CompletableDeferred<Unit>()
        val releaseSync = CountDownLatch(1)
        MultiConnectionImap { connIndex, tag, line, state ->
            when {
                // Connection 1 is a background folder sync stalled inside LIST while holding pool mutex.
                connIndex == 1 && line.startsWith("LIST") -> {
                    syncEnteredList.complete(Unit)
                    releaseSync.await(SYNC_HOLD_SECONDS, TimeUnit.SECONDS)
                    "* LIST (\\HasNoChildren) \"/\" \"INBOX\"\r\n$tag OK list done\r\n"
                }
                line.startsWith("SELECT") -> {
                    state.selected = line.removePrefix("SELECT ").trim('"')
                    selectOk(tag)
                }
                line.startsWith("UID SEARCH") -> "* SEARCH $NEWER_UID\r\n$tag OK search done\r\n"
                line.startsWith("UID FETCH") ->
                    fetchHit(tag, NEWER_UID, "Wed, 17 Jun 2026 16:00:00 +0000", "Unblocked subfolder hit")
                else -> "$tag OK done\r\n"
            }
        }.use { server ->
            val service = newService()
            val syncJob = async {
                service.loadFolder(server.credentials, requestedMailboxId = "INBOX", limit = SEARCH_LIMIT)
            }
            try {
                syncEnteredList.await()
                val searchHits = withTimeout(SEARCH_TIMEOUT_MS) {
                    service.search(
                        credentials = server.credentials,
                        mailboxIds = listOf("Subfolder/Deep"),
                        criteria = ImapSearchCriteria(text = "hit"),
                        requireAttachment = false,
                        limit = SEARCH_LIMIT,
                    )
                }
                assertEquals(listOf("Unblocked subfolder hit"), searchHits.messages.map { it.subject })
                assertTrue("sync must still be in flight when search completes", syncJob.isActive)
                assertEquals(2, server.connectionsOpened.get())
            } finally {
                releaseSync.countDown()
                syncJob.await()
            }
        }
    }

    @Test
    fun `cancelling a search returns at once while the server is still thinking`() = runBlocking {
        val searching = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        MultiConnectionImap { _, tag, line, _ ->
            when {
                line.startsWith("SELECT") -> selectOk(tag)
                line.startsWith("UID SEARCH") -> {
                    searching.complete(Unit)
                    release.await(SYNC_HOLD_SECONDS, TimeUnit.SECONDS)
                    "* SEARCH\r\n$tag OK search done\r\n"
                }
                else -> "$tag OK done\r\n"
            }
        }.use { server ->
            val service = newService()
            val search = async(Dispatchers.IO) {
                service.search(
                    credentials = server.credentials,
                    mailboxIds = listOf("INBOX"),
                    criteria = ImapSearchCriteria(text = "invoice"),
                    requireAttachment = false,
                    limit = SEARCH_LIMIT,
                )
            }
            try {
                searching.await()
                withTimeout(CANCEL_TIMEOUT_MS) { search.cancelAndJoin() }
                assertTrue(search.isCancelled)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `a message is read and marked while a sync holds the account's connection`() = runBlocking {
        val syncEnteredList = CompletableDeferred<Unit>()
        val releaseSync = CountDownLatch(1)
        MultiConnectionImap { connIndex, tag, line, _ ->
            when {
                connIndex == 1 && line.startsWith("LIST") -> {
                    syncEnteredList.complete(Unit)
                    releaseSync.await(SYNC_HOLD_SECONDS, TimeUnit.SECONDS)
                    "* LIST (\\HasNoChildren) \"/\" \"INBOX\"\r\n$tag OK list done\r\n"
                }
                line.startsWith("SELECT") -> selectOk(tag)
                line.startsWith("UID FETCH") ->
                    "* 1 FETCH (UID $NEWER_UID BODY[] {5}\r\nhello)\r\n$tag OK fetch done\r\n"
                else -> "$tag OK done\r\n"
            }
        }.use { server ->
            val service = newService()
            val syncJob = async {
                service.loadFolder(server.credentials, requestedMailboxId = "INBOX", limit = SEARCH_LIMIT)
            }
            try {
                syncEnteredList.await()
                withTimeout(SEARCH_TIMEOUT_MS) {
                    assertEquals("hello", service.fetchSource(server.credentials, "INBOX", NEWER_UID))
                    service.markSeen(server.credentials, "INBOX", NEWER_UID)
                }
                assertTrue("sync must still be in flight", syncJob.isActive)
            } finally {
                releaseSync.countDown()
                syncJob.await()
            }
        }
    }

    /** A phone that slept leaves a connection that looks open and answers nothing (support 12-29-2026). */
    @Test
    fun `a message opens on a new connection when the idle one has gone silent`() = runBlocking {
        val release = CountDownLatch(1)
        MultiConnectionImap { connIndex, tag, line, _ ->
            when {
                connIndex == 1 && line.startsWith("NOOP") -> {
                    release.await(SILENT_SECONDS, TimeUnit.SECONDS)
                    "$tag OK too late\r\n"
                }
                line.startsWith("SELECT") -> selectOk(tag)
                line.startsWith("UID FETCH") ->
                    "* 1 FETCH (UID $NEWER_UID BODY[] {5}\r\nhello)\r\n$tag OK fetch done\r\n"
                else -> "$tag OK done\r\n"
            }
        }.use { server ->
            val service = newService(idleProbeAfterMs = 0L)
            try {
                withTimeout(PROBE_TIMEOUT_MS) {
                    assertEquals("hello", service.fetchSource(server.credentials, "INBOX", NEWER_UID))
                    assertEquals("hello", service.fetchSource(server.credentials, "INBOX", NEWER_UID))
                }
                assertEquals(2, server.connectionsOpened.get())
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `MailRepository search populates never-synced IMAP folders before reading searchOrder`() {
        val source = locate("core/data/src/main/kotlin/app/gridlink/core/data/mail/MailRepository.kt").readText()
        val start = source.indexOf("suspend fun search(credentials: AccountCredentials")
        check(start >= 0)
        val end = source.indexOf("suspend fun searchProgressive(", start)
        check(end > start)
        val branch = source.substring(start, end)
        val populateIdx = branch.indexOf("ensureImapMailboxesCached(credentials)")
        val knownIdx = branch.indexOf("val known = imapWholeAccountSearchFolders(")
        assertTrue("search must ensure IMAP folders are cached before reading searchOrder", populateIdx in 1..<knownIdx)
    }

    @Test
    fun `a folder that takes the connection down costs neither its answer nor the ones after it`() = runBlocking {
        MultiConnectionImap { connIndex, tag, line, state ->
            when {
                line.startsWith("SELECT") -> {
                    state.selected = line.removePrefix("SELECT ").trim('"')
                    selectOk(tag)
                }
                line.startsWith("UID SEARCH") -> when {
                    connIndex == 1 && state.selected == "Big" -> error("the server hangs up")
                    state.selected == "Invoice" -> "* SEARCH $NEWER_UID\r\n$tag OK search done\r\n"
                    else -> "* SEARCH\r\n$tag OK search done\r\n"
                }
                line.startsWith("UID FETCH") ->
                    fetchHit(tag, NEWER_UID, "Wed, 17 Jun 2026 16:00:00 +0000", "Your bill")
                else -> "$tag OK done\r\n"
            }
        }.use { server ->
            val hits = newService().search(
                credentials = server.credentials,
                mailboxIds = listOf("INBOX", "Big", "Invoice"),
                criteria = ImapSearchCriteria(text = "invoice"),
                requireAttachment = false,
                limit = SEARCH_LIMIT,
            )
            assertEquals(listOf("Your bill"), hits.messages.map { it.subject })
            assertTrue("every folder answered in the end", hits.complete)
        }
    }

    @Test
    fun `names and subjects of every folder are asked before the full text of any`() = runBlocking {
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        MultiConnectionImap { _, tag, line, state ->
            when {
                line.startsWith("SELECT") -> {
                    state.selected = line.removePrefix("SELECT ").trim('"')
                    selectOk(tag)
                }
                line.startsWith("UID SEARCH") -> {
                    asked += state.selected + if ("TEXT" in line) " text" else " headers"
                    "* SEARCH\r\n$tag OK search done\r\n"
                }
                else -> "$tag OK done\r\n"
            }
        }.use { server ->
            newService().search(
                credentials = server.credentials,
                mailboxIds = listOf("A", "B"),
                criteria = ImapSearchCriteria(text = "x"),
                requireAttachment = false,
                limit = SEARCH_LIMIT,
            )
            assertEquals(listOf("A headers", "B headers", "A text", "B text"), asked.toList())
        }
    }

    @Test
    fun `one account's hits show while another is still looking`() = runBlocking {
        val seen = CompletableDeferred<Unit>()
        val shown = mutableListOf<List<String?>>()
        val whole = searchAccountsProgressively(
            accountIds = listOf("slow", "quick", "broken"),
            limit = SEARCH_LIMIT,
            onProgress = { partial ->
                assertFalse(partial.complete)
                shown += partial.emails.map { it.accountId }
                if (partial.emails.isNotEmpty()) seen.complete(Unit)
            },
            onAccountFailed = { id, _ -> assertEquals("broken", id) },
        ) { id, _ ->
            when (id) {
                "slow" -> withTimeout(SEARCH_TIMEOUT_MS) { seen.await() }
                "broken" -> error("no such host")
            }
            MailSearchResult(listOf(app.gridlink.core.jmap.model.Email(id = "$id-1")))
        }
        assertEquals(listOf<String?>("quick"), shown.first { it.isNotEmpty() })
        assertEquals(setOf<String?>("slow", "quick"), whole.emails.map { it.accountId }.toSet())
        assertFalse("an account that failed must not pass for one without a match", whole.complete)
    }

    private fun newService(
        idleProbeAfterMs: Long = ImapMailService.IDLE_PROBE_AFTER_MS,
    ) = ImapMailService(
        idleProbeAfterMs = idleProbeAfterMs,
        imapClient = ImapClient(),
        smtpClient = SmtpClient(),
        tokenRefresher = OAuthTokenRefresher(
            refreshTokens = { _, _, _ -> error("no OAuth") },
            readOAuth = { null },
            persistTokens = { _, _, _, _ -> },
        ),
    )

    private fun selectOk(tag: String): String =
        "* 1 EXISTS\r\n* OK [UIDVALIDITY 1] ok\r\n* OK [UIDNEXT 100] ok\r\n$tag OK [READ-WRITE] selected\r\n"

    private fun fetchHit(tag: String, uid: Long, date: String, subject: String): String =
        "* 1 FETCH (UID $uid FLAGS (\\Seen) INTERNALDATE \"17-Jun-2026 16:00:00 +0000\" " +
            "ENVELOPE (\"$date\" \"$subject\" " +
            "((\"Sender\" NIL \"sender\" \"example.org\")) NIL NIL " +
            "((NIL NIL \"avery\" \"example.org\")) NIL NIL NIL \"<id-$uid@example.org>\") " +
            "BODYSTRUCTURE (\"TEXT\" \"PLAIN\" (\"CHARSET\" \"UTF-8\") NIL NIL \"7BIT\" 12 1))\r\n" +
            "$tag OK fetch done\r\n"

    private fun locate(relative: String): File {
        val fromModule = relative.substringAfter("core/data/")
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            File(dir, relative).takeIf { it.isFile }?.let { return it }
            File(dir, fromModule).takeIf { it.isFile }?.let { return it }
            dir = dir.parentFile
        }
        error("Cannot find $relative from ${System.getProperty("user.dir")}")
    }

    private class ConnState(var selected: String = "")

    private class MultiConnectionImap(
        private val responder: (connIndex: Int, tag: String, line: String, state: ConnState) -> String,
    ) : Closeable {
        private val server = ServerSocket(0, ACCEPT_BACKLOG, InetAddress.getLoopbackAddress())
        val connectionsOpened = AtomicInteger(0)
        val credentials = AccountCredentials(
            server = "imap.example",
            username = "avery@example.org",
            password = "secret",
            id = "acct",
            protocol = MailProtocol.IMAP,
            imap = MailEndpoint(server.inetAddress.hostAddress!!, server.localPort, ConnectionSecurity.NONE),
        )

        private val acceptThread = Thread(::acceptLoop, "progressive-imap-accept").apply {
            isDaemon = true
            start()
        }

        private fun acceptLoop() {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                val idx = connectionsOpened.incrementAndGet()
                Thread({ serve(idx, socket) }, "progressive-imap-conn-$idx").apply {
                    isDaemon = true
                    start()
                }
            }
        }

        private fun serve(idx: Int, socket: Socket) {
            runCatching {
                socket.use { conn ->
                    val state = ConnState()
                    val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
                    val writer = OutputStreamWriter(conn.outputStream, Charsets.ISO_8859_1)
                    writer.write("* OK fake IMAP ready\r\n")
                    writer.flush()
                    var open = true
                    while (open) {
                        val raw = reader.readLine()
                        if (raw == null) {
                            open = false
                        } else {
                            val tag = raw.substringBefore(' ')
                            val line = raw.substringAfter(' ')
                            writer.write(responder(idx, tag, line, state))
                            writer.flush()
                            if (line.startsWith("LOGOUT")) open = false
                        }
                    }
                }
            }
        }

        override fun close() {
            runCatching { server.close() }
            acceptThread.join(JOIN_TIMEOUT_MS)
        }
    }

    private companion object {
        const val OLDER_UID = 11L
        const val NEWER_UID = 25L
        const val SEARCH_LIMIT = 50
        const val SEARCH_TIMEOUT_MS = 3_000L
        const val SYNC_HOLD_SECONDS = 5L
        const val CANCEL_TIMEOUT_MS = 2_000L
        const val SILENT_SECONDS = 30L
        const val PROBE_TIMEOUT_MS = 15_000L
        const val ACCEPT_BACKLOG = 8
        const val JOIN_TIMEOUT_MS = 1_000L
    }
}
