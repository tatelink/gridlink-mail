package app.gridlink.core.dav

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.xml.sax.SAXException
import java.util.Base64
import java.util.concurrent.TimeUnit

/** How a DAV request authenticates. Basic only, which is what Stalwart wants over TLS. */
data class DavCredentials(val username: String, val password: String) {
    fun authorizationHeader(): String {
        val token = Base64.getEncoder()
            .encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
        return "Basic $token"
    }
}

/** What kind of DAV collection is being talked to. The two protocols differ only in names. */
enum class DavKind(
    internal val wellKnown: String,
    internal val namespace: String,
    internal val prefix: String,
    internal val homeSet: PropKey,
    internal val dataProp: PropKey,
    internal val collectionType: String,
    internal val dataElement: String,
    /** The REPORT element that fetches many items in one request (RFC 4791 §9.5, RFC 6352 §8.7). */
    internal val multigetElement: String,
    /** The `Content-Type` a PUT into this kind of collection must carry. */
    internal val contentType: String,
) {
    CALENDAR(
        wellKnown = "/.well-known/caldav",
        namespace = "urn:ietf:params:xml:ns:caldav",
        prefix = "C",
        homeSet = PropKey.CALENDAR_HOME_SET,
        dataProp = PropKey.CALENDAR_DATA,
        collectionType = "urn:ietf:params:xml:ns:caldav|calendar",
        dataElement = "calendar-data",
        multigetElement = "calendar-multiget",
        contentType = "text/calendar; charset=utf-8",
    ),
    ADDRESS_BOOK(
        wellKnown = "/.well-known/carddav",
        namespace = "urn:ietf:params:xml:ns:carddav",
        prefix = "C",
        homeSet = PropKey.ADDRESSBOOK_HOME_SET,
        dataProp = PropKey.ADDRESS_DATA,
        collectionType = "urn:ietf:params:xml:ns:carddav|addressbook",
        dataElement = "address-data",
        multigetElement = "addressbook-multiget",
        contentType = "text/vcard; charset=utf-8",
    ),
}

/** One calendar or address book on the server. */
data class DavCollection(
    /** Absolute URL, with a trailing slash. This is the collection's identity everywhere. */
    val url: String,
    val kind: DavKind,
    /** The server's label, or null when it has none and the UI must name it itself. */
    val displayName: String?,
    /** `#RRGGBB` if the server carries a colour. Stalwart does not, so this is normally null. */
    val color: String?,
    /**
     * True for the one calendar the server names as the account's default (RFC 6638
     * `schedule-default-calendar-URL`). False for every address book, and for every calendar on a
     * server that names none.
     */
    val isDefault: Boolean = false,
)

/** One item (a `.ics` or a `.vcf`) as a sync reported it. */
data class DavItem(
    /** Path, percent-decoded, as returned by the server. Stable identity for the row. */
    val href: String,
    val etag: String?,
    /** The raw iCalendar or vCard text, or null when the server sent only the etag. */
    val data: String?,
)

/**
 * The outcome of one collection sync.
 *
 * [changed] and [removed] are what to apply. [token] is what to send next time, and
 * [fullResync] says the incremental path was refused and everything in [changed] is the complete
 * contents, so anything not named in it is gone.
 */
data class DavSyncResult(
    val changed: List<DavItem>,
    val removed: List<String>,
    val token: String?,
    val fullResync: Boolean,
)

/** Where a written item landed, as the server sees it. */
data class DavWriteResult(
    /** Absolute URL of the created resource. */
    val url: String,
    /**
     * The same resource as a percent-DECODED path.
     *
     * 🔴 This, not [url], is what a local mirror must key on. Every row this app stores came from a
     * MultiStatus `<D:href>`, which [MultiStatus] hands back decoded, so a row keyed on anything
     * else (the absolute URL, or the still-encoded path) does not match the row the very next sync
     * creates for the same item. The visible symptom is the new event appearing twice, which is a
     * miserable bug to chase because both copies are real and correct.
     */
    val href: String,
    /** The server's etag for the new item, when it sent one. Needed later to update or delete. */
    val etag: String?,
)

/**
 * A file fetched off a DAV server: the bytes, and what the server said they are.
 *
 * Not a data class on purpose — a generated `equals` over a [ByteArray] compares identity and would
 * quietly answer false for two copies of the same file, and nothing here wants to compare downloads.
 */
class DavDownload(val bytes: ByteArray, val contentType: String?)

/**
 * What the server said after taking a managed attachment (RFC 8607 §4.1).
 *
 * [managedId] is the handle the attachment is removed or replaced by later, and it is the one field
 * that is never null: an attachment this client cannot name again is one it can only ever add.
 *
 * [url] is where the bytes now live, and [etag] the event's new version. Both are the server's to
 * omit, and both being null still describes a completed write — the following sync fills them in.
 */
data class DavManagedAttachment(
    val managedId: String,
    val url: String?,
    val etag: String?,
)

class DavException(message: String, val code: Int? = null, cause: Throwable? = null) : Exception(message, cause)

/**
 * A CalDAV/CardDAV client: enough to discover a user's collections, keep a local mirror of them up
 * to date, and add new items to them.
 *
 * Reading is the whole of [discover] and [sync]. Writing is [create] and [update]: add an item, or
 * replace one under `If-Match` on its stored etag, where the 412 that says somebody else got there
 * first is surfaced as its own failure for the caller to resolve (in practice: resync, then show
 * the user the fresher card). Delete still deliberately does not exist here.
 *
 * ## The shape of a sync
 * [discover] finds the collections once (well-known → principal → home set → list). [sync] then
 * runs per collection, handing back the server's `sync-token` to store and quote next time. The
 * first call passes a null token and gets everything; later calls get only the delta.
 *
 * ## 🔴 A sync-token is per collection and comes only from that collection's own REPORT
 * Stalwart reports one server-wide counter as the `sync-token` of every collection, so the tokens
 * of two different calendars are byte-identical. Storing the token read off a collection LISTING
 * and quoting it as a starting point would tell the server the app is current for a collection it
 * has never read, and that collection stays empty forever with nothing logged. Only
 * [DavSyncResult.token], which came back from the sync REPORT of that exact collection, is safe to
 * persist. The listing's token is deliberately not exposed by this class.
 *
 * ## 🔴 No `<D:limit>` on a sync REPORT
 * RFC 6578 lets a server answer an over-large sync with `507 Insufficient Storage`. Stalwart does
 * that AND still appends a sync-token, which is a trap: storing that token records "caught up" over
 * a response that was explicitly truncated, and every item past the cut silently never arrives.
 * This client never asks for a limit, so the case cannot occur. If a server truncates anyway, the
 * 507 is detected and turned into a full resync rather than a partial one.
 */
