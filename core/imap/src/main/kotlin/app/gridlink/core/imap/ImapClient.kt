package app.gridlink.core.imap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

open class ImapException(message: String) : Exception(message)

/** The connection is gone, as opposed to the server answering no: nothing more can be asked on it. */
class ImapConnectionLost(message: String) : ImapException(message)

/**
 * The selected mailbox has been renumbered: its UIDVALIDITY is no longer the one the caller's
 * UIDs were read under, so those UIDs mean nothing (RFC 3501 §2.3.1.1).
 *
 * Deliberately NOT an [ImapException]: it is not a protocol error and not a transport failure,
 * and the existing `catch (e: ImapException)` / reconnect-and-retry paths must not absorb it.
 * Retrying cannot help — the folder really was renumbered — and treating it as a failure to be
 * swallowed is how a stale UID gets acted on. See [ImapSession.select].
 */
class ImapUidValidityChanged(
    val mailbox: String,
    val expected: Long,
    val observed: Long,
) : Exception("UIDVALIDITY of $mailbox changed from $expected to $observed")

/**
 * Turn on RFC 2818 endpoint identification so the TLS handshake verifies the peer
 * certificate's CN/SAN against [host]. A bare [SSLSocket] only validates the chain,
 * not the hostname, so without this an attacker with any CA-valid certificate can
 * MITM the connection and capture credentials. Must be called before the handshake.
 */
internal fun SSLSocket.verifyingHostname(): SSLSocket = apply {
    sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
}

/** Opens authenticated IMAP sessions. The session object carries the live connection. */
class ImapClient {
    suspend fun connect(config: MailServerConfig, connectTimeoutMs: Int = 0): ImapSession =
        withContext(Dispatchers.IO) { openSession(config, connectTimeoutMs) }

    /**
     * Blocking connect + login. Use when already on a dedicated IO thread (e.g. IDLE).
     *
     * [connectTimeoutMs] bounds the TCP connect AND the greeting/STARTTLS/login reads that
     * follow, after which the socket goes back to its blocking default so no later operation
     * inherits a timeout. `0` IS that default — a connect the OS gives up on after minutes —
     * and is what every caller that passes nothing has always had. Name resolution is not
     * covered by it (no socket option is), exactly as before.
     */
    fun openSession(config: MailServerConfig, connectTimeoutMs: Int = 0): ImapSession {
        val timeout = connectTimeoutMs.coerceAtLeast(0)
        val plain = Socket()
        return try {
            openOn(plain, config, timeout)
        } catch (failure: Throwable) {
            // Nobody else holds it yet: left open, every failed attempt would keep one.
            runCatching { plain.close() }
            throw failure
        }
    }

    private fun openOn(plain: Socket, config: MailServerConfig, timeout: Int): ImapSession {
        plain.connect(InetSocketAddress(config.host, config.port), timeout)
        val socket = when (config.security) {
            MailSecurity.TLS ->
                (tlsFactory.createSocket(plain, config.host, config.port, true) as SSLSocket).verifyingHostname()
            else -> plain
        }
        val session = ImapSession(socket)
        session.withReadTimeout(timeout) {
            session.readGreeting()
            if (config.security == MailSecurity.STARTTLS) {
                session.command("STARTTLS")
                session.upgradeTls(config.host, config.port)
            }
            if (config.accessToken != null) {
                session.authenticateXoauth2(config.username, config.accessToken)
            } else {
                session.login(config.username, config.password)
            }
        }
        return session
    }

    private companion object {
        val tlsFactory: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
    }
}

/**
 * A connected, logged-in IMAP session. Stateful (SELECT then FETCH), so callers
 * keep it for a unit of work and [close] it after. Not thread-safe.
 */
class ImapSession(@Volatile private var socket: Socket) : Closeable {
    private var input = ImapParser(BufferedInputStream(socket.inputStream))
    private var output: OutputStream = socket.outputStream
    private var tagN = 0

    /** The IDLE under way, for the thread that asks for its end. */
    @Volatile private var idleCycle: IdleCycle? = null

    /**
     * What the server says it supports, learned once and kept for the life of the session,
     * `null` until then. See [capabilities].
     */
    private var advertisedCapabilities: Set<String>? = null

    internal fun readGreeting() {
        // Untagged "* OK [CAPABILITY …] ready". Its capability list is deliberately NOT kept:
        // it is what the server offers to an anonymous, possibly not-yet-encrypted client, and
        // RFC 3501 §7.1 says it may differ from what the same server offers once STARTTLS and
        // authentication have happened — which is the only state this session ever acts in.
        // [capabilities] learns the post-authentication list instead.
        input.readResponse()
    }

    internal fun upgradeTls(host: String, port: Int) {
        val tls = ((SSLSocketFactory.getDefault() as SSLSocketFactory)
            .createSocket(socket, host, port, true) as SSLSocket).verifyingHostname()
        tls.startHandshake()
        socket = tls
        input = ImapParser(BufferedInputStream(tls.inputStream))
        output = tls.outputStream
    }

    internal fun login(username: String, password: String) {
        rememberCapabilities(command("LOGIN ${quote(username)} ${quote(password)}").tagged)
    }

    /**
     * What this server supports, as capability names, upper-cased (RFC 3501 §6.1.1 — names are
     * case-insensitive). Post-authentication and cached: asked at most once per session, and
     * usually not asked at all, because most servers volunteer the list in the `[CAPABILITY …]`
     * response code of their LOGIN/AUTHENTICATE completion.
     *
     * Deliberately a set of names and not a boolean per feature: the first caller needs UIDPLUS
     * (whether `UID EXPUNGE` exists, see [delete]), and the next one will need something else
     * (`UTF8=ACCEPT`, Codeberg #101). A server answering the query with no list at all is taken
     * at its word — an empty set, i.e. every optional extension absent, which is the reading that
     * makes each caller take its conservative branch.
     */
    fun capabilities(): Set<String> =
        advertisedCapabilities ?: parseCapabilities(command("CAPABILITY").untagged)
            .also { advertisedCapabilities = it }

    /** Whether the server advertises [name], e.g. `UIDPLUS`. Case-insensitive. */
    fun hasCapability(name: String): Boolean = name.uppercase() in capabilities()

    /**
     * Take the `[CAPABILITY …]` response code of an authentication completion as the session's
     * capability list. Free — it saves the round trip [capabilities] would otherwise make — and
     * authoritative: unlike the greeting's, this list is the post-authentication one.
     */
    private fun rememberCapabilities(taggedLine: List<Any?>) {
        val advertised = capabilitiesInResponseCode(taggedLine) ?: return
        if (advertised.isNotEmpty()) advertisedCapabilities = advertised
    }

    /**
     * Authenticate with SASL XOAUTH2 (OAuth bearer token) instead of a password.
     * On a bad token the server sends a "+" base64 error challenge and then waits for an
     * empty client response before issuing the tagged NO — we acknowledge it so the
     * failure surfaces as an auth error instead of hanging.
     */
    internal fun authenticateXoauth2(username: String, accessToken: String) {
        val tag = "a${++tagN}"
        output.write("$tag AUTHENTICATE XOAUTH2 ${xoauth2Payload(username, accessToken)}\r\n".toByteArray(Charsets.UTF_8))
        output.flush()
        while (true) {
            val resp = input.readResponse()
            if (resp.isEmpty()) {
                if (socket.isClosed) throw ImapConnectionLost("Connection closed")
                continue
            }
            when (resp[0]) {
                tag -> {
                    val status = resp.getOrNull(1) as? String ?: "BAD"
                    if (status != "OK") throw ImapException("AUTHENTICATE … failed: ${resp.drop(1).joinToString(" ")}")
                    rememberCapabilities(resp)
                    return
                }
                "+" -> {
                    output.write("\r\n".toByteArray(Charsets.UTF_8))
                    output.flush()
                }
                // else: an untagged "*" status line — ignore and read on for the tag.
            }
        }
    }

    /** Strip credential-bearing arguments before a command appears in an error/log. */
    private fun redactCommand(line: String): String {
        val verb = line.substringBefore(' ').uppercase()
        return if (verb == "LOGIN" || verb == "AUTHENTICATE") "$verb …" else line
    }

    /**
     * Bound every socket read made inside [block] to [millis], then restore the socket's
     * previous setting — the shape [idle] already uses, so one operation can be given a
     * deadline without any other inheriting it. `0` means "block forever", the JVM default.
     *
     * A per-READ bound, not a total: a server dribbling one byte at a time stays under it
     * indefinitely. It is what a socket offers, and it is what turns "hangs until the OS gives
     * up, minutes later" into "gives up on a silent peer in [millis]".
     */
    fun <T> withReadTimeout(millis: Int, block: () -> T): T {
        val previous = socket.soTimeout
        socket.soTimeout = millis.coerceAtLeast(0)
        try {
            return block()
        } finally {
            // The field can have been swapped by a STARTTLS upgrade inside the block; restore
            // on whatever socket is current.
            runCatching { socket.soTimeout = previous }
        }
    }

    /**
     * Send a tagged command and collect untagged responses up to the tagged result.
     *
     * [maxTokensKept] caps what the WHOLE response retains (see [ImapParser.readResponse]), not
     * what each line retains: a server free to split its answer over K lines would otherwise be
     * allowed K times the cap — precisely the case a cap exists for. Exactly: the cap, plus at
     * most [STATUS_LINE_TOKENS] per line once it is spent, because a status line must stay
     * readable. The default keeps everything, and only a caller that already knows it will
     * discard the surplus lowers it.
     */
    internal fun command(line: String, maxTokensKept: Int = Int.MAX_VALUE): ImapResult {
        val tag = "a${++tagN}"
        output.write("$tag $line\r\n".toByteArray(Charsets.UTF_8))
        output.flush()
        val untagged = mutableListOf<List<Any?>>()
        var budget = maxTokensKept
        while (true) {
            // A floor per line, whatever is left of the budget: the tagged status line must stay
            // recognisable (its tag, its OK/NO) even once the untagged data has spent the lot,
            // or this loop would no longer recognise its own answer and would read forever.
            val resp = input.readResponse(budget.coerceAtLeast(STATUS_LINE_TOKENS))
            if (resp.isEmpty()) {
                if (socket.isClosed) throw ImapConnectionLost("Connection closed")
                continue
            }
            when (resp[0]) {
                tag -> {
                    val status = resp.getOrNull(1) as? String ?: "BAD"
                    // Redact the echoed command: LOGIN/AUTHENTICATE carry the password,
                    // and this message surfaces to the UI and logs.
                    if (status != "OK") throw ImapException("${redactCommand(line)} failed: ${resp.drop(1).joinToString(" ")}")
                    return ImapResult(status, untagged, resp)
                }
                else -> {
                    untagged.add(resp) // "*" untagged or "+" continuation
                    budget -= resp.size
                }
            }
        }
    }

    /**
     * One IMAP IDLE cycle on the selected mailbox: true when new mail was announced (`EXISTS`, `RECENT`),
     * also while the cycle was ending, false when [timeoutMs] passed or [requestIdleEnd] ended it.
     *
     * Throws when the server does not take the command up, ends it itself, or leaves the exit
     * unanswered for [doneReadMs]. A link that died without a word shows nowhere else, and a watch
     * sitting on one is mail that never rings (from upstream Sterna, #310).
     */
    fun idle(timeoutMs: Int, doneReadMs: Int = IDLE_DONE_READ_MS): Boolean {
        val foundTimeout = socket.soTimeout
        val cycle = IdleCycle()
        var answered = false
        try {
            idleCycle = cycle
            val tag = "a${++tagN}"
            output.write("$tag IDLE\r\n".toByteArray(Charsets.UTF_8))
            output.flush()
            val changed = try {
                awaitIdleWake(tag, cycle, timeoutMs, doneReadMs)
            } catch (waiting: Throwable) {
                if (cycle.claimDone()) runCatching { endIdle(tag, doneReadMs, writesDone = true) }
                throw waiting
            }
            val woke = changed.woke or
                (!changed.ended && endIdle(tag, doneReadMs, writesDone = cycle.claimDone()))
            answered = true
            return woke
        } finally {
            idleCycle = null
            cycle.finish(answered)
            runCatching { socket.soTimeout = foundTimeout }
        }
    }

    /** What the wait inside IDLE saw: new mail or not, and whether the command is already over. */
    private class IdleWait(val woke: Boolean, val ended: Boolean)

    private fun awaitIdleWake(tag: String, cycle: IdleCycle, timeoutMs: Int, doneReadMs: Int): IdleWait {
        val early = awaitIdleGrant(tag, cycle, minOf(timeoutMs, doneReadMs))
        // Mail announced ahead of the "+" waited for it: no DONE may precede it.
        if (early.woke || early.ended) return early
        socket.soTimeout = timeoutMs
        var woke = false
        while (!woke) {
            val resp = try {
                input.readResponse()
            } catch (_: java.net.SocketTimeoutException) {
                break // keep-alive window elapsed: refresh IDLE
            }
            if (endedIdle(tag, cycle, resp)) return IdleWait(woke = false, ended = true)
            woke = announcesMail(resp)
        }
        return IdleWait(woke, ended = false)
    }

    /** Wait for the "+" that lets IDLE begin, [grantMs] in all however many other lines come first. */
    private fun awaitIdleGrant(tag: String, cycle: IdleCycle, grantMs: Int): IdleWait {
        val grantBy = System.nanoTime() + grantMs * NANOS_PER_MILLI
        var woke = false
        while (!cycle.isGranted) {
            val leftMs = (grantBy - System.nanoTime()) / NANOS_PER_MILLI
            val resp = try {
                if (leftMs <= 0) throw java.net.SocketTimeoutException()
                socket.soTimeout = leftMs.toInt()
                input.readResponse()
            } catch (_: java.net.SocketTimeoutException) {
                throw idleNotGranted(grantMs)
            }
            if (endedIdle(tag, cycle, resp)) return IdleWait(woke, ended = true)
            if (resp.firstOrNull() == "+") cycle.grant()
            woke = woke || announcesMail(resp)
        }
        return IdleWait(woke, ended = false)
    }

    /** True when [resp] completes the IDLE as asked. A server that ends or refuses it itself is a failure. */
    private fun endedIdle(tag: String, cycle: IdleCycle, resp: List<Any?>): Boolean {
        if (resp.isEmpty() && socket.isClosed) throw ImapConnectionLost("Connection closed during IDLE")
        if (resp.firstOrNull() != tag) return false
        if (cycle.completeUnasked()) {
            throw ImapException("IDLE ended by the server: ${resp.drop(1).joinToString(" ")}")
        }
        return true
    }

    private fun idleNotGranted(waitedMs: Int): ImapException {
        abort()
        return ImapConnectionLost("IDLE was not granted in ${waitedMs}ms")
    }

    /** Leave IDLE and read to its completion, so the stream is clean. True when mail came in meanwhile. */
    private fun endIdle(tag: String, doneReadMs: Int, writesDone: Boolean): Boolean {
        var announced = false
        try {
            socket.soTimeout = doneReadMs
            if (writesDone) sendDone()
            while (true) {
                val resp = input.readResponse()
                if (resp.isEmpty() && socket.isClosed) throw ImapConnectionLost("Connection closed")
                if (resp.firstOrNull() == tag) return announced
                if (announcesMail(resp)) announced = true
            }
        } catch (e: Exception) {
            throw ImapConnectionLost("IDLE did not end: ${e.message ?: e.javaClass.simpleName}").apply { initCause(e) }
        }
    }