class DavClient internal constructor(
    private val http: OkHttpClient,
) {
    /**
     * The constructor callers outside this module use.
     *
     * okhttp is an implementation detail of `:core:dav` and stays one: exposing an `OkHttpClient`
     * parameter would put okhttp on the API surface of every module that wants a calendar, and the
     * transport is not something they have an opinion about. Tests inside the module use the
     * internal constructor to point it at a MockWebServer.
     */
    constructor() : this(defaultHttpClient())

    /**
     * Find every calendar or address book [credentials] can read on [serverUrl].
     *
     * [serverUrl] is whatever the user typed at setup (`mail.example.com`, or a full URL). The
     * `/.well-known` hop is what makes that enough: the collections are rarely at the host root and
     * asking a user to know their DAV path is asking them to read an RFC.
     */
    suspend fun discover(
        serverUrl: String,
        credentials: DavCredentials,
        kind: DavKind,
    ): List<DavCollection> = withContext(Dispatchers.IO) {
        val (homeUrls, principalUrl) = locateHomes(baseUrl(serverUrl), credentials, kind)
        val seen = HashSet<String>()
        val found = ArrayList<DavCollection>()
        var homeFailure: DavException? = null
        var anyHomeAnswered = false
        for (homeUrl in homeUrls) {
            val listed = try {
                collections(homeUrl, credentials, kind)
            } catch (e: DavException) {
                if (e.code == HTTP_UNAUTHORIZED) throw e
                if (homeFailure == null) homeFailure = e
                continue
            }
            anyHomeAnswered = true
            for (collection in listed) {
                if (seen.add(normalizedCollectionKey(collection.url))) {
                    found += collection
                }
            }
        }
        if (!anyHomeAnswered && homeFailure != null) throw homeFailure
        if (kind != DavKind.CALENDAR || principalUrl == null) return@withContext found
        val default = scheduleDefault(principalUrl, credentials) ?: return@withContext found
        found.map { if (sameCollection(it.url, default)) it.copy(isDefault = true) else it }
    }

    /**
     * All home collections (e.g. personal + shared/subscribed on Open-Xchange), and the principal
     * when the server named one, from the first of [startingPoints] that leads there.
     *
     * A starting point that has nothing for us moves on to the next. A refused password does not:
     * the next address would refuse it too, and servers ban after a handful of those. When nothing
     * answers, the FIRST failure is the one reported, since it is about the address the user knows.
     */
    private fun locateHomes(
        base: HttpUrl,
        credentials: DavCredentials,
        kind: DavKind,
    ): Pair<List<HttpUrl>, HttpUrl?> {
        var firstFailure: DavException? = null
        for (start in startingPoints(base, kind)) {
            try {
                return homesFrom(start, credentials, kind)
            } catch (e: DavException) {
                if (e.code == HTTP_UNAUTHORIZED) throw e
                if (firstFailure == null) firstFailure = e
            }
        }
        throw firstFailure ?: DavException("Bad server URL: $base")
    }

    /**
     * Where discovery may begin, best first.
     *
     * 🔴 `/.well-known` alone is not enough (GitHub #50). RFC 6764 §6 has a client fall back to the
     * root when the well-known path is not there, and plenty of small servers never set one up. A
     * path the user typed comes before both: it is the only candidate somebody actually named.
     */
    private fun startingPoints(base: HttpUrl, kind: DavKind): List<HttpUrl> {
        val root = base.resolve("/")
        val typed = base.takeIf { it.encodedPath.trimEnd('/').isNotEmpty() }
            ?.let { it.newBuilder().addPathSegment("").build() }
        return listOfNotNull(typed, base.resolve(kind.wellKnown), root).distinct()
    }

    private fun homesFrom(
        start: HttpUrl,
        credentials: DavCredentials,
        kind: DavKind,
    ): Pair<List<HttpUrl>, HttpUrl?> {
        // Each hop below can be answered by the previous one: a server is allowed to hand back the
        // home set straight from /.well-known. Each step therefore checks before asking again,
        // rather than walking the full chain on principle.
        //
        // The well-known hop usually redirects, and the hrefs in the answer are paths on the
        // host that ANSWERED, not the host that was asked. Resolving them against `start` would
        // send the rest of discovery back to the pre-redirect host, so every resolve below
        // starts from the URL the previous response actually came from.
        val (answer, answeredAt) = propfindTracked(
            url = start,
            credentials = credentials,
            depth = 0,
            props = listOf(PropKey.CURRENT_USER_PRINCIPAL, kind.homeSet),
        )
        val principal = answer.responses
            .firstNotNullOfOrNull { it.prop(PropKey.CURRENT_USER_PRINCIPAL) }
            ?.let { resolve(answeredAt, it) }
        val directHomes = resolveHomeUrls(answer, answeredAt, kind.homeSet)
        if (directHomes.isNotEmpty()) return directHomes to principal

        if (principal != null) {
            val (principalAnswer, principalAt) = propfindTracked(
                url = principal,
                credentials = credentials,
                depth = 0,
                props = listOf(kind.homeSet),
            )
            val principalHomes = resolveHomeUrls(principalAnswer, principalAt, kind.homeSet)
            if (principalHomes.isNotEmpty()) return principalHomes to principal
        }
        throw DavException("Server did not report a ${kind.name.lowercase()} home collection")
    }

    private fun resolveHomeUrls(
        result: MultiStatusResult,
        base: HttpUrl,
        homeSetKey: PropKey,
    ): List<HttpUrl> = result.responses
        .flatMap { it.props(homeSetKey) }
        .filter { it.isNotBlank() }
        .map { resolve(base, it) }
        .distinctBy(::normalizedCollectionKey)

    /**
     * The calendar the server names as the account's default, or null when it names none.
     *
     * RFC 6638 puts `schedule-default-calendar-URL` on the scheduling inbox, which the principal
     * points at (`schedule-inbox-URL`); some servers also answer it on the principal itself, so that
     * is asked first, in the same request. Best effort: a server without scheduling answers 404 or
     * leaves the properties out, and discovery must not fail over a nicety, so every failure here
     * is "no default".
     */
    private fun scheduleDefault(principalUrl: HttpUrl, credentials: DavCredentials): HttpUrl? = try {
        val (principalAnswer, principalAt) = propfindTracked(
            url = principalUrl,
            credentials = credentials,
            depth = 0,
            props = listOf(PropKey.SCHEDULE_DEFAULT_CALENDAR_URL, PropKey.SCHEDULE_INBOX_URL),
        )
        val direct = principalAnswer.responses.firstNotNullOfOrNull { it.prop(PropKey.SCHEDULE_DEFAULT_CALENDAR_URL) }
        val inbox = principalAnswer.responses.firstNotNullOfOrNull { it.prop(PropKey.SCHEDULE_INBOX_URL) }
        when {
            direct != null -> resolve(principalAt, direct)
            inbox != null -> {
                val (inboxAnswer, inboxAt) = propfindTracked(
                    url = resolve(principalAt, inbox),
                    credentials = credentials,
                    depth = 0,
                    props = listOf(PropKey.SCHEDULE_DEFAULT_CALENDAR_URL),
                )
                inboxAnswer.responses.firstNotNullOfOrNull { it.prop(PropKey.SCHEDULE_DEFAULT_CALENDAR_URL) }
                    ?.let { resolve(inboxAt, it) }
            }
            else -> null
        }
    } catch (_: DavException) {
        null
    } catch (_: java.io.IOException) {
        null
    }

    /** Whether [url] and [other] name the same collection, trailing slash or not. */
    private fun sameCollection(url: String, other: HttpUrl): Boolean {
        val mine = url.toHttpUrlOrNull() ?: return false
        return mine.host.equals(other.host, ignoreCase = true) &&
            mine.encodedPath.trimEnd('/') == other.encodedPath.trimEnd('/')
    }

    private fun normalizedCollectionKey(url: HttpUrl): String =
        "${url.scheme.lowercase()}://${url.host.lowercase()}:${url.port}${url.encodedPath.trimEnd('/')}"

    private fun normalizedCollectionKey(url: String): String =
        url.toHttpUrlOrNull()?.let(::normalizedCollectionKey) ?: url.trimEnd('/')

    private fun isTargetCollection(response: DavResponse, kind: DavKind): Boolean =
        response.isType(kind.collectionType) ||
            (kind == DavKind.CALENDAR && response.isType(SUBSCRIBED_CALENDAR_TYPE))

    /** List the collections directly inside [homeUrl]. */
    private suspend fun collections(
        homeUrl: HttpUrl,
        credentials: DavCredentials,
        kind: DavKind,
    ): List<DavCollection> {
        val result = propfind(
            url = homeUrl,
            credentials = credentials,
            depth = 1,
            props = listOf(PropKey.DISPLAY_NAME, PropKey.CALENDAR_COLOR),
            includeResourceType = true,
        )
        return result.responses
            // The home collection itself comes back in a Depth:1 listing, as a plain
            // `<D:collection>` with no calendar/addressbook type. Without this filter the app
            // would sync the container as if it were a calendar and find nothing in it.
            .filter { isTargetCollection(it, kind) }
            .map { response ->
                DavCollection(
                    url = resolve(homeUrl, response.href).toString(),
                    kind = kind,
                    displayName = response.prop(PropKey.DISPLAY_NAME)?.takeIf { it.isNotBlank() },
                    color = response.prop(PropKey.CALENDAR_COLOR)?.takeIf { it.isNotBlank() },
                )
            }
    }

    /**
     * Bring one collection up to date.
     *
     * Pass the [token] stored from the previous [DavSyncResult] for this same collection, or null
     * for a first sync. A server that rejects the token (it expired, or the collection was rebuilt)
     * answers 403/409, which is not an error: it means "start over", and this retries once without
     * the token and marks the result [DavSyncResult.fullResync].
     *
     * [knownEtags] is what the caller already holds for this collection, href to etag. The
     * sync-collection path does not need it (the server tracks the state), but the fallback for
     * servers without RFC 6578 diffs against it, so a steady-state sync downloads only what
     * changed instead of the whole collection again.
     */
    suspend fun sync(
        collectionUrl: String,
        credentials: DavCredentials,
        kind: DavKind,
        token: String?,
        knownEtags: Map<String, String?> = emptyMap(),
    ): DavSyncResult = withContext(Dispatchers.IO) {
        val url = collectionUrl.toHttpUrlOrNull()
            ?: throw DavException("Bad collection URL: $collectionUrl")
        try {
            val initial = read(url, credentials, kind, token, fullResync = token == null)
            reconcileSyncRead(url, credentials, kind, token, knownEtags, initial)
        } catch (e: DavException) {
            when {
                // The REPORT itself was refused: this server does not implement sync-collection
                // (RFC 6578 is optional, and a server that lacks it answers 400, 405 or 501).
                // There is no token retry for that, so diff a listing against the cache instead.
                e.code in SYNC_REPORT_REFUSALS -> readByDiff(url, credentials, kind, knownEtags)
                // 403 with <valid-sync-token>, or a 409, is the server saying the token is no
                // longer usable. RFC 6578 §3.2 makes recovering by re-syncing from scratch the
                // expected client behaviour, so it is handled here rather than surfaced as a
                // failure the user could do nothing about.
                token != null && (e.code == 403 || e.code == 409) -> try {
                    val reset = read(url, credentials, kind, token = null, fullResync = true)
                    reconcileSyncRead(url, credentials, kind, token = null, knownEtags = emptyMap(), reset)
                } catch (retry: DavException) {
                    if (retry.code in SYNC_REPORT_REFUSALS) {
                        readByDiff(url, credentials, kind, knownEtags)
                    } else {
                        throw retry
                    }
                }
                else -> throw e
            }
        }
    }

    /**
     * Create one new item in a collection.
     *
     * [fileName] names the resource inside [collectionUrl] and by convention is `<uid>.ics` or
     * `<uid>.vcf`. It only has to be unique in the collection; the UID inside [data] is the real
     * identity, and keeping the two the same is what makes a server's own web UI show a sane
     * filename instead of a random one.
     *
     * ## 🔴 `If-None-Match: *` is what makes this a create and not a silent overwrite
     * Without it a PUT to a path that already exists replaces whatever was there, and since the
     * path is derived from a UID, a UID collision would quietly destroy an existing appointment.
     * With it the server answers **412 Precondition Failed** instead, and nothing is lost. That is
     * why the 412 below is reported as a distinct message rather than folded into "write failed":
     * the two mean completely different things to whoever has to decide what happens next.
     *
     * PUT answers with a plain body or none at all, never a MultiStatus, so this cannot go through
     * [execute] and does its own response handling.
     */
    suspend fun create(
        collectionUrl: String,
        fileName: String,
        credentials: DavCredentials,
        kind: DavKind,
        data: String,
    ): DavWriteResult = withContext(Dispatchers.IO) {
        val collection = collectionUrl.toHttpUrlOrNull()
            ?: throw DavException("Bad collection URL: $collectionUrl")
        // addPathSegment, not string concatenation: the segment is encoded exactly once, and a
        // collection URL that arrived without its trailing slash cannot swallow its last segment.
        val target = collection.newBuilder().addPathSegment(fileName).build()
        val request = Request.Builder()
            .url(target)
            .put(data.toRequestBody(kind.contentType.toMediaType()))
            .header("If-None-Match", "*")
            .header("Authorization", credentials.authorizationHeader())
            .build()
        call(request).use { response ->
            if (response.code == 412) {
                throw DavException("An item with that id already exists", 412)
            }
            if (!response.isSuccessful) throw DavException(errorFor(response), response.code)
            DavWriteResult(
                url = target.toString(),
                // pathSegments is the decoded form, which is the point. See DavWriteResult.href.
                href = "/" + target.pathSegments.joinToString("/"),
                // A server MAY omit the etag (RFC 4791 §5.3.4) when it changed what it stored, e.g.
                // added a VTIMEZONE. Null is honest: the next sync will fetch the item and record
                // whatever the server actually kept, which beats storing an etag that is a guess.
                etag = response.header("ETag")?.trim('"', ' ')?.takeIf { it.isNotBlank() },
            )
        }
    }

    /**
     * Replace an existing item, guarded by the etag the last sync stored for it.
     *
     * ## 🔴 `If-Match: <etag>` is what makes this an edit and not a blind overwrite
     * The mirror of [create]'s `If-None-Match: *`: the PUT only lands if the server still holds
     * the version this device edited. If another client changed the item since the last sync, the
     * server answers **412 Precondition Failed** and nothing is lost — the caller's move is to
     * resync and let the user edit the fresher copy, not to retry. That is why the 412 gets its
     * own message here instead of folding into "write failed".
     *
     * ⚠️ When [etag] is null (a server that omitted it on create, and no sync has recorded one
     * since) the PUT goes unconditional, because `If-Match` with nothing to match is not a request
     * that can be made. The window is real but small, and refusing the edit outright over a
     * missing etag would be the worse trade.
     *
     * [href] is the item's percent-DECODED path exactly as the local mirror keys it; it is resolved
     * against [collectionUrl] and re-encoded here, for the reason written on [resolve].
     */
    suspend fun update(
        collectionUrl: String,
        href: String,
        credentials: DavCredentials,
        kind: DavKind,
        data: String,
        etag: String?,
    ): DavWriteResult = withContext(Dispatchers.IO) {
        val collection = collectionUrl.toHttpUrlOrNull()
            ?: throw DavException("Bad collection URL: $collectionUrl")
        val target = resolve(collection, href)
        val request = Request.Builder()
            .url(target)
            .put(data.toRequestBody(kind.contentType.toMediaType()))
            .apply {
                // Stored etags are kept unquoted; the wire wants the RFC 7232 quoted form back.
                if (etag != null) header("If-Match", "\"$etag\"")
            }
            .header("Authorization", credentials.authorizationHeader())
            .build()
        call(request).use { response ->
            if (response.code == 412) {
                throw DavException("This item changed on the server since the last sync", 412)
            }
            if (!response.isSuccessful) throw DavException(errorFor(response), response.code)
            DavWriteResult(
                url = target.toString(),
                href = "/" + target.pathSegments.joinToString("/"),
                etag = response.header("ETag")?.trim('"', ' ')?.takeIf { it.isNotBlank() },
            )
        }
    }

    /**
     * Remove an existing item, guarded by the etag the last sync stored for it.
     *
     * [update]'s precondition, for [update]'s reason: `If-Match: <etag>` means the DELETE only lands
     * if the server still holds the version this device last saw, and a **412** says somebody else
     * changed it since; the caller's move is to resync and let the user look again, not to retry
     * harder. A null [etag] goes unconditional, exactly as the PUT does.
     *
     * ⚠️ **404 is success.** The item is already gone, which is the state the caller asked for, and
     * reporting it as a failure would leave a card that no longer exists on the server stuck in the
     * local mirror with no way to clear it short of a full resync.
     */
    suspend fun delete(
        collectionUrl: String,
        href: String,
        credentials: DavCredentials,
        etag: String?,
    ): Unit = withContext(Dispatchers.IO) {
        val collection = collectionUrl.toHttpUrlOrNull()
            ?: throw DavException("Bad collection URL: $collectionUrl")
        val target = resolve(collection, href)
        val request = Request.Builder()
            .url(target)
            .delete()
            .apply {
                if (etag != null) header("If-Match", "\"$etag\"")
            }
            .header("Authorization", credentials.authorizationHeader())
            .build()
        call(request).use { response ->
            if (response.code == 412) {
                throw DavException("This item changed on the server since the last sync", 412)
            }
            if (response.code == HTTP_NOT_FOUND) return@use
            if (!response.isSuccessful) throw DavException(errorFor(response), response.code)
        }
    }

    /**
     * Whether the server says, in so many words, that [href] is not there: a 404 or a 410.
     *
     * Every other answer is "no", including a refusal and a server in trouble, because the caller
     * removes the phone's copy on a yes. A network failure throws as it does everywhere else.
     */
    suspend fun isGone(
        collectionUrl: String,
        href: String,
        credentials: DavCredentials,
    ): Boolean = withContext(Dispatchers.IO) {
        val collection = collectionUrl.toHttpUrlOrNull() ?: return@withContext false
        val request = Request.Builder()
            .url(resolve(collection, href))
            .method("PROPFIND", ETAG_PROPFIND.toRequestBody(XML))
            .header("Depth", "0")
            .header("Authorization", credentials.authorizationHeader())
            .build()
        call(request).use { it.code == HTTP_NOT_FOUND || it.code == HTTP_GONE }
    }

    /**
     * Move one item from the collection it is in to [targetCollectionUrl], keeping its file name.
     *
     * `MOVE` with `Overwrite: F` (never replace something already at the destination) and `If-Match`
     * on the stored etag (never move a version this device has not seen). One request, so the item
     * is never in both calendars or in neither: the server does it or does not.
     *
     * Throws [DavException] with the server's code. A 412 means the item changed since the last
     * sync. See [moveUnsupported] for the codes a server answers when it does not move across
     * collections at all, which callers turn into a copy and a delete.
     */
    suspend fun move(
        collectionUrl: String,
        href: String,
        targetCollectionUrl: String,
        credentials: DavCredentials,
        etag: String?,
    ): DavWriteResult = withContext(Dispatchers.IO) {
        val collection = collectionUrl.toHttpUrlOrNull()
            ?: throw DavException("Bad collection URL: $collectionUrl")
        val target = targetCollectionUrl.toHttpUrlOrNull()
            ?: throw DavException("Bad collection URL: $targetCollectionUrl")
        val source = resolve(collection, href)
        val destination = target.newBuilder().addPathSegment(source.pathSegments.last()).build()
        val request = Request.Builder()
            .url(source)
            .method("MOVE", null)
            .header("Destination", destination.toString())
            .header("Overwrite", "F")
            .apply { if (etag != null) header("If-Match", "\"$etag\"") }
            .header("Authorization", credentials.authorizationHeader())
            .build()
        call(request).use { response ->
            if (response.code == 412) {
                throw DavException("This item changed on the server since the last sync", 412)
            }
            if (!response.isSuccessful) throw DavException(errorFor(response), response.code)
            DavWriteResult(
                url = destination.toString(),
                href = "/" + destination.pathSegments.joinToString("/"),
                etag = response.header("ETag")?.trim('"', ' ')?.takeIf { it.isNotBlank() },
            )
        }
    }

    /**
     * Rename and/or recolour a calendar (`PROPPATCH` of `displayname` and Apple's `calendar-color`).
     * A null leaves that property alone.
     *
     * 🔴 A 207 is not a yes. PROPPATCH answers per property inside the multistatus, and a server
     * that refuses one (read-only, or not a property it stores) still answers 207 with a 403 or 409
     * propstat. So the answer is read per property, and a refusal of either throws with its code.
     */
    suspend fun updateCollection(
        collectionUrl: String,
        credentials: DavCredentials,
        displayName: String?,
        color: String?,
    ): Unit = withContext(Dispatchers.IO) {
        if (displayName == null && color == null) return@withContext
        val url = collectionUrl.toHttpUrlOrNull() ?: throw DavException("Bad collection URL: $collectionUrl")
        val body = buildString {
            append("""<?xml version="1.0" encoding="utf-8"?>""")
            append("""<D:propertyupdate xmlns:D="DAV:" xmlns:A="http://apple.com/ns/ical/"><D:set><D:prop>""")
            displayName?.let { append("<D:displayname>").append(it.xmlEscaped()).append("</D:displayname>") }
            color?.let { append("<A:calendar-color>").append(it.xmlEscaped()).append("</A:calendar-color>") }
            append("</D:prop></D:set></D:propertyupdate>")
        }
        val request = Request.Builder()
            .url(url)
            .method("PROPPATCH", body.toRequestBody(XML))
            .header("Authorization", credentials.authorizationHeader())
            .build()
        call(request).use { response ->
            if (!response.isSuccessful) throw DavException(errorFor(response), response.code)
            if (response.code != HTTP_MULTI_STATUS) return@use
            refusedPropstat(response.body?.string().orEmpty())?.let { code ->
                throw DavException("The server refused the change (HTTP $code)", code)
            }
        }
    }

    /**
     * GET a file the server pointed at, e.g. a calendar attachment's `ATTACH` URL.
     *
     * ## 🔴 The password is attached only when the URL is the user's own server
     * An attachment URL arrives inside an invitation, and an invitation arrives from anybody. A GET
     * that blindly carried `Authorization: Basic` would let a stranger who sends one appointment
     * with `ATTACH:https://their-host/x.png` collect the user's mail password from their own logs.
     * So the header goes on only when the URL's host is [ownServer]'s; every other host is fetched
     * anonymously, and if it answers 401 the download simply fails, which is the correct outcome.
     * The check lives here rather than in the caller because a caller can forget it once.
     *
     * ⚠️ Plain `http://` is fetched, but never with the header on it, whatever the host: sending a
     * password in clear is the thing [baseUrl] refuses, and an unauthenticated GET of a file the
     * user asked for is no worse than the browser they would otherwise open it in.
     *
     * [maxBytes] is enforced twice, against the declared `Content-Length` and again while reading,
     * for the reason written on [LimitedInputStream]: a chunked response declares nothing.
     */
    suspend fun fetch(
        url: String,
        credentials: DavCredentials?,
        ownServer: String?,
        maxBytes: Long = MAX_DOWNLOAD_BYTES,
    ): DavDownload = withContext(Dispatchers.IO) {
        val target = url.trim().toHttpUrlOrNull() ?: throw DavException("Bad attachment URL: $url")
        val trusted = trusts(target, ownServer)
        val request = Request.Builder()
            .url(target)
            .get()
            .apply {
                if (trusted && credentials != null) {
                    header("Authorization", credentials.authorizationHeader())
                }
            }
            .build()
        // Stock okhttp following, not [call]: a URL out of an invitation is not the account's
        // server, and okhttp dropping Authorization when a redirect changes host is the safe
        // direction for it. The shared client has following off (see defaultHttpClient), so this
        // opts back in for this call only.
        http.newBuilder().followRedirects(true).build().newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw DavException(errorFor(response), response.code)
            val body = response.body ?: throw DavException("Empty attachment body", response.code)
            if (body.contentLength() > maxBytes) {
                throw DavException("Attachment is too large (${body.contentLength()} bytes)")
            }
            DavDownload(
                bytes = LimitedInputStream(body.byteStream(), maxBytes).readBytes(),
                // The response outranks anything the calendar entry claimed: the entry's FMTTYPE is
                // written by whoever sent the invitation, and it is what a viewer gets launched on.
                contentType = response.header("Content-Type")?.substringBefore(';')?.trim()
                    ?.takeIf { it.isNotBlank() },
            )
        }
    }

    /**
     * Whether this server implements RFC 8607 managed calendar attachments.
     *
     * ## 🔴 Ask, never assume, and never ask more than once per sync
     * Almost no CalDAV server implements this. Stalwart, measured 2026-08-16, answers
     * `DAV: 1, 2, 3, access-control, extended-mkcol, calendar-access, calendar-auto-schedule,
     * calendar-no-timezone, addressbook` — no `calendar-managed-attachments` token. So the honest
     * default for any server is "no", and the attach affordance stays out of the reader's way until
     * a server says otherwise. Posting an attachment to a server that never advertised the
     * capability is not a graceful degradation, it is a POST to a URL with a query string the server
     * has no opinion about, and the plausible outcomes include silently replacing the event.
     *
     * The token is defined in RFC 8607 §5.1. It arrives in the `DAV:` response header of an OPTIONS
     * on any resource in the calendar home, which is why this takes a URL rather than a collection.
     */
    suspend fun managedAttachmentsSupported(
        url: String,
        credentials: DavCredentials,
    ): Boolean = withContext(Dispatchers.IO) {
        val target = url.toHttpUrlOrNull() ?: throw DavException("Bad URL: $url")
        val request = Request.Builder()
            .url(target)
            .method("OPTIONS", null)
            .header("Authorization", credentials.authorizationHeader())
            .build()
        call(request).use { response ->
            if (!response.isSuccessful) return@use false
            // Every DAV: header on the response, not just the first: the header is repeatable and
            // a server is free to split its tokens across several of them.
            response.headers("DAV")
                .flatMap { it.split(',') }
                .any { it.trim().equals(MANAGED_ATTACHMENTS_TOKEN, ignoreCase = true) }
        }
    }

    /**
     * Whether this server implements CalDAV Auto-Scheduling (RFC 6638), advertised via the
     * `calendar-auto-schedule` token in the `DAV:` response header of an `OPTIONS` request.
     */
    suspend fun autoScheduleSupported(
        url: String,
        credentials: DavCredentials,
    ): Boolean = withContext(Dispatchers.IO) {
        val target = url.toHttpUrlOrNull() ?: throw DavException("Bad URL: $url")
        val request = Request.Builder()
            .url(target)
            .method("OPTIONS", null)
            .header("Authorization", credentials.authorizationHeader())
            .build()
        call(request).use { response ->
            if (!response.isSuccessful) return@use false
            response.headers("DAV")
                .flatMap { it.split(',') }
                .any { it.trim().equals("calendar-auto-schedule", ignoreCase = true) }
        }
    }

    /**
     * Attach a file to an existing event, the RFC 8607 way (§4.1).
     *
     * ## What the server does with this, and why it is a POST and not a PUT
     * The bytes are handed to the server, which stores them somewhere of its choosing, invents a
     * managed id for them, and rewrites the event's iCalendar to carry a new `ATTACH` line pointing
     * at them. The client never edits the event: doing this as "download event, add ATTACH, PUT it
     * back" is the same operation with a lost-update race in the middle, which is precisely what the
     * spec exists to remove.
     *
     * ## 🔴 [fileName] is put into a header, so it is sanitised here and not by the caller
     * `Content-Disposition` is how the name travels, and a name carrying a quote or a newline is a
     * header injection waiting for the one caller who forgot. Anything outside a conservative set is
     * dropped rather than escaped, and an empty result becomes [FALLBACK_ATTACHMENT_NAME]: a file
     * named something odd is a cosmetic problem, a request with an injected header is not.
     *
     * [recurrenceId] attaches to a single instance of a repeating event rather than the series, and
     * null means the series, which is what almost every caller wants.
     */
    suspend fun addManagedAttachment(
        objectUrl: String,
        credentials: DavCredentials,
        fileName: String,
        contentType: String,
        bytes: ByteArray,
        recurrenceId: String? = null,
    ): DavManagedAttachment = withContext(Dispatchers.IO) {
        if (bytes.size > MAX_DOWNLOAD_BYTES) {
            throw DavException("Attachment is too large (${bytes.size} bytes)")
        }
        val target = actionUrl(objectUrl, ACTION_ADD, recurrenceId = recurrenceId)
        val media = contentType.toMediaTypeOrFallback()
        val request = Request.Builder()
            .url(target)
            .post(bytes.toRequestBody(media))
            .header("Content-Disposition", "attachment;filename=\"${safeFileName(fileName)}\"")
            .header("Authorization", credentials.authorizationHeader())
            .build()
        call(request).use { response ->
            if (!response.isSuccessful) throw DavException(errorFor(response), response.code)
            // 🔴 The managed id is the whole point of the round trip: without it the attachment
            // cannot be removed or replaced later, so a server that answers 2xx without one has
            // done something this client cannot represent, and saying so beats storing a blank.
            val managedId = response.header("Cal-Managed-ID")?.trim()?.takeIf { it.isNotBlank() }
                ?: throw DavException("Server accepted the attachment but returned no Cal-Managed-ID")
            DavManagedAttachment(
                managedId = managedId,
                url = response.header("Location")?.trim()?.takeIf { it.isNotBlank() },
                etag = response.header("ETag")?.trim('"', ' ')?.takeIf { it.isNotBlank() },
            )
        }
    }

    /**
     * Detach a managed attachment from an event (RFC 8607 §4.3).
     *
     * Returns the event's new etag when the server offered one. ⚠️ Null is not a failure, for the
     * reason written on [create]: a server may legitimately answer 204 with nothing to say about
     * the version, and the next sync settles it.
     */
    suspend fun removeManagedAttachment(
        objectUrl: String,
        credentials: DavCredentials,
        managedId: String,
        recurrenceId: String? = null,
    ): String? = withContext(Dispatchers.IO) {
        val target = actionUrl(objectUrl, ACTION_REMOVE, managedId = managedId, recurrenceId = recurrenceId)
        val request = Request.Builder()
            .url(target)
            .post(ByteArray(0).toRequestBody(null))
            .header("Authorization", credentials.authorizationHeader())
            .build()
        call(request).use { response ->
            if (!response.isSuccessful) throw DavException(errorFor(response), response.code)
            response.header("ETag")?.trim('"', ' ')?.takeIf { it.isNotBlank() }
        }
    }

    /** The event URL carrying the RFC 8607 query string for [action]. */
    private fun actionUrl(
        objectUrl: String,
        action: String,
        managedId: String? = null,
        recurrenceId: String? = null,
    ): HttpUrl {
        val base = objectUrl.toHttpUrlOrNull() ?: throw DavException("Bad event URL: $objectUrl")
        return base.newBuilder()
            .addQueryParameter("action", action)
            .apply {
                if (managedId != null) addQueryParameter("managed-id", managedId)
                if (recurrenceId != null) addQueryParameter("rid", recurrenceId)
            }
            .build()
    }

    /**
     * Whether [target] may be sent this account's password. See the 🔴 on [fetch].
     *
     * Its own function because it is the security decision in this class that is worth testing on
     * its own, without a TLS-terminating test server in the way. [ownServer] goes through [baseUrl]
     * because the stored value may be a bare domain or a full URL, and the comparison has to be
     * host against whole host: `gridlink.me` matches, `evil-gridlink.me` must not.
     */
    internal fun trusts(target: HttpUrl, ownServer: String?): Boolean {
        if (!target.isHttps) return false
        val ownHost = ownServer?.takeIf { it.isNotBlank() }
            ?.let { runCatching { baseUrl(it).host }.getOrNull() } ?: return false
        return target.host.equals(ownHost, ignoreCase = true)
    }

    private suspend fun read(
        url: HttpUrl,
        credentials: DavCredentials,
        kind: DavKind,
        token: String?,
        fullResync: Boolean,
    ): DavSyncResult {
        val body = buildString {
            append("""<?xml version="1.0" encoding="utf-8"?>""")
            append("""<D:sync-collection xmlns:D="DAV:" xmlns:${kind.prefix}="${kind.namespace}">""")
            append("<D:sync-token>").append(token.orEmpty().xmlEscaped()).append("</D:sync-token>")
            append("<D:sync-level>1</D:sync-level>")
            append("<D:prop><D:getetag/><${kind.prefix}:${kind.dataElement}/></D:prop>")
            append("</D:sync-collection>")
        }
        val result = report(url, credentials, body)

        val changed = ArrayList<DavItem>()
        val removed = ArrayList<String>()
        var truncated = false
        for (response in result.responses) {
            when {
                // The 507 lands on the COLLECTION's own href, not on an item, and it means the
                // listing above it was cut short. Treated as "this delta is incomplete", never as
                // a deleted resource, which is what its 4xx-shaped sibling statuses mean.
                response.status?.contains(" 507") == true -> truncated = true
                response.isRemoved -> removed += response.href
                response.isType(COLLECTION_RESOURCE_TYPE) || samePath(url, response.href) -> Unit
                else -> changed += DavItem(
                    href = response.href,
                    etag = response.prop(PropKey.GET_ETAG)?.trim('"', ' '),
                    data = response.prop(kind.dataProp),
                )
            }
        }

        // A truncated response's token describes more than arrived. Returning null discards it, so
        // the next sync starts over rather than resuming from a point that was never reached.
        return DavSyncResult(
            changed = changed,
            removed = removed,
            token = if (truncated) null else result.syncToken,
            fullResync = fullResync || truncated,
        )
    }

    /**
     * Recover when a `sync-collection` 207 response omits item bodies or (on Open-Xchange virtual
     * Birthdays and subscribed webcal feeds) returns 207 with 0 items on an initial sync instead
     * of refusing the REPORT with 400/405/501.
     */
    private fun reconcileSyncRead(
        url: HttpUrl,
        credentials: DavCredentials,
        kind: DavKind,
        token: String?,
        knownEtags: Map<String, String?>,
        initial: DavSyncResult,
    ): DavSyncResult {
        val isFirstSync = token == null && knownEtags.isEmpty()
        val missingBodies = initial.changed.any { it.data == null }
        if (isFirstSync && (initial.changed.isEmpty() || missingBodies)) {
            val fallback = readByDiff(url, credentials, kind, knownEtags)
            return if (fallback.changed.isNotEmpty()) fallback else initial
        }
        if (!missingBodies) return initial
        return initial.copy(changed = hydrateMissingBodies(url, credentials, kind, initial.changed))
    }

    private fun hydrateMissingBodies(
        url: HttpUrl,
        credentials: DavCredentials,
        kind: DavKind,
        items: List<DavItem>,
    ): List<DavItem> {
        val missing = items.filter { it.data == null }.map { it.href }
        if (missing.isEmpty()) return items
        val fetched = missing.chunked(MULTIGET_BATCH)
            .flatMap { batch -> fetchBatch(url, credentials, kind, batch) }
            .associateBy { it.href }
        return items.map { item -> if (item.data != null) item else fetched[item.href] ?: item }
    }

    private fun samePath(collectionUrl: HttpUrl, href: String): Boolean {
        val resolvedPath = runCatching { resolve(collectionUrl, href).encodedPath }.getOrDefault(href)
        return resolvedPath.trimEnd('/').equals(collectionUrl.encodedPath.trimEnd('/'), ignoreCase = true)
    }

    /**
     * Read a collection without the sync-collection REPORT: list it with PROPFIND, diff the
     * etags against [knownEtags], and download only what is new or changed.
     *
     * The fallback for servers that do not implement RFC 6578, which is a large and legitimate
     * class (SmarterMail answers the REPORT 400). The listing is one request carrying no
     * bodies, so a sync where nothing changed costs exactly that, however large the collection
     * is. Downloads go through multiget in batches; a server that refuses multiget as well is
     * served one GET per item, which is the floor every DAV server implements.
     *
     * The result is a delta, not a full resync: [DavSyncResult.removed] names the cached hrefs
     * the listing no longer contains, and the token is null, so the next sync tries the REPORT
     * again first in case the server has learned it since.
     */
    private fun readByDiff(
        url: HttpUrl,
        credentials: DavCredentials,
        kind: DavKind,
        knownEtags: Map<String, String?>,
    ): DavSyncResult {
        val listing = propfind(
            url = url,
            credentials = credentials,
            depth = 1,
            props = listOf(PropKey.GET_ETAG),
            includeResourceType = true,
        )
        val onServer = LinkedHashMap<String, String?>()
        for (response in listing.responses) {
            // The listing names the collection itself and anything nested under it. Only plain
            // members are items; a collection in the listing has no card or event body to fetch.
            if (response.isType(COLLECTION_RESOURCE_TYPE) || samePath(url, response.href)) continue
            onServer[response.href] = response.prop(PropKey.GET_ETAG)?.trim('"', ' ')
        }
        val removed = knownEtags.keys.filter { it !in onServer }
        val toFetch = onServer.filter { (href, etag) ->
            href !in knownEtags || etag == null || knownEtags[href] != etag
        }.keys.toList()
        val changed = ArrayList<DavItem>()
        for (batch in toFetch.chunked(MULTIGET_BATCH)) {
            changed += fetchBatch(url, credentials, kind, batch)
        }
        return DavSyncResult(
            changed = changed,
            removed = removed,
            token = null,
            fullResync = false,
        )
    }

    /**
     * Download [hrefs] of one collection in a single multiget REPORT.
     *
     * A server can implement multiget without sync-collection (it is the older mechanism), but
     * one that refuses this REPORT too (400, 405, 501) gets plain GETs for the batch instead.
     * If multiget answers 207 with null item bodies (seen on virtual/subscribed collections),
     * missing bodies fall back to `getText` or a `calendar-query` REPORT.
     */
    private fun fetchBatch(
        url: HttpUrl,
        credentials: DavCredentials,
        kind: DavKind,
        hrefs: List<String>,
    ): List<DavItem> {
        val body = buildString {
            append("""<?xml version="1.0" encoding="utf-8"?>""")
            append("<${kind.prefix}:${kind.multigetElement} ")
            append("""xmlns:D="DAV:" xmlns:${kind.prefix}="${kind.namespace}">""")
            append("<D:prop><D:getetag/><${kind.prefix}:${kind.dataElement}/></D:prop>")
            hrefs.forEach { append("<D:href>").append(it.xmlEscaped()).append("</D:href>") }
            append("</${kind.prefix}:${kind.multigetElement}>")
        }
        val result = try {
            report(url, credentials, body)
        } catch (e: DavException) {
            if (e.code !in SYNC_REPORT_REFUSALS) throw e
            return fetchIndividually(url, credentials, kind, hrefs)
        }
        val parsed = result.responses
            .filter { !it.isRemoved && !samePath(url, it.href) }
            .map { response ->
                DavItem(
                    href = response.href,
                    etag = response.prop(PropKey.GET_ETAG)?.trim('"', ' '),
                    data = response.prop(kind.dataProp),
                )
            }
        if (parsed.none { it.data == null }) return parsed
        return hydrateMultigetNulls(url, credentials, kind, parsed)
    }

    private fun fetchIndividually(
        url: HttpUrl,
        credentials: DavCredentials,
        kind: DavKind,
        hrefs: List<String>,
    ): List<DavItem> {
        var queriedFallback: Map<String, DavItem>? = null
        return hrefs.mapNotNull { href ->
            try {
                val (data, headerEtag) = getText(resolve(url, href), credentials)
                DavItem(href = href, etag = headerEtag, data = data)
            } catch (e: DavException) {
                if (kind != DavKind.CALENDAR) throw e
                val queried = queriedFallback ?: queryAllCalendarItems(url, credentials).also { queriedFallback = it }
                queried[href] ?: throw e
            }
        }
    }

    private fun hydrateMultigetNulls(
        url: HttpUrl,
        credentials: DavCredentials,
        kind: DavKind,
        items: List<DavItem>,
    ): List<DavItem> {
        var queriedFallback: Map<String, DavItem>? = null
        return items.map { item ->
            if (item.data != null) {
                item
            } else {
                val viaGet = runCatching { getText(resolve(url, item.href), credentials) }.getOrNull()
                if (viaGet != null) {
                    DavItem(href = item.href, etag = viaGet.second ?: item.etag, data = viaGet.first)
                } else if (kind == DavKind.CALENDAR) {
                    val queried = queriedFallback
                        ?: queryAllCalendarItems(url, credentials).also { queriedFallback = it }
                    queried[item.href] ?: item
                } else {
                    item
                }
            }
        }
    }

    /** Fallback `calendar-query` REPORT fetching `<D:getetag/>` and `<C:calendar-data/>` for virtual feeds. */
    private fun queryAllCalendarItems(url: HttpUrl, credentials: DavCredentials): Map<String, DavItem> {
        val body = buildString {
            append("""<?xml version="1.0" encoding="utf-8"?>""")
            append("""<C:calendar-query xmlns:D="DAV:" xmlns:C="${DavKind.CALENDAR.namespace}">""")
            append("<D:prop><D:getetag/><C:calendar-data/></D:prop>")
            append("""<C:filter><C:comp-filter name="VCALENDAR"/></C:filter>""")
            append("</C:calendar-query>")
        }
        val result = runCatching { report(url, credentials, body) }.getOrNull() ?: return emptyMap()
        return result.responses
            .filter { !it.isRemoved && !it.isType(COLLECTION_RESOURCE_TYPE) && !samePath(url, it.href) }
            .map { response ->
                DavItem(
                    href = response.href,
                    etag = response.prop(PropKey.GET_ETAG)?.trim('"', ' '),
                    data = response.prop(PropKey.CALENDAR_DATA),
                )
            }
            .filter { it.data != null }
            .associateBy { it.href }
    }

    /** GET one item's text and its etag, under the same redirect rules as every DAV call. */
    private fun getText(url: HttpUrl, credentials: DavCredentials): Pair<String, String?> {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", credentials.authorizationHeader())
            .build()
        call(request).use { response ->
            if (!response.isSuccessful) throw DavException(errorFor(response), response.code)
            val stream = response.body?.byteStream()
                ?: throw DavException("Empty response from $url", response.code)
            val bytes = LimitedInputStream(stream, MultiStatus.MAX_BODY_BYTES).readBytes()
            val etag = response.header("ETag")?.trim('"', ' ')?.takeIf { it.isNotBlank() }
            return String(bytes, Charsets.UTF_8) to etag
        }
    }

    // ---- Requests --------------------------------------------------------------------------

    private fun propfind(
        url: HttpUrl,
        credentials: DavCredentials,
        depth: Int,
        props: List<PropKey>,
        includeResourceType: Boolean = false,
    ): MultiStatusResult = propfindTracked(url, credentials, depth, props, includeResourceType).first

    /**
     * [propfind], plus the URL the answer actually came from: after a redirect that is the
     * redirect's target, and the hrefs in the answer are paths on that host (see [discover]).
     */
    private fun propfindTracked(
        url: HttpUrl,
        credentials: DavCredentials,
        depth: Int,
        props: List<PropKey>,
        includeResourceType: Boolean = false,
    ): Pair<MultiStatusResult, HttpUrl> {
        val namespaces = props.map { it.namespace }.toMutableSet()
        namespaces += "DAV:"
        val prefixes = namespaces.filter { it != "DAV:" }.withIndex().associate { (i, ns) ->
            ns to "N$i"
        }
        val body = buildString {
            append("""<?xml version="1.0" encoding="utf-8"?>""")
            append("""<D:propfind xmlns:D="DAV:"""")
            prefixes.forEach { (ns, prefix) -> append(""" xmlns:$prefix="$ns"""") }
            append("><D:prop>")
            if (includeResourceType) append("<D:resourcetype/>")
            props.forEach { key ->
                val prefix = if (key.namespace == "DAV:") "D" else prefixes.getValue(key.namespace)
                append("<$prefix:${key.local}/>")
            }
            append("</D:prop></D:propfind>")
        }
        return executeTracked(
            Request.Builder()
                .url(url)
                .method("PROPFIND", body.toRequestBody(XML))
                .header("Depth", depth.toString())
                .header("Authorization", credentials.authorizationHeader())
                .build(),
        )
    }

    private fun report(
        url: HttpUrl,
        credentials: DavCredentials,
        body: String,
    ): MultiStatusResult = execute(
        Request.Builder()
            .url(url)
            .method("REPORT", body.toRequestBody(XML))
            .header("Depth", "1")
            .header("Authorization", credentials.authorizationHeader())
            .build(),
    )

    /**
     * Execute a DAV request, following redirects by hand.
     *
     * ## 🔴 okhttp must not follow these itself
     * okhttp follows a redirect to a different host but drops the `Authorization` header on the
     * way, as an anti-leak measure. Discovery is the one place that cannot live with that: the
     * whole point of `/.well-known/carddav` is that it 301s to the host the collections really
     * live on, and that hop crosses hosts by design (a domain redirecting to its provider's
     * server). Letting okhttp follow it delivers an anonymous PROPFIND, the server answers 401,
     * and the user is told their password is wrong when it is not. So the client is built with
     * following off, and this loop re-issues the request with its headers intact.
     *
     * The guards okhttp provided are kept: at most [MAX_REDIRECTS] hops, and a hop that would
     * downgrade https to http is not followed (the redirect response is handed back and the
     * caller reports it as the failure it is), so the password never goes on the wire in clear.
     * Method handling matches okhttp's: 303, and 301/302 for POST, become a bodyless GET; every
     * other request is re-sent as it was, because PROPFIND and REPORT are the requests discovery
     * is made of and a GET in their place is meaningless.
     *
     * [fetch] does not come through here: it addresses URLs out of strangers' invitations, and
     * for those, losing the header on a host change is the safe direction.
     */
    private fun call(request: Request): Response {
        var current = request
        var hops = 0
        while (true) {
            val response = http.newCall(current).execute()
            val location = response.header("Location")
            if (response.code !in REDIRECT_CODES || location == null || hops == MAX_REDIRECTS) {
                return response
            }
            val target = current.url.resolve(location)
            if (target == null || (current.url.isHttps && !target.isHttps)) return response
            response.close()
            hops++
            current = redirectRequest(current, target, response.code)
        }
    }

    /** [request] re-addressed to [target] after a redirect with [code]. See [call]. */
    private fun redirectRequest(request: Request, target: HttpUrl, code: Int): Request {
        val builder = request.newBuilder().url(target)
        val becomesGet = code == HTTP_SEE_OTHER ||
            ((code == HTTP_MOVED_PERMANENTLY || code == HTTP_FOUND) && request.method == "POST")
        if (becomesGet) {
            builder.method("GET", null)
            builder.removeHeader("Content-Type")
            builder.removeHeader("Content-Length")
        } else {
            builder.method(request.method, request.body)
        }
        // The password follows a host change only off a `/.well-known/` path, the one hop that
        // crosses hosts by design. Anywhere else a cross-host redirect is a server pointing the
        // client at a third party, and the credential stays home: the request goes on without it
        // and the other host's 401 is the failure the user sees (okhttp's own rule, kept).
        val crossesHost = !target.host.equals(request.url.host, ignoreCase = true)
        if (crossesHost && !request.url.encodedPath.startsWith(WELL_KNOWN_PREFIX)) {
            builder.removeHeader("Authorization")
        }
        return builder.build()
    }

    private fun execute(request: Request): MultiStatusResult = executeTracked(request).first

    /** [execute], plus the URL of the request that was ultimately answered. */
    private fun executeTracked(request: Request): Pair<MultiStatusResult, HttpUrl> =
        call(request).use { response ->
            if (!response.isSuccessful) throw DavException(errorFor(response), response.code)
            val stream = response.body?.byteStream()
                ?: throw DavException("Empty response from ${request.url}", response.code)
            // Guarded rather than trusted: Content-Length is advisory and a chunked response has
            // none at all, so the cap is also enforced while reading (see LimitedInputStream).
            val declared = response.body?.contentLength() ?: -1
            if (declared > MultiStatus.MAX_BODY_BYTES) {
                throw DavException("Response too large ($declared bytes)", response.code)
            }
            val parsed = try {
                MultiStatus.parse(LimitedInputStream(stream, MultiStatus.MAX_BODY_BYTES))
            } catch (e: SAXException) {
                // A web page where DAV was expected: a login page, or the site's front page.
                throw DavException("${response.request.url} did not answer with calendar data", response.code, e)
            }
            parsed to response.request.url
        }

    /**
     * The message a failure carries. The status line is included because the three codes that
     * matter here mean genuinely different things (401 wrong credentials, 403/409 stale token,
     * 404 collection gone) and a caller that cannot tell them apart cannot recover from any.
     */
    private fun errorFor(response: Response): String =
        "DAV ${response.code} ${response.message} for ${response.request.url}"

    // ---- URLs ------------------------------------------------------------------------------

    /**
     * Turn whatever a user typed into a base URL. A bare host means HTTPS: this carries a password
     * on every request, and silently accepting `http://` because someone omitted a scheme would
     * put that password on the wire in clear.
     */
    private fun baseUrl(serverUrl: String): HttpUrl {
        val trimmed = serverUrl.trim().trimEnd('/')
        val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
        return withScheme.toHttpUrlOrNull() ?: throw DavException("Bad server URL: $serverUrl")
    }

    /**
     * The absolute URL of one object in a collection, or null when it cannot have one.
     *
     * The managed-attachment calls take an absolute URL, and the caller holds a collection URL and
     * an href, which is how every other write in this class is addressed. Doing the join here keeps
     * [resolve]'s percent-encoding rule in the one place that knows it.
     *
     * Null rather than an exception when the collection URL is not a URL at all: a row synced over
     * JMAP is filed under a synthetic key like `jmap:calendar/b`, which is a legitimate state and
     * simply means this event has no CalDAV address to send an attachment action to.
     *
     * ## ⚠️ A non-null answer does NOT mean the event has a CalDAV address
     * Only the COLLECTION is checked here, and a JMAP calendar can be sitting on a DAV collection
     * url on purpose (it adopts one so the system-calendar mirror does not churn). Its events still
     * carry synthetic hrefs, and joining the two produces a well-formed URL for an event that does
     * not exist, which the server answers 404 to. Callers that need "is this event addressable"
     * must test the HREF; the repository does, in `attachmentTarget`.
     */
    fun objectUrl(collectionUrl: String, href: String): String? {
        val collection = collectionUrl.toHttpUrlOrNull() ?: return null
        return runCatching { resolve(collection, href).toString() }.getOrNull()
    }

    /**
     * The CalDAV URL of the event carrying [uid] in [collectionUrl], or null when the server has no
     * such event.
     *
     * ## Why this exists: JMAP events have no path, and RFC 8607 needs one
     * An event synced over JMAP is filed under a synthetic key, so [objectUrl] cannot build an
     * address for it (see the warning on that function). But the event is usually sitting in the
     * very same store the CalDAV endpoint serves, under a path only the server knows. A
     * `calendar-query` REPORT (RFC 4791 §7.8.6) filtered on UID is how a client asks for that path
     * without knowing it, and UID is the one identifier both protocols agree on.
     *
     * ⚠️ Null covers three different situations on purpose: no match, a server that does not
     * implement `calendar-query`, and a collection URL that is one of this app's own synthetic keys.
     * The caller has one thing to do about any of them, which is to leave the affordance hidden.
     *
     * 🔴 Only the FIRST match is returned. A UID is unique within a calendar per RFC 4791 §4.1, so a
     * second response means either overrides of the same repeating event (which live in one file at
     * one path anyway) or a server whose data is already inconsistent. Picking one and moving on
     * beats refusing over a duplicate the user cannot see or fix.
     */
    suspend fun findEventUrl(
        collectionUrl: String,
        credentials: DavCredentials,
        uid: String,
    ): String? = withContext(Dispatchers.IO) {
        if (uid.isBlank()) return@withContext null
        val url = collectionUrl.toHttpUrlOrNull() ?: return@withContext null
        val body = buildString {
            append("""<?xml version="1.0" encoding="utf-8"?>""")
            append("""<C:calendar-query xmlns:D="DAV:" xmlns:C="${DavKind.CALENDAR.namespace}">""")
            // getetag, not the calendar data: the answer wanted is the href, which every response
            // carries anyway, and asking for the body would download the whole event to read its
            // address.
            append("<D:prop><D:getetag/></D:prop>")
            append("""<C:filter><C:comp-filter name="VCALENDAR"><C:comp-filter name="VEVENT">""")
            append("""<C:prop-filter name="UID"><C:text-match collation="i;octet">""")
            append(uid.xmlEscaped())
            append("</C:text-match></C:prop-filter>")
            append("</C:comp-filter></C:comp-filter></C:filter>")
            append("</C:calendar-query>")
        }
        val result = runCatching { report(url, credentials, body) }.getOrNull()
            ?: return@withContext null
        val collectionPath = url.encodedPath.trimEnd('/')
        result.responses
            .firstOrNull { response ->
                // The collection's own href appears in some servers' answers. It is not an event,
                // and POSTing an attachment to a calendar rather than to an appointment is the kind
                // of mistake that only shows up on someone else's device.
                val path = response.href.trimEnd('/')
                !response.isRemoved && path.isNotBlank() && !path.equals(collectionPath, ignoreCase = true)
            }
            ?.let { runCatching { resolve(url, it.href).toString() }.getOrNull() }
    }

    /**
     * Resolve a server-supplied href against [base].
     *
     * 🔴 The href arrives percent-DECODED from [MultiStatus], so it is re-encoded here rather than
     * pasted in. Handing okhttp a raw `tate@gridlink.me` path segment produces a URL the server
     * answers 404 to, and the failure looks like a missing collection rather than a mangled path.
     */
    internal fun resolve(base: HttpUrl, href: String): HttpUrl {
        if ("://" in href) {
            return href.toHttpUrlOrNull() ?: throw DavException("Bad href: $href")
        }
        val builder = base.newBuilder()
        if (href.startsWith("/")) {
            builder.encodedPath("/")
        }
        href.trim('/').split('/').filter { it.isNotEmpty() }.forEach(builder::addPathSegment)
        // Collections are identified by a trailing slash and servers are entitled to care.
        if (href.endsWith("/")) builder.addPathSegment("")
        return builder.build()
    }

    companion object {
        private val XML = "application/xml; charset=utf-8".toMediaType()

        /** An item the server does not have. [delete] treats it as the outcome it asked for. */
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_GONE = 410

        /** The smallest question a DAV server can be asked about one item. */
        private const val ETAG_PROPFIND =
            """<?xml version="1.0" encoding="utf-8"?>""" +
                """<D:propfind xmlns:D="DAV:"><D:prop><D:getetag/></D:prop></D:propfind>"""

        /** A per-property answer, which PROPPATCH gives even when it refused a property. */
        private const val HTTP_MULTI_STATUS = 207

        /** The first status of 300 or above inside a PROPPATCH multistatus, else null. */
        private val PROPSTAT_STATUS = Regex("""status>\s*HTTP/\d(?:\.\d)?\s+(\d{3})""")

        private const val HTTP_MOVED_PERMANENTLY = 301
        private const val HTTP_FOUND = 302
        private const val HTTP_SEE_OTHER = 303
        private const val HTTP_REFUSAL_FLOOR = 300
        private val MOVE_UNSUPPORTED_CODES = setOf(403, 405, 501, 502)

        internal fun refusedPropstat(body: String): Int? = PROPSTAT_STATUS.findAll(body)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .firstOrNull { it >= HTTP_REFUSAL_FLOOR }

        /**
         * The answers to a [move] that mean "this server does not move items between collections",
         * as opposed to "this move failed": Method Not Allowed, Not Implemented, Bad Gateway (RFC 4918
         * section 9.9.4, the destination is on another server or collection the server will not
         * write to) and Forbidden (the same, on servers that answer that way).
         */
        fun moveUnsupported(code: Int?): Boolean = code in MOVE_UNSUPPORTED_CODES

        /** Redirect hops [call] follows before handing the last response back unfollowed. */
        private const val MAX_REDIRECTS = 5

        /** The statuses that carry a `Location` worth following. */
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        /** The RFC 6764 discovery paths, the only place a redirect may carry the password across hosts. */
        private const val WELL_KNOWN_PREFIX = "/.well-known/"

        /**
         * The answers that mean "no sync-collection here" rather than "this sync failed":
         * RFC 6578 is optional, and servers without it refuse the REPORT itself.
         */
        private val SYNC_REPORT_REFUSALS = setOf(400, 405, 501)

        /** A member of a listing that is itself a collection, as [DavResponse.resourceTypes] spells it. */
        private const val COLLECTION_RESOURCE_TYPE = "DAV:|collection"

        /** Subscribed webcal feed resource type advertised by Open-Xchange, SabreDAV/Nextcloud, and CalendarServer. */
        private const val SUBSCRIBED_CALENDAR_TYPE = "http://calendarserver.org/ns/|subscribed"

        /** Items per multiget REPORT in the fallback sync. */
        private const val MULTIGET_BATCH = 50

        /** The RFC 8607 §5.1 capability token, as it appears in a `DAV:` response header. */
        internal const val MANAGED_ATTACHMENTS_TOKEN = "calendar-managed-attachments"

        private const val ACTION_ADD = "attachment-add"
        private const val ACTION_REMOVE = "attachment-remove"

        /** What an attachment is called when its real name survives [safeFileName] as nothing. */
        internal const val FALLBACK_ATTACHMENT_NAME = "attachment"

        /**
         * A file name safe to place inside a quoted `Content-Disposition` header.
         *
         * 🔴 An allowlist, not an escape. Quotes, backslashes, CR and LF are the injection, but a
         * filter written as "remove those four" is one that has to be revisited every time somebody
         * learns a new thing headers do. Keeping letters, digits and a short list of punctuation
         * cannot be wrong in that direction, and the cost is a file called `résumé.pdf` arriving as
         * `rsum.pdf`, which is visible, harmless, and fixable by renaming.
         *
         * ⚠️ Path separators go too. RFC 8607 says the name is a name, and a server that took
         * `../../x` literally is one this client should not have handed the opportunity to.
         */
        internal fun safeFileName(name: String): String = name
            .trim()
            .map { if (it.isLetterOrDigit() || it in FILENAME_PUNCTUATION) it else '_' }
            .joinToString("")
            .trim('_', '.')
            .take(MAX_FILENAME_CHARS)
            .ifBlank { FALLBACK_ATTACHMENT_NAME }

        private const val FILENAME_PUNCTUATION = ".-_ ()[]+"
        private const val MAX_FILENAME_CHARS = 120

        /**
         * The declared type, or `application/octet-stream` when it is not a type at all.
         *
         * The string comes from whatever the phone said about a file the user picked, and okhttp
         * throws on a malformed one. Refusing to attach a file because Android described it oddly is
         * the wrong trade: octet-stream is the honest "bytes, unknown", and the server is free to
         * sniff.
         */
        private fun String.toMediaTypeOrFallback() =
            trim().toMediaTypeOrNull() ?: OCTET_STREAM

        private val OCTET_STREAM = "application/octet-stream".toMediaType()

        /**
         * The most a single attachment may be. Held to the same 24 MB as a sync body: the bytes are
         * read whole into memory before being handed to a viewer, and a phone that OOMs on somebody
         * else's badly attached video has lost the user their draft as well as the download.
         */
        const val MAX_DOWNLOAD_BYTES = 24L * 1024 * 1024

        /**
         * The HTTP client this was written against.
         *
         * Redirects must be followed: the whole point of `/.well-known/caldav` is that it 301s to
         * wherever the collections really live. They are followed by [call] rather than by okhttp,
         * because okhttp drops the `Authorization` header when a redirect changes host and the
         * well-known hop crosses hosts by design; both follow switches are therefore off here,
         * and [call] keeps the one guard that mattered, refusing an HTTPS→HTTP downgrade so the
         * password never goes on the wire in clear.
         *
         * The read timeout is generous because a first sync of a large calendar is one response.
         */
        internal fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        private fun String.xmlEscaped(): String = this
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
    }
}