    private fun sendDone() {
        output.write("DONE\r\n".toByteArray(Charsets.UTF_8))
        output.flush()
    }

    /** Untagged "* <n> EXISTS" / "* <n> RECENT" announce new mail. */
    private fun announcesMail(resp: List<Any?>): Boolean = resp.getOrNull(2).let { it == "EXISTS" || it == "RECENT" }

    /** End the IDLE cycle now, from another thread: the way to find out whether the link is alive. */
    internal fun requestIdleEnd(answerMs: Int): CycleEnd {
        val cycle = idleCycle?.takeIf { it.claimDone() } ?: return CycleEnd.BUSY
        val written = runCatching { sendDone() }.isSuccess
        if (written && cycle.awaitAnswer(answerMs)) return CycleEnd.ANSWERED
        abort()
        return CycleEnd.DROPPED
    }

    /**
     * A mailbox name as it must appear in a command: Unicode in, modified UTF-7 out
     * ([encodeModifiedUtf7]), then quoted.
     *
     * EVERY command that names a mailbox goes through this — SELECT, CREATE, RENAME (both
     * arguments), DELETE, the destination of UID MOVE and of its UID COPY fallback, APPEND —
     * and it lives here rather than at the callers precisely so that adding a command cannot
     * quietly skip it. Above this class a mailbox path is Unicode and nothing else (Codeberg
     * #101): decoding LIST without encoding these seven would make a Cyrillic folder readable
     * and unopenable.
     *
     * Encode BEFORE quote, never after: the encoded form is pure ASCII, so [quote]'s refusal of
     * CR/LF — the guard against a folder name injecting a second authenticated command — still
     * holds, and a newline can no longer even reach it.
     */
    private fun mailboxArg(path: String): String = quote(encodeModifiedUtf7(path))

    /** Create a mailbox (folder). Succeeds quietly if it already exists. */
    fun createFolder(path: String) {
        runCatching { command("CREATE ${mailboxArg(path)}") }
    }

    /** Rename a mailbox from [oldPath] to [newPath]. */
    fun renameFolder(oldPath: String, newPath: String) {
        command("RENAME ${mailboxArg(oldPath)} ${mailboxArg(newPath)}")
    }

    /** Delete a mailbox. */
    fun deleteFolder(path: String) {
        command("DELETE ${mailboxArg(path)}")
    }

    /** Move a message to another mailbox; returns its new UID in the destination if reported. */
    fun move(uid: Long, destination: String): Long? = move(listOf(uid), destination)[uid]

    /**
     * Move many messages to [destination] with one `UID MOVE <set> <dest>` per chunk
     * (falling back to `UID COPY` + `+FLAGS (\Deleted)` + a purge), instead of one
     * command per message — the bulk-action fix (Codeberg #29). The caller must have
     * SELECTed the source mailbox. Returns the source-UID → destination-UID mapping parsed
     * from COPYUID (RFC 4315 / RFC 6851), empty when the server reports none — the move
     * still happened; only per-message Undo positioning is lost. Chunked to stay well under
     * command-length limits.
     *
     * The copy fallback leaves the originals to be erased, and how that is done depends on
     * UIDPLUS exactly as it does in [delete] — same question, same single answer: see
     * [purgeWithoutUidPlus]. The capability is consulted BEFORE the first COPY, so a session
     * that cannot even answer that question fails without having duplicated anything.
     */
    fun move(uids: List<Long>, destination: String): Map<Long, Long> {
        val mapping = LinkedHashMap<Long, Long>()
        // The no-UIDPLUS purge is folder-wide, so it is decided once for the whole move — over
        // the union of the chunks that actually took the copy fallback, and only those: a chunk
        // that went out as a UID MOVE flagged nothing.
        val flaggedByFallback = mutableSetOf<Long>()
        for (chunk in uids.distinct().chunked(UID_SET_CHUNK)) {
            val set = compressUidSet(chunk)
            if (set.isEmpty()) continue
            val result = runCatching { command("UID MOVE $set ${mailboxArg(destination)}") }.getOrElse {
                val byUid = hasCapability(CAP_UIDPLUS)
                val copy = command("UID COPY $set ${mailboxArg(destination)}")
                command("UID STORE $set +FLAGS (\\Deleted)")
                // Best effort, unlike in [delete]: the copy has already landed, so failing here
                // would have the caller retry a move that would copy a second time. Leaving the
                // original flagged is the cheaper error. (`command` is blocking, not suspending —
                // this catch cannot swallow a coroutine cancellation.)
                if (byUid) {
                    runCatching { command("UID EXPUNGE $set") }
                } else {
                    flaggedByFallback += chunk
                }
                copy
            }
            mapping.putAll(parseCopyUidMap(result))
        }
        finishPurgeWithoutUidPlus(flaggedByFallback)
        return mapping
    }

    /** Fetch a single message by UID (envelope + flags), or null if not found — or hidden. */
    fun fetchByUid(uid: Long): ImapMessage? {
        val result = command("UID FETCH $uid (UID FLAGS INTERNALDATE ENVELOPE BODYSTRUCTURE)")
        return result.messages().firstOrNull()
    }

    /**
     * The messages of a FETCH response — and the ONE place a message flagged `\Deleted` is
     * dropped, so that it cannot appear in a folder list, a search result, a notification or a
     * restored batch (Codeberg #99).
     *
     * Every fetch in this class funnels through here ([fetchPage], [fetchUids], [fetchByUid],
     * and the search scan by way of [fetchUids]), which is why the rule is stated once instead of
     * at each caller. `\Deleted` means the server has been told the message is to go and only an
     * EXPUNGE will finish the job; until then it is still returned by FETCH, by any client. A
     * purge that legitimately stops short of the EXPUNGE — no UIDPLUS and somebody else's message
     * flagged in the folder, see [delete] — would otherwise have its messages walk straight back
     * into the list on the next sync, which reads as "Empty trash did nothing".
     *
     * HIDING IS NOT DELETING, and nothing here makes those messages unreachable: the Empty-trash
     * snapshot enumerates with `UID SEARCH ALL` ([allUids]) and the purge asks `UID SEARCH
     * DELETED`, neither of which is a FETCH. The destroy path still sees, and still destroys,
     * exactly what it did before. Clear the flag from another client and the message comes back
     * on the next fetch, since nothing about it was cached.
     */
    private fun ImapResult.messages(): List<ImapMessage> =
        untagged.mapNotNull { parseFetch(it) }.filterNot { it.deleted }

    private fun parseCopyUid(result: ImapResult): Long? {
        val text = (result.untagged + listOf(result.tagged)).joinToString(" ") { resp ->
            resp.joinToString(" ") { flatten(it) }
        }
        // [COPYUID <uidvalidity> <sourceUid> <destUid>]
        val m = Regex("COPYUID\\s+\\d+\\s+[\\d,:]+\\s+(\\d+)").find(text) ?: return null
        return m.groupValues[1].toLongOrNull()
    }

    /**
     * Parse the ordered source-UID → destination-UID mapping from a `COPYUID
     * <uidvalidity> <source-set> <dest-set>` response (RFC 4315). Both sets correspond
     * positionally, so they're expanded preserving order and zipped. Empty if there is no
     * COPYUID or the two sets don't line up.
     */
    private fun parseCopyUidMap(result: ImapResult): Map<Long, Long> {
        val text = (result.untagged + listOf(result.tagged)).joinToString(" ") { resp ->
            resp.joinToString(" ") { flatten(it) }
        }
        val m = Regex("COPYUID\\s+\\d+\\s+([\\d,:]+)\\s+([\\d,:]+)").find(text) ?: return emptyMap()
        return copyUidMapping(m.groupValues[1], m.groupValues[2])
    }

    /** LIST every mailbox, inferring a role from special-use attributes or the name. */
    fun listFolders(): List<ImapFolder> = parseListFolders(command("LIST \"\" \"*\"").untagged)

    /**
     * SELECT a mailbox and read back its status.
     *
     * [expectedUidValidity] is the UIDVALIDITY this caller's UIDs were read under. When the
     * server now reports a different one, every UID in that folder has been reassigned (RFC 3501
     * §2.3.1.1) — a UID that used to mean one message now means another, or nothing — and the
     * call is refused with [ImapUidValidityChanged] BEFORE a single command that names a UID
     * goes out. That is the whole IMAP side of Codeberg #99: a held-back "Empty trash" that
     * finds a renumbered folder must destroy nothing, not destroy "whatever holds those numbers
     * now".
     *
     * `null`, the default, asks nothing and is what every discovery path passes: the first
     * SELECT of a folder has nothing to compare against. A server that reports no UIDVALIDITY at
     * all (0) cannot be checked either way, and is not turned into a refusal — that would break
     * the folder outright on a non-conforming server, which is the wrong direction for a guard
     * whose job is to be conservative about DESTROYING.
     *
     * THE ONE RETRY: a mailbox whose wire name is not a valid encoding of itself — a bare `&`,
     * which some client (including Gridlink up to 1.4.3, which sent folder names raw) may have
     * created — is kept verbatim by [decodeMailboxPath], and encoding it again would turn `R&D`
     * into `R&-D` and address a mailbox that does not exist. Such a name cannot be told apart
     * from the legitimate decoding of `R&-D`: the two are the same string, and one encoder cannot
     * map it to both. So the standard form is tried first, and only when the server refuses it is
     * the verbatim form tried — at which point the alternative is a folder the user cannot open
     * at all. SELECT alone gets this: it is read-only and idempotent, and it is the command that
     * blocks. Retrying a CREATE, a MOVE or an APPEND under a second name could file mail into the
     * wrong place. Same shape as the `BADCHARSET` retry in [searchUids], and free when the first
     * form works, which it does for every conformant name.
     */
    fun select(
        path: String,
        expectedUidValidity: Long? = null,
        withModSeq: Boolean = false,
    ): ImapMailboxStatus {
        // RFC 7162 §3.1.1: a server sends `[HIGHESTMODSEQ n]` only once CONDSTORE is enabled, and
        // the SELECT parameter is the way to do that which cannot be mis-ordered. `ENABLE
        // CONDSTORE` is only legal in authenticated state (RFC 5161 §3.1), and these sessions are
        // POOLED — by the time a sync asks for a delta the connection is usually already in
        // selected state, where the same request would be a protocol error. Asking per SELECT
        // costs nothing and has no ordering to get wrong.
        //
        // Gated on the capability here rather than at each caller, so "ask for a MODSEQ if you
        // have one" degrades to a plain SELECT in ONE place. Sending the parameter to a server
        // without CONDSTORE is a BAD, i.e. an unopenable folder.
        val condstore = withModSeq && hasCapability("CONDSTORE")
        val params = if (condstore) " (CONDSTORE)" else ""
        val encoded = mailboxArg(path)
        val result = try {
            command("SELECT $encoded$params")
        } catch (refused: ImapException) {
            val verbatim = quote(path)
            // Only where the ambiguity can exist: the path is its own plausible wire form, i.e.
            // pure ASCII that the encoder would nonetheless have changed. A non-ASCII path has
            // exactly one wire form, so a refusal there means what it says and putting raw UTF-8
            // on the wire would only be noise.
            if (verbatim == encoded || path.any { it.code !in 0x20..0x7E }) throw refused
            command("SELECT $verbatim$params")
        }
        var exists = 0
        var uidValidity = 0L
        var uidNext = 0L
        var highestModSeq = 0L
        var permanentKeywords: List<String>? = null
        for (resp in result.untagged) {
            permanentFlagsIn(resp)?.let { permanentKeywords = it }
            // * <n> EXISTS  |  * OK [UIDVALIDITY n] ...  |  * OK [UIDNEXT n] ...
            if (resp.getOrNull(2) == "EXISTS") exists = (resp.getOrNull(1) as? String)?.toIntOrNull() ?: exists
            val flat = resp.joinToString(" ") { it?.toString() ?: "NIL" }
            Regex("UIDVALIDITY (\\d+)").find(flat)?.let { uidValidity = it.groupValues[1].toLong() }
            Regex("UIDNEXT (\\d+)").find(flat)?.let { uidNext = it.groupValues[1].toLong() }
            // `NOMODSEQ` is the server saying this ONE folder has no modseq support even though
            // the server does (RFC 7162 §3.1.2.2) — left at 0, which reads as "not reported".
            Regex("HIGHESTMODSEQ (\\d+)").find(flat)?.let { highestModSeq = it.groupValues[1].toLong() }
        }
        if (expectedUidValidity != null && expectedUidValidity > 0L &&
            uidValidity > 0L && uidValidity != expectedUidValidity
        ) {
            throw ImapUidValidityChanged(path, expectedUidValidity, uidValidity)
        }
        return ImapMailboxStatus(exists, uidValidity, uidNext, highestModSeq, permanentKeywords)
    }

    /**
     * The keywords out of `* OK [PERMANENTFLAGS (\Answered \Seen \* holiday)]`, or null when this
     * response is not that one.
     *
     * Read by TOKEN POSITION, not off the flattened line the other SELECT fields use: the parser
     * turns `(\Seen holiday)` into a real list, so flattening it produces `[\Seen, holiday]` and a
     * regex over that would be matching the punctuation of `toString` rather than the protocol.
     * `[PERMANENTFLAGS` arrives as one atom because `[` is not a delimiter in IMAP, hence the
     * `contains` rather than an equality test.
     *
     * What is dropped: anything starting with a backslash. The system flags are not tags, and `\*`
     * is the server saying the folder accepts keywords it has not seen yet — the opposite of a
     * vocabulary entry, and the thing most likely to be mistaken for one.
     */
    private fun permanentFlagsIn(resp: List<Any?>): List<String>? {
        val at = resp.indexOfFirst { (it as? String)?.contains("PERMANENTFLAGS", ignoreCase = true) == true }
        if (at < 0) return null
        val flags = resp.getOrNull(at + 1) as? List<*> ?: return null
        return flags.filterIsInstance<String>().filterNot { it.startsWith("\\") }
    }

    /**
     * The flags of every message changed since [sinceModSeq] — `UID FETCH 1:* (FLAGS)
     * (CHANGEDSINCE n)`, RFC 7162 §3.1.3.
     *
     * The whole folder is in the range and that is the point: the server answers with the few
     * messages that moved, however far back they sit, so a star cleared from webmail on a
     * six-month-old message arrives for the price of the messages that actually changed. The
     * alternative the app does without this — re-fetching the newest 50 ENVELOPEs and
     * BODYSTRUCTUREs every refresh — costs the same whether anything changed or not, and still
     * misses that six-month-old message because it is outside the window.
     *
     * ⚠️ This is a DELTA, not a folder listing. It says nothing about messages that did not
     * change and nothing about messages that were expunged, so a caller that treats the result as
     * "what is in this folder now" empties the folder. [ImapMailService] gates it on EXISTS and
     * UIDNEXT both standing still for exactly that reason.
     *
     * `\Deleted` messages are NOT filtered out here, unlike every envelope fetch ([messages]):
     * the flag going ON is itself a change the cache must record, and the row it applies to is
     * already on screen. Dropping it would leave that message visible until a full re-read.
     */
    fun fetchFlagsChangedSince(sinceModSeq: Long): List<ImapFlagChange> {
        if (sinceModSeq <= 0L) return emptyList()
        return command("UID FETCH 1:* (FLAGS) (CHANGEDSINCE $sinceModSeq)").untagged
            .mapNotNull { parseFlagChange(it) }
    }

    /**
     * Fetch a page of messages by sequence number, newest first. [offset] skips the
     * newest N messages; up to [limit] are returned. Uses the [exists] count from a
     * prior SELECT to map "newest" to high sequence numbers.
     */
    fun fetchPage(exists: Int, offset: Int, limit: Int): List<ImapMessage> {
        val highest = exists - offset
        if (highest < 1) return emptyList()
        val lowest = (highest - limit + 1).coerceAtLeast(1)
        val result = command("FETCH $lowest:$highest (UID FLAGS INTERNALDATE ENVELOPE BODYSTRUCTURE)")
        return result.messages().sortedByDescending { it.uid }
    }

    /**
     * Number of unseen messages in the selected mailbox, `\Deleted` ones excluded.
     *
     * `UNDELETED` is not a detail: this count is what the IMAP account badge shows, while the
     * list it labels drops those same messages ([messages]). Counting them here would put an
     * unread badge over a folder with nothing in it to open.
     */
    fun unseenCount(): Int {
        val result = command("SEARCH UNSEEN UNDELETED")
        val line = result.untagged.firstOrNull { it.getOrNull(1) == "SEARCH" } ?: return 0
        return line.drop(2).count { it is String }
    }

    /**
     * Unseen messages in [path] without SELECTing it: `STATUS <path> (UNSEEN)`, RFC 3501 6.3.10.
     *
     * One command, and it leaves the selected mailbox alone, so a background pass can ask about the
     * inbox while it syncs another folder. Null when the server answered without an UNSEEN count;
     * a refusal throws [ImapException] like every other command, and the stream stays in step.
     *
     * Not for the SELECTed mailbox: RFC 3501 says STATUS SHOULD NOT be used on it, and
     * [unseenCount] is the one-command answer there.
     */
    fun statusUnseen(path: String): Int? {
        val result = command("STATUS ${mailboxArg(path)} (UNSEEN)")
        val line = result.untagged.firstOrNull { it.getOrNull(1) == "STATUS" } ?: return null
        val items = line.lastOrNull() as? List<*> ?: return null
        val at = items.indexOfFirst { (it as? String).equals("UNSEEN", ignoreCase = true) }
        if (at < 0) return null
        return (items.getOrNull(at + 1) as? String)?.toIntOrNull()
    }

    /**
     * UIDs in the SELECTed mailbox matching a built [ImapSearchCommand].
     *
     * `CHARSET UTF-8` is declared only when a search value actually needs it; RFC 3501 lets a
     * server support US-ASCII alone and answer `NO [BADCHARSET]`, so that case retries once
     * without the declaration rather than turning an accented search into a failed one.
     */
    fun searchUids(search: ImapSearchCommand): List<Long> {
        val result = try {
            command("UID SEARCH ${search.arguments()}")
        } catch (e: ImapException) {
            if (!search.needsUtf8) throw e
            command("UID SEARCH ${search.arguments(declareUtf8 = false)}")
        }
        // Every SEARCH line, not the first: a server may split its answer, and the rest is hits too.
        return result.untagged
            .filter { it.getOrNull(1) == "SEARCH" }
            .flatMap { line -> line.drop(2).mapNotNull { (it as? String)?.toLongOrNull() } }
            .distinct()
    }

    /**
     * At most [cap] UIDs from the SELECTed mailbox, via `UID SEARCH ALL`.
     *
     * The whole folder, not the synced window, and without fetching a single envelope: one
     * command, one line of numbers. `ALL` is the RFC 3501 search key every server implements,
     * so this is the cheap way to enumerate a folder whose messages were never scrolled to
     * (used to freeze an "Empty trash", Codeberg #99).
     *
     * [cap] is enforced DURING the parse, not after: without ESEARCH the server cannot be asked
     * for fewer, so a 200 000-message folder is read to the end (the stream must stay in sync)
     * while only [cap] ids are ever held. The cap spans the whole response, not each line — a
     * server splitting its answer must not be handed K times the cap — give or take the few
     * tokens each further line is always allowed so its status stays readable.
     *
     * The ids kept are therefore the ones the server listed FIRST, i.e. ascending UID, the
     * OLDEST. Note that the JMAP snapshot caps at the other end (its query sorts newest first),
     * so the two protocols keep opposite slices of an over-cap folder; only "the surplus
     * survives and emptying again clears the next slice" is common to both. Keeping the newest
     * here would mean building all 200 000 ids to compare them — a running top-K holds only
     * [cap] of them, but it must still parse every one, which is the work this avoids. Worth
     * revisiting the day a real Trash exceeds the cap.
     *
     * Like [searchUids] this reads EVERY untagged `SEARCH` line, not just the first: a server
     * is free to split a long result across several, and here a dropped tail would silently
     * shorten the list of what to destroy. No `CHARSET` question either — `ALL` is pure ASCII.
     */
    fun allUids(cap: Int): List<Long> = uidSearchCapped("ALL", cap)

    /**
     * At most [cap] UIDs matching one plain search [key] (`ALL`, `DELETED`, …), with the cap
     * enforced during the parse — the shape [allUids] documents at length, shared with the
     * "is anything else flagged?" question of [finishPurgeWithoutUidPlus]. Both read EVERY
     * untagged `SEARCH` line, not just the first: a dropped tail would shorten a list that is
     * about to decide what gets destroyed. Keys used here are pure ASCII, so no `CHARSET`.
     */
    private fun uidSearchCapped(key: String, cap: Int): List<Long> {
        if (cap <= 0) return emptyList()
        // +2 leaves room for the "*" and "SEARCH" that open the first line.
        val keep = if (cap > Int.MAX_VALUE - 2) Int.MAX_VALUE else cap + 2
        return command("UID SEARCH $key", maxTokensKept = keep).untagged
            .filter { it.getOrNull(1) == "SEARCH" }
            .flatMap { line -> line.drop(2).mapNotNull { (it as? String)?.toLongOrNull() } }
            .take(cap)
    }

    /** Fetch several messages by UID (envelope + flags); `\Deleted` ones are not returned. */
    fun fetchUids(uids: List<Long>): List<ImapMessage> {
        if (uids.isEmpty()) return emptyList()
        val result = command("UID FETCH ${uids.joinToString(",")} (UID FLAGS INTERNALDATE ENVELOPE BODYSTRUCTURE)")
        return result.messages()
    }

    /** Raw content of one MIME section (e.g. an attachment), still transfer-encoded. */
    fun fetchSection(uid: Long, section: String): String =
        command("UID FETCH $uid (BODY.PEEK[$section])").bodyItem()

    /** Raw RFC822 source of a message, for parsing the body/attachments. */
    fun fetchSource(uid: Long): String = command("UID FETCH $uid (BODY.PEEK[])").bodyItem()

    /**
     * The body in the answer, "" when it carries none. Every FETCH line is looked at: a server may
     * slip in one about flags first, and that one has no body.
     */
    private fun ImapResult.bodyItem(): String {
        val bodies = untagged.asSequence()
            .filter { it.getOrNull(2) == "FETCH" }
            .mapNotNull { it.getOrNull(3) as? List<*> }
            .mapNotNull { items ->
                val at = items.indexOfFirst { it is String && it.startsWith("BODY", true) }
                if (at < 0) null else items.getOrNull(at + 1) as? String
            }
        return bodies.firstOrNull { it.isNotEmpty() }.orEmpty()
    }

    fun setFlag(uid: Long, flag: String, set: Boolean) {
        val op = if (set) "+FLAGS" else "-FLAGS"
        command("UID STORE $uid $op ($flag)")
    }

    fun delete(uid: Long) = delete(listOf(uid))

    /**
     * Permanently delete many messages with one `UID STORE <set> +FLAGS (\Deleted)` per chunk
     * (Codeberg #29), erased with `UID EXPUNGE <set>` — "erase exactly these" — when the server
     * implements UIDPLUS (RFC 4315). The caller must have SELECTed the mailbox.
     *
     * Whether it does is asked ONCE, before the first chunk is touched, and not chunk by chunk:
     * the answer cannot change mid-operation, and the alternative it selects is folder-wide, so
     * asking per chunk would mean applying a folder-wide command up to fifty times over an
     * "Empty trash" (Codeberg #99). What happens when the answer is no is [purgeWithoutUidPlus]
     * — one decision, taken in one place, applied once per operation.
     *
     * A refused `UID EXPUNGE` on a server that DOES advertise UIDPLUS throws, and the destroy
     * worker retries: unlike a move, a repeated destroy costs nothing.
     */
    fun delete(uids: List<Long>) {
        val flagged = uids.distinct()
        val sets = flagged.chunked(UID_SET_CHUNK).map { compressUidSet(it) }.filter { it.isNotEmpty() }
        if (sets.isEmpty()) return
        val byUid = hasCapability(CAP_UIDPLUS)
        for (set in sets) {
            command("UID STORE $set +FLAGS (\\Deleted)")
            if (byUid) command("UID EXPUNGE $set")
        }
        // The union of every chunk, not a chunk: the folder-wide question is asked about the
        // whole operation, once, after the last message has been flagged.
        if (!byUid) finishPurgeWithoutUidPlus(flagged.toSet())
    }

    /**
     * Close a purge on a server without UIDPLUS, according to [purgeWithoutUidPlus]. Called at
     * most once per operation, after every message meant to go has been flagged `\Deleted`;
     * [flagged] is the union of every chunk this operation flagged in the selected mailbox.
     */
    private fun finishPurgeWithoutUidPlus(flagged: Set<Long>) {
        if (flagged.isEmpty()) return
        when (purgeWithoutUidPlus) {
            PurgeWithoutUidPlus.LEAVE_FLAGGED -> Unit
            PurgeWithoutUidPlus.EXPUNGE_WHEN_ONLY_OURS -> if (nothingElseIsFlagged(flagged)) command("EXPUNGE")
            PurgeWithoutUidPlus.EXPUNGE_WHOLE_FOLDER -> command("EXPUNGE")
        }
    }

    /**
     * Ask the server what is flagged `\Deleted` in the selected mailbox and answer whether a
     * bare `EXPUNGE` would erase [flagged] and nothing besides.
     *
     * `UID SEARCH DELETED` is one command and one line of numbers, the same cheap enumeration
     * [allUids] uses, and it is asked ONCE per operation — never per chunk, which is the whole
     * point of taking the decision here rather than inside the loop.
     *
     * A STRICT SUBSET is a yes, not a no: every id the server reports is one of ours, so the
     * `EXPUNGE` cannot reach anything else. (It happens when a message has already gone, or when
     * another client cleared a flag.) An empty answer is a no — there is nothing to erase, so the
     * command would only be noise. Anything the server reports that we did not flag is a no.
     *
     * The list is capped at one more than [flagged]: enough to tell "the same or fewer" from
     * "more" — one extra id cannot fit inside a set of our size — and never enough for a folder
     * holding two hundred thousand flagged messages to be held in memory. A truncated answer is
     * therefore always a no, which is the safe direction.
     *
     * THE RACE, stated plainly because this is the design record: another client can flag a
     * message between this `SEARCH` and the `EXPUNGE` that follows it, and that message would be
     * destroyed. The window is the round trip between two adjacent commands — milliseconds —
     * against the unbounded exposure of expunging on no evidence at all, which is what this
     * replaces. It is narrowed, not closed, and IMAP without UIDPLUS offers no way to close it.
     */
    private fun nothingElseIsFlagged(flagged: Set<Long>): Boolean {
        val onServer = uidSearchCapped("DELETED", cap = flagged.size + 1)
        return onServer.isNotEmpty() && onServer.size <= flagged.size && flagged.containsAll(onServer)
    }

    /** APPEND a raw message into [mailbox] (e.g. a sent copy into Sent), with [flags]. */
    fun append(mailbox: String, message: String, flags: String) {
        val bytes = message.toByteArray(Charsets.UTF_8)
        val tag = "a${++tagN}"
        val flagPart = if (flags.isNotBlank()) "($flags) " else ""
        output.write("$tag APPEND ${mailboxArg(mailbox)} $flagPart{${bytes.size}}\r\n".toByteArray(Charsets.UTF_8))
        output.flush()
        val cont = input.readResponse()
        if (cont.getOrNull(0) != "+") throw ImapException("APPEND not accepted: $cont")
        output.write(bytes)
        output.write("\r\n".toByteArray(Charsets.UTF_8))
        output.flush()
        while (true) {
            val resp = input.readResponse()
            if (resp.getOrNull(0) == tag) {
                val status = resp.getOrNull(1) as? String ?: "BAD"
                if (status != "OK") throw ImapException("APPEND failed: ${resp.drop(1).joinToString(" ")}")
                return
            }
        }
    }

    /** Ask the server for nothing, to find out whether the connection is still there. */
    fun noop() {
        command("NOOP")
    }

    /**
     * Drop the connection now, from ANY thread. The one member that is safe to call while another
     * thread is blocked in a read: closing the socket is what makes that read return.
     */
    fun abort() {
        idleCycle?.finish(false)
        runCatching { socket.close() }
    }

    /**
     * LOGOUT is a courtesy, so its answer is waited for [LOGOUT_READ_BUDGET_MS] at most (as upstream). Close is
     * mostly called on a session that just FAILED, and when the failure was a silently dead
     * connection the LOGOUT reply never comes: unbounded, the read blocked forever right here,
     * holding the account's pool lock, so the stall guard that had just fired bought nothing
     * (field report 2026-11-05, reproduced on an emulator with the connection's packets dropped).
     */
    override fun close() {
        runCatching { withReadTimeout(LOGOUT_READ_BUDGET_MS) { command("LOGOUT") } }
        runCatching { socket.close() }
    }

    // ---- FETCH parsing ----

    private fun parseFetch(resp: List<Any?>): ImapMessage? {
        if (resp.getOrNull(2) != "FETCH") return null
        @Suppress("UNCHECKED_CAST")
        val items = resp.getOrNull(3) as? List<Any?> ?: return null
        val map = pairUp(items)

        val uid = (map["UID"] as? String)?.toLongOrNull() ?: return null
        @Suppress("UNCHECKED_CAST")
        val flags = (map["FLAGS"] as? List<Any?>)?.mapNotNull { it as? String } ?: emptyList()
        @Suppress("UNCHECKED_CAST")
        val envelope = map["ENVELOPE"] as? List<Any?>

        val subject = decodeWords(envelope?.getOrNull(1) as? String)
        val dateMillis = parseDate(envelope?.getOrNull(0) as? String)
        @Suppress("UNCHECKED_CAST")
        val fromAddr = (envelope?.getOrNull(2) as? List<Any?>)?.firstOrNull() as? List<Any?>
        val fromName = decodeWords(fromAddr?.getOrNull(0) as? String)
        // The local part and the domain need [decodeHeaderBytes] just as much as the display
        // name beside them, and for a sharper reason: an address is not shown and forgotten, it
        // is PERSISTED (EmailEntity.fromEmail), indexed for search, offered as a contact
        // suggestion and prefilled as the recipient of a reply. Getting it wrong sends mail to an
        // address that does not exist.
        //
        // Not hypothetical. RFC 3501 forbids 8-bit bytes in a quoted-string, so a conforming
        // server hands over ANY non-ASCII envelope value as a literal — precisely the token whose
        // reading changed. An EAI address (RFC 6531, which Stalwart speaks) arrives that way.
        val mailbox = (fromAddr?.getOrNull(2) as? String)?.let(::decodeHeaderBytes)
        val hostPart = (fromAddr?.getOrNull(3) as? String)?.let(::decodeHeaderBytes)
        val fromEmail = if (mailbox != null && hostPart != null) "$mailbox@$hostPart" else null
        // Envelope "to" (index 5): every parseable address — Sent-folder rows show the
        // recipients, not the sender (Codeberg #59). Group-syntax delimiters (no host) are
        // skipped.
        @Suppress("UNCHECKED_CAST")
        val toAddrs = ((envelope?.getOrNull(5) as? List<Any?>).orEmpty()).mapNotNull { entry ->
            val addr = entry as? List<Any?> ?: return@mapNotNull null
            val name = decodeWords(addr.getOrNull(0) as? String)
            // Same treatment as the From address above, and for the same reason.
            val box = (addr.getOrNull(2) as? String)?.let(::decodeHeaderBytes)
            val host = (addr.getOrNull(3) as? String)?.let(::decodeHeaderBytes)
            val email = if (box != null && host != null) "$box@$host" else null
            if (email == null && name == null) null else ImapAddress(name = name, email = email)
        }
        val messageId = envelope?.getOrNull(9) as? String
        val inReplyTo = envelope?.getOrNull(8) as? String

        return ImapMessage(
            uid = uid,
            subject = subject,
            fromName = fromName,
            fromEmail = fromEmail,
            to = toAddrs,
            dateMillis = dateMillis,
            seen = flags.any { it.equals("\\Seen", true) },
            flagged = flags.any { it.equals("\\Flagged", true) },
            answered = flags.any { it.equals("\\Answered", true) },
            deleted = flags.any { it.equals("\\Deleted", true) },
            hasAttachment = hasAttachment(map["BODYSTRUCTURE"]),
            messageId = messageId,
            inReplyTo = inReplyTo,
            // Anything not starting with a backslash is a keyword the user (or another client on
            // this mailbox) put there. `\*` is excluded by the same rule: it is PERMANENTFLAGS'
            // "you may invent keywords here" marker, not a flag a message carries.
            keywords = flags.filterNot { it.startsWith("\\") },
        )
    }

    /**
     * One `* n FETCH (UID u FLAGS (...) MODSEQ (m))` line as a flag change, or null when it is not
     * a FETCH or carries no UID.
     *
     * Separate from [parseFetch] rather than a relaxation of it: that function requires an
     * ENVELOPE to build a message and would have to start returning half-populated ones, which is
     * exactly the shape that ends up cached. The MODSEQ the server adds unbidden to every
     * CHANGEDSINCE response is ignored — the new watermark comes from the SELECT that framed this
     * fetch, which is at least as high as any of these and is one number instead of n.
     */
    private fun parseFlagChange(resp: List<Any?>): ImapFlagChange? {
        if (resp.getOrNull(2) != "FETCH") return null
        @Suppress("UNCHECKED_CAST")
        val items = resp.getOrNull(3) as? List<Any?> ?: return null
        val map = pairUp(items)
        val uid = (map["UID"] as? String)?.toLongOrNull() ?: return null
        @Suppress("UNCHECKED_CAST")
        val flags = (map["FLAGS"] as? List<Any?>)?.mapNotNull { it as? String } ?: emptyList()
        return ImapFlagChange(
            uid = uid,
            seen = flags.any { it.equals("\\Seen", true) },
            flagged = flags.any { it.equals("\\Flagged", true) },
            answered = flags.any { it.equals("\\Answered", true) },
            deleted = flags.any { it.equals("\\Deleted", true) },
        )
    }

    /** Turn a flat FETCH item list [k1, v1, k2, v2, ...] into a name→value map. */
    private fun pairUp(items: List<Any?>): Map<String, Any?> {
        val map = mutableMapOf<String, Any?>()
        var i = 0
        while (i < items.size) {
            val key = (items[i] as? String)?.uppercase()
            if (key == null) {
                i++
                continue
            }
            map[key] = items.getOrNull(i + 1)
            i += 2
        }
        return map
    }

    private fun hasAttachment(bodystructure: Any?): Boolean {
        fun walk(node: Any?): Boolean = when (node) {
            is List<*> -> node.any { child ->
                (child is String && child.equals("attachment", true)) || walk(child)
            }
            else -> false
        }
        return walk(bodystructure)
    }

    private companion object {
        fun parseDate(raw: String?): Long {
            if (raw.isNullOrBlank()) return 0L
            val cleaned = raw.replace(Regex("\\s*\\([^)]*\\)"), "").trim()
            return runCatching { ZonedDateTime.parse(cleaned, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
                .recoverCatching { OffsetDateTime.parse(cleaned).toInstant().toEpochMilli() }
                .getOrDefault(0L)
        }

    }
}

/**
 * IMAP quoted-string. Per RFC 3501 a quoted-string may not contain CR or LF; a raw
 * newline here would terminate the command line and let an attacker-controlled value
 * (folder name, search text) inject a second authenticated IMAP command. Reject it.
 *
 * File-level (not a method) so the SEARCH-command builder in ImapSearch.kt quotes its
 * user-supplied values through the exact same guard.
 */
internal fun quote(s: String): String {
    if (s.any { it == '\r' || it == '\n' }) throw ImapException("Illegal newline in IMAP argument")
    return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

/** Render one parsed response token back to text, so a response code can be matched in it. */
internal fun flatten(v: Any?): String = when (v) {
    is List<*> -> v.joinToString(" ") { flatten(it) }
    null -> "NIL"
    else -> v.toString()
}

/** The UIDPLUS extension (RFC 4315): the one that provides `UID EXPUNGE <set>`. */
internal const val CAP_UIDPLUS = "UIDPLUS"

/**
 * Capability names from the untagged `* CAPABILITY …` line of a `CAPABILITY` command, upper-cased.
 * Empty when the server answered without one — read as "no optional extension", the conservative
 * reading, rather than as an unknown to be asked about again.
 */
internal fun parseCapabilities(untagged: List<List<Any?>>): Set<String> =
    untagged.firstOrNull { (it.getOrNull(1) as? String)?.equals("CAPABILITY", ignoreCase = true) == true }
        ?.drop(2)
        ?.mapNotNull { (it as? String)?.uppercase() }
        ?.toSet()
        .orEmpty()

/**
 * Capability names from a `[CAPABILITY …]` response code on [line], or `null` when it carries
 * none — which is not the same as carrying an empty one, hence the nullable return: a login
 * completion without the code leaves the question open for a later `CAPABILITY` command.
 *
 * Matched over the flattened line rather than token by token: `[` and `]` are not IMAP token
 * delimiters, so the parser hands back atoms like `[CAPABILITY` and `UIDPLUS]`. This is the same
 * shape [ImapSession.select] uses to read `[UIDVALIDITY n]`.
 */
internal fun capabilitiesInResponseCode(line: List<Any?>): Set<String>? {
    val flat = line.joinToString(" ") { flatten(it) }
    val code = Regex("\\[CAPABILITY([^\\]]*)\\]", RegexOption.IGNORE_CASE).find(flat) ?: return null
    return code.groupValues[1].split(' ').filter { it.isNotBlank() }.map { it.uppercase() }.toSet()
}

/**
 * What a permanent purge does on a server that does NOT implement UIDPLUS (RFC 4315), i.e. one
 * where `UID EXPUNGE <set>` — "erase exactly these" — does not exist.
 *
 * The only other way to erase is a bare `EXPUNGE`, which erases EVERY message flagged `\Deleted`
 * in the selected folder: the ones this app just flagged, but equally ones flagged from another
 * client, or flagged long ago and left there. Sent blind it destroys mail nobody designated; not
 * sent at all it leaves the folder un-emptied while the screen says otherwise.
 *
 * What breaks the deadlock is that the server can be ASKED what is flagged, and the answer is
 * one cheap command. So the honest option is not a compromise between the two but a condition on
 * the second: expunge when, and only when, the folder's flagged set is provably ours.
 *
 * This is a product decision, not a technical one, which is why it is a single named value
 * rather than a condition spread over the purge paths.
 */
internal enum class PurgeWithoutUidPlus {
    /**
     * Flag `\Deleted` and stop, always. Nothing is ever erased that the user did not designate;
     * in exchange the folder is never actually emptied on such a server.
     */
    LEAVE_FLAGGED,

    /**
     * Ask the server what is flagged, and send one bare `EXPUNGE` only if everything flagged is
     * something this operation flagged (see [ImapSession.nothingElseIsFlagged], which also states
     * the residual race). Otherwise behave as [LEAVE_FLAGGED]. Costs one extra command per
     * operation on servers without UIDPLUS, and nothing at all on servers with it.
     */
    EXPUNGE_WHEN_ONLY_OURS,

    /**
     * One bare `EXPUNGE` for the whole operation, asking nothing. The folder really is emptied —
     * including any message flagged `\Deleted` by somebody else, destroyed with no way back.
     */
    EXPUNGE_WHOLE_FOLDER,
}

/**
 * THE policy line. Changing this single assignment switches every purge path in this file
 * ([ImapSession.delete] and the copy fallback of [ImapSession.move]) and nothing else; both
 * extremes stay one word away, so neither has to be reconstructed to be tried.
 *
 * It ships as [PurgeWithoutUidPlus.EXPUNGE_WHEN_ONLY_OURS]: the Trash is genuinely emptied
 * whenever that can be shown to harm nothing, and destroying less than ordered remains the error
 * it falls back to (Codeberg #99).
 */
internal val purgeWithoutUidPlus = PurgeWithoutUidPlus.EXPUNGE_WHEN_ONLY_OURS

/**
 * Cap on how many UIDs go into one `UID MOVE`/`UID STORE` sequence-set, so an enormous
 * selection is split across a few commands instead of one over-long line. 200 UIDs
 * compress to well under any server's command-length limit.
 */
private const val UID_SET_CHUNK = 200

/**
 * How long [ImapSession.close] may wait for the answer to its `LOGOUT`. A live link answers in one
 * round trip and a dead one never will. Same name and value as upstream Sterna.
 */
private const val LOGOUT_READ_BUDGET_MS = 5_000

/** How long the server may take to answer the end of an IDLE, or to take one up. */
internal const val IDLE_DONE_READ_MS = 30_000

/** How long the SELECT before the first IDLE may take. */
internal const val IDLE_SELECT_READ_MS = 30_000

/** How long a push connection may take to connect, and each answer up to its login. */
internal const val IDLE_OPEN_MS = 30_000

private const val NANOS_PER_MILLI = 1_000_000L

/** Tokens always readable on a line, however spent a caller's token budget is: enough for a
 *  tagged status line (`a12 NO [BADCHARSET] …`) to stay recognisable. */
private const val STATUS_LINE_TOKENS = 8

/** Untagged responses collected for one tagged command. */
internal class ImapResult(
    val status: String,
    val untagged: List<List<Any?>>,
    val tagged: List<Any?> = emptyList(),
)

/**
 * Map the untagged responses of a `LIST` command to [ImapFolder]s, dropping
 * non-selectable container mailboxes. A `\Noselect` (or `\NonExistent`) entry can't be
 * opened: Gmail nests its special mailboxes under such a container literally named
 * "[Gmail]", so surfacing it only adds a dead level in the drawer. Its selectable
 * children keep their full path and re-parent to top level (the drawer infers parents
 * from the path, finds the dropped container missing, and promotes them). INBOX is
 * never dropped, even if a server mislabels it.
 *
 * THE ONE PLACE a mailbox name is decoded ([decodeMailboxPath], Codeberg #101): everything
 * above this function holds Unicode, and [ImapSession] encodes again on its way out.
 *
 * [ImapFolder.path] is the FAITHFUL decoding — nothing filtered, and nothing decoded that would
 * not encode back byte for byte — because it is an identifier: it has to reproduce the exact
 * bytes the server sent or the folder stops opening. The anti-spoofing filter therefore applies
 * to [ImapFolder.name], the display leaf, and only there. A path is never displayed and a name
 * is never sent.
 */
internal fun parseListFolders(untagged: List<List<Any?>>): List<ImapFolder> =
    untagged.mapNotNull { resp ->
        // * LIST (attrs) "delim" "name"
        if (resp.getOrNull(1) != "LIST") return@mapNotNull null
        @Suppress("UNCHECKED_CAST")
        val attrs = (resp.getOrNull(2) as? List<Any?>)?.mapNotNull { it as? String } ?: emptyList()
        val delim = resp.getOrNull(3) as? String ?: "/"
        val wire = resp.getOrNull(4) as? String ?: return@mapNotNull null
        val path = decodeMailboxPath(wire)
        val leaf = path.substringAfterLast(delim)
        // A conforming name is modified UTF-7, i.e. pure ASCII on the wire, and its decoding is
        // already text — nothing to reinterpret. A name that arrived with 8-bit bytes is not
        // conforming: some client sent raw UTF-8 (Gridlink itself did, up to 1.4.3 — see the
        // retry in [select]), [decodeMailboxPath] rightly kept it verbatim, and what the parser
        // hands over is therefore octets. Reading them before displaying them is the difference
        // between "Помеченные" and a truncated mojibake, since [stripBidiAndControls] eats
        // U+0080–U+009F. Testing the WIRE form, not the decoded one, is what keeps this free of
        // false positives: a legitimately decoded name can never trigger it.
        //
        // [path] is deliberately NOT touched. It is the identifier, it has to reproduce the
        // server's exact bytes, and it is the only reason the folder stays addressable.
        val name = stripBidiAndControls(if (wire.any { it.code >= 0x80 }) decodeHeaderBytes(leaf) else leaf)
        val nonSelectable = attrs.any {
            it.equals("\\Noselect", ignoreCase = true) || it.equals("\\NonExistent", ignoreCase = true)
        }
        if (nonSelectable && !path.equals("INBOX", ignoreCase = true)) return@mapNotNull null
        ImapFolder(name = name, path = path, role = roleOf(name, attrs), delimiter = delim)
    }

/** Infer a normalised folder role from SPECIAL-USE attributes first, then the name. */
internal fun roleOf(name: String, attrs: List<String>): String? {
    attrs.firstNotNullOfOrNull { attr ->
        when (attr.lowercase()) {
            "\\sent" -> "sent"
            "\\drafts" -> "drafts"
            "\\trash" -> "trash"
            "\\junk" -> "junk"
            "\\archive" -> "archive"
            "\\all" -> "all"
            else -> null
        }
    }?.let { return it }
    return when (name.lowercase()) {
        "inbox" -> "inbox"
        "sent", "sent mail", "sent items" -> "sent"
        "drafts" -> "drafts"
        "trash", "deleted", "deleted items" -> "trash"
        "junk", "spam" -> "junk"
        "archive", "archives" -> "archive"
        else -> null
    }
}
