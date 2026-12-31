package app.gridlink.ui.gridlink

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import app.gridlink.ui.gridlink.GridlinkSampleContacts.GridlinkContact
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Live state of an open composer sitting across activity recreations (fold/unfold, screen rotation)
 * and process death.
 *
 * Neither activity declares `configChanges`, so folding or rotating a device recreates
 * `MainActivity`. Holding both whether the composer is open ([GridlinkComposeRequest]) and its live
 * edit buffer ([LiveComposeEdits]) inside an Activity/NavBackStackEntry-scoped [ViewModel] backed
 * by [SavedStateHandle] keeps the composer open with the user's exact typed text, caret selection,
 * formatting spans, inline pictures, attachments, recipients, HTML signature state, and schedule
 * sheet intact until the user explicitly closes, sends, or schedules the draft.
 */
@Immutable
data class LiveComposeEdits(
    val sessionNonce: Long,
    val from: GridlinkFrom? = null,
    val recipients: List<GridlinkContact> = emptyList(),
    val toInput: String = "",
    val toSelectionStart: Int = toInput.length,
    val toSelectionEnd: Int = toInput.length,
    val cc: List<GridlinkContact> = emptyList(),
    val ccInput: String = "",
    val bcc: List<GridlinkContact> = emptyList(),
    val bccInput: String = "",
    /** The CC line is showing (it stays open while empty once the user asked for it). */
    val ccBccOpen: Boolean = false,
    val bccOpen: Boolean = false,
    val subject: String = "",
    val subjectSelectionStart: Int = subject.length,
    val subjectSelectionEnd: Int = subject.length,
    val bodyText: String = "",
    val bodySelectionStart: Int = bodyText.length,
    val bodySelectionEnd: Int = bodyText.length,
    val bodySpans: List<GridlinkSpan> = emptyList(),
    val pictures: List<GridlinkPicture> = emptyList(),
    val attachments: List<GridlinkAttachment> = emptyList(),
    val omitHtmlSignature: Boolean = false,
    /** The quoted original as the writer changed it, or null while it stands as it came. */
    val quoteText: String? = null,
    val seededSignature: String? = null,
    val signatureEvaluated: Boolean = false,
    val focused: GridlinkComposeField = GridlinkComposeField.TO,
    val scheduling: Boolean = false,
) {
    companion object {
        fun fromRequest(sessionNonce: Long, request: GridlinkComposeRequest): LiveComposeEdits {
            val draft = request.draft
            return LiveComposeEdits(
                sessionNonce = sessionNonce,
                from = draft.from,
                recipients = draft.recipients,
                toInput = draft.recipientQuery,
                toSelectionStart = draft.recipientQuery.length,
                toSelectionEnd = draft.recipientQuery.length,
                cc = draft.cc,
                ccBccOpen = draft.cc.isNotEmpty(),
                bcc = draft.bcc,
                bccOpen = draft.bcc.isNotEmpty(),
                subject = draft.subject,
                subjectSelectionStart = draft.subject.length,
                subjectSelectionEnd = draft.subject.length,
                bodyText = draft.body,
                bodySelectionStart = draft.body.length,
                bodySelectionEnd = draft.body.length,
                bodySpans = draft.bodySpans,
                pictures = draft.pictures,
                attachments = draft.attachments,
                omitHtmlSignature = draft.omitHtmlSignature,
                seededSignature = null,
                signatureEvaluated = draft.draftEmailId != null,
                focused = request.focus,
                scheduling = request.scheduling,
            )
        }
    }
}

/**
 * Coordinates the open [GridlinkComposeRequest] and its [LiveComposeEdits], mirroring every update
 * into [SavedStateHandle] so both survive configuration changes in memory and process death as JSON.
 */
class GridlinkComposeSession(private val savedStateHandle: SavedStateHandle = SavedStateHandle()) {

    var sessionNonce by mutableLongStateOf(savedStateHandle.get<Long>(KEY_NONCE) ?: 0L)
        private set

    var composing by mutableStateOf(
        savedStateHandle.get<String>(KEY_REQUEST)?.let(GridlinkComposeSessionCodec::decodeRequest),
    )
        private set

    var liveEdits: LiveComposeEdits? =
        savedStateHandle.get<String>(KEY_EDITS)?.let(GridlinkComposeSessionCodec::decodeEdits)
        private set

    /**
     * Seeds [initialCompose] at most once per saved-state lifecycle, so deep-link / gallery
     * launches open on frame one without re-opening after the user closes and rotates.
     */
    fun seedInitialIfNeeded(initialCompose: GridlinkComposeRequest?) {
        if (initialCompose == null) return
        if (savedStateHandle.get<Boolean>(KEY_INITIAL_SEEDED) == true) return
        savedStateHandle[KEY_INITIAL_SEEDED] = true
        open(initialCompose)
    }

    /** Opens a new compose session with a fresh nonce and seeded edit buffer. */
    fun open(request: GridlinkComposeRequest) {
        val nextNonce = sessionNonce + 1L
        val seeded = LiveComposeEdits.fromRequest(nextNonce, request)
        sessionNonce = nextNonce
        composing = request
        liveEdits = seeded
        savedStateHandle[KEY_NONCE] = nextNonce
        savedStateHandle[KEY_REQUEST] = GridlinkComposeSessionCodec.encodeRequest(request)
        savedStateHandle[KEY_EDITS] = GridlinkComposeSessionCodec.encodeEdits(seeded)
    }

    /**
     * Returns the current [LiveComposeEdits] for this session, or opens a standalone session if
     * [GridlinkComposeScreen] was mounted directly outside [GridlinkRoot].
     */
    fun ensureOpenFor(
        draft: GridlinkComposeDraft,
        initialFocus: GridlinkComposeField,
        initiallyScheduling: Boolean,
    ): LiveComposeEdits {
        val current = composing
        val existingEdits = liveEdits
        if (current != null && current.draft == draft && existingEdits?.sessionNonce == sessionNonce) {
            return existingEdits
        }
        if (current == null || current.draft != draft) {
            open(GridlinkComposeRequest(draft = draft, focus = initialFocus, scheduling = initiallyScheduling))
        }
        return liveEdits ?: LiveComposeEdits.fromRequest(
            sessionNonce = sessionNonce,
            request = GridlinkComposeRequest(draft = draft, focus = initialFocus, scheduling = initiallyScheduling),
        )
    }

    /** Mirrors an edit from the composer into memory and [SavedStateHandle]. */
    fun updateEdits(edits: LiveComposeEdits) {
        // A composer leaving after close/send flushes its last edits; a cleared session keeps none.
        if (edits.sessionNonce != sessionNonce || composing == null) return
        if (edits == liveEdits) return
        liveEdits = edits
        savedStateHandle[KEY_EDITS] = GridlinkComposeSessionCodec.encodeEdits(edits)
    }

    /** Clears the open composer and its saved edits on explicit close, send, or schedule. */
    fun clear() {
        composing = null
        liveEdits = null
        savedStateHandle.remove<String>(KEY_REQUEST)
        savedStateHandle.remove<String>(KEY_EDITS)
    }

    companion object {
        private const val KEY_NONCE = "gridlink_compose_nonce"
        private const val KEY_REQUEST = "gridlink_compose_request"
        private const val KEY_EDITS = "gridlink_compose_edits"
        private const val KEY_INITIAL_SEEDED = "gridlink_compose_initial_seeded"
    }
}

/** ViewModel wrapper holding [GridlinkComposeSession] across `MainActivity` recreation. */
class GridlinkComposeViewModel(savedStateHandle: SavedStateHandle) : ViewModel() {
    val session = GridlinkComposeSession(savedStateHandle)
}

/**
 * Obtains the activity/nav-scoped [GridlinkComposeSession], falling back cleanly to a
 * composition-remembered instance in `@Preview` or headless tests without a `ViewModelStoreOwner`.
 */
@Composable
internal fun rememberGridlinkComposeSession(
    initialCompose: GridlinkComposeRequest? = null,
): GridlinkComposeSession {
    val owner = LocalViewModelStoreOwner.current
    val session = if (owner != null) {
        viewModel<GridlinkComposeViewModel>(viewModelStoreOwner = owner).session
    } else {
        remember { GridlinkComposeSession(SavedStateHandle()) }
    }
    remember(session, initialCompose) {
        session.seedInitialIfNeeded(initialCompose)
        true
    }
    return session
}

/**
 * JSON serializer for [GridlinkComposeRequest] and [LiveComposeEdits], used to persist open drafts
 * into [SavedStateHandle] without coupling UI types to Parcelable or compiler plugins.
 */
internal object GridlinkComposeSessionCodec {

    private val json = Json { ignoreUnknownKeys = true }

    fun encodeRequest(request: GridlinkComposeRequest): String =
        buildJsonObject {
            put("focus", request.focus.name)
            put("scheduling", request.scheduling)
            put("draft", encodeDraft(request.draft))
        }.toString()

    fun decodeRequest(raw: String?): GridlinkComposeRequest? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            val draftObj = obj["draft"]?.jsonObject ?: return@runCatching null
            val focus = obj.string("focus")
                ?.let { name -> GridlinkComposeField.entries.firstOrNull { it.name == name } }
                ?: GridlinkComposeField.TO
            GridlinkComposeRequest(
                draft = decodeDraft(draftObj),
                focus = focus,
                scheduling = obj.bool("scheduling"),
            )
        }.getOrNull()
    }

    fun encodeEdits(edits: LiveComposeEdits): String =
        buildJsonObject {
            put("sessionNonce", edits.sessionNonce)
            put("from", edits.from?.let(::encodeFrom) ?: JsonNull)
            put("recipients", encodeContacts(edits.recipients))
            put("toInput", edits.toInput)
            put("toSelectionStart", edits.toSelectionStart)
            put("toSelectionEnd", edits.toSelectionEnd)
            put("cc", encodeContacts(edits.cc))
            put("ccInput", edits.ccInput)
            put("bcc", encodeContacts(edits.bcc))
            put("bccInput", edits.bccInput)
            put("ccBccOpen", edits.ccBccOpen)
            put("bccOpen", edits.bccOpen)
            put("subject", edits.subject)
            put("subjectSelectionStart", edits.subjectSelectionStart)
            put("subjectSelectionEnd", edits.subjectSelectionEnd)
            put("bodyText", edits.bodyText)
            put("bodySelectionStart", edits.bodySelectionStart)
            put("bodySelectionEnd", edits.bodySelectionEnd)
            put("bodySpans", encodeSpans(edits.bodySpans))
            put("pictures", encodePictures(edits.pictures))
            put("attachments", encodeAttachments(edits.attachments))
            put("omitHtmlSignature", edits.omitHtmlSignature)
            putNullableString("quoteText", edits.quoteText)
            putNullableString("seededSignature", edits.seededSignature)
            put("signatureEvaluated", edits.signatureEvaluated)
            put("focused", edits.focused.name)
            put("scheduling", edits.scheduling)
        }.toString()

    fun decodeEdits(raw: String?): LiveComposeEdits? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            val toInput = obj.string("toInput").orEmpty()
            val subject = obj.string("subject").orEmpty()
            val bodyText = obj.string("bodyText").orEmpty()
            val focused = obj.string("focused")
                ?.let { name -> GridlinkComposeField.entries.firstOrNull { it.name == name } }
                ?: GridlinkComposeField.TO
            LiveComposeEdits(
                sessionNonce = obj["sessionNonce"]?.jsonPrimitive?.longOrNull ?: 0L,
                from = obj.objOrNull("from")?.let(::decodeFrom),
                recipients = decodeContacts(obj.arrayOrNull("recipients")),
                toInput = toInput,
                toSelectionStart = obj.int("toSelectionStart", toInput.length).coerceIn(0, toInput.length),
                toSelectionEnd = obj.int("toSelectionEnd", toInput.length).coerceIn(0, toInput.length),
                cc = decodeContacts(obj.arrayOrNull("cc")),
                ccInput = obj.string("ccInput").orEmpty(),
                bcc = decodeContacts(obj.arrayOrNull("bcc")),
                bccInput = obj.string("bccInput").orEmpty(),
                ccBccOpen = obj.bool("ccBccOpen"),
                bccOpen = obj.bool("bccOpen"),
                subject = subject,
                subjectSelectionStart = obj.int("subjectSelectionStart", subject.length).coerceIn(0, subject.length),
                subjectSelectionEnd = obj.int("subjectSelectionEnd", subject.length).coerceIn(0, subject.length),
                bodyText = bodyText,
                bodySelectionStart = obj.int("bodySelectionStart", bodyText.length).coerceIn(0, bodyText.length),
                bodySelectionEnd = obj.int("bodySelectionEnd", bodyText.length).coerceIn(0, bodyText.length),
                bodySpans = decodeSpans(obj.arrayOrNull("bodySpans")),
                pictures = decodePictures(obj.arrayOrNull("pictures")),
                attachments = decodeAttachments(obj.arrayOrNull("attachments")),
                omitHtmlSignature = obj.bool("omitHtmlSignature"),
                quoteText = obj.nullableString("quoteText"),
                seededSignature = obj.nullableString("seededSignature"),
                signatureEvaluated = obj.bool("signatureEvaluated"),
                focused = focused,
                scheduling = obj.bool("scheduling"),
            )
        }.getOrNull()
    }

    private fun encodeDraft(draft: GridlinkComposeDraft): JsonObject =
        buildJsonObject {
            put("title", draft.title)
            put("recipients", encodeContacts(draft.recipients))
            put("recipientQuery", draft.recipientQuery)
            put("subject", draft.subject)
            put("body", draft.body)
            put("quoted", draft.quoted?.let(::encodeQuote) ?: JsonNull)
            put("attachments", encodeAttachments(draft.attachments))
            putNullableString("draftEmailId", draft.draftEmailId)
            put("bodySpans", encodeSpans(draft.bodySpans))
            put("from", draft.from?.let(::encodeFrom) ?: JsonNull)
            putNullableString("draftAccountId", draft.draftAccountId)
            put("cc", encodeContacts(draft.cc))
            put("bcc", encodeContacts(draft.bcc))
            put("inReplyTo", encodeStrings(draft.inReplyTo))
            put("references", encodeStrings(draft.references))
            put("pictures", encodePictures(draft.pictures))
            putNullableString("signatureHtml", draft.signatureHtml)
            put("omitHtmlSignature", draft.omitHtmlSignature)
        }

    private fun decodeDraft(obj: JsonObject): GridlinkComposeDraft =
        GridlinkComposeDraft(
            title = obj.string("title").orEmpty(),
            recipients = decodeContacts(obj.arrayOrNull("recipients")),
            recipientQuery = obj.string("recipientQuery").orEmpty(),
            subject = obj.string("subject").orEmpty(),
            body = obj.string("body").orEmpty(),
            quoted = obj.objOrNull("quoted")?.let(::decodeQuote),
            attachments = decodeAttachments(obj.arrayOrNull("attachments")),
            draftEmailId = obj.nullableString("draftEmailId"),
            bodySpans = decodeSpans(obj.arrayOrNull("bodySpans")),
            from = obj.objOrNull("from")?.let(::decodeFrom),
            draftAccountId = obj.nullableString("draftAccountId"),
            cc = decodeContacts(obj.arrayOrNull("cc")),
            bcc = decodeContacts(obj.arrayOrNull("bcc")),
            inReplyTo = decodeStrings(obj.arrayOrNull("inReplyTo")),
            references = decodeStrings(obj.arrayOrNull("references")),
            pictures = decodePictures(obj.arrayOrNull("pictures")),
            signatureHtml = obj.nullableString("signatureHtml"),
            omitHtmlSignature = obj.bool("omitHtmlSignature"),
        )

    private fun encodeFrom(from: GridlinkFrom): JsonObject =
        buildJsonObject {
            put("accountId", from.accountId)
            putNullableString("email", from.email)
        }

    private fun decodeFrom(obj: JsonObject): GridlinkFrom =
        GridlinkFrom(
            accountId = obj.string("accountId").orEmpty(),
            email = obj.nullableString("email"),
        )

    private fun encodeQuote(quote: GridlinkQuote): JsonObject =
        buildJsonObject {
            put("attribution", quote.attribution)
            put("html", quote.html)
            put("text", quote.text)
        }

    private fun decodeQuote(obj: JsonObject): GridlinkQuote =
        GridlinkQuote(
            attribution = obj.string("attribution").orEmpty(),
            html = obj.string("html").orEmpty(),
            text = obj.string("text").orEmpty(),
        )

    private fun encodeContacts(items: List<GridlinkContact>): JsonArray =
        buildJsonArray {
            items.forEach { contact ->
                add(
                    buildJsonObject {
                        put("id", contact.id)
                        put("given", contact.given)
                        put("family", contact.family)
                        put("role", contact.role)
                        put("email", contact.email)
                        put("company", contact.company)
                        put("jobTitle", contact.jobTitle)
                        put("note", contact.note)
                        put("emails", encodeStrings(contact.emails))
                        put("phones", encodeStrings(contact.phones))
                        put("addresses", encodeStrings(contact.addresses))
                    },
                )
            }
        }

    private fun decodeContacts(arr: JsonArray?): List<GridlinkContact> =
        arr?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            GridlinkContact(
                id = obj.string("id").orEmpty(),
                given = obj.string("given").orEmpty(),
                family = obj.string("family").orEmpty(),
                role = obj.string("role").orEmpty(),
                email = obj.string("email").orEmpty(),
                emails = decodeStrings(obj.arrayOrNull("emails")),
                phones = decodeStrings(obj.arrayOrNull("phones")),
                addresses = decodeStrings(obj.arrayOrNull("addresses")),
                company = obj.string("company").orEmpty(),
                jobTitle = obj.string("jobTitle").orEmpty(),
                note = obj.string("note").orEmpty(),
            )
        }.orEmpty()

    private fun encodeAttachments(items: List<GridlinkAttachment>): JsonArray =
        buildJsonArray {
            items.forEach { item ->
                add(
                    buildJsonObject {
                        put("name", item.name)
                        put("size", item.size)
                        put("id", item.id)
                        put("removable", item.removable)
                    },
                )
            }
        }

    private fun decodeAttachments(arr: JsonArray?): List<GridlinkAttachment> =
        arr?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            GridlinkAttachment(
                name = obj.string("name").orEmpty(),
                size = obj.string("size").orEmpty(),
                id = obj.string("id").orEmpty(),
                removable = obj.bool("removable"),
            )
        }.orEmpty()

    private fun encodeSpans(items: List<GridlinkSpan>): JsonArray =
        buildJsonArray {
            items.forEach { span ->
                add(
                    buildJsonObject {
                        put("start", span.start)
                        put("end", span.end)
                        put("mark", span.mark.name)
                        put("href", span.href)
                    },
                )
            }
        }

    private fun decodeSpans(arr: JsonArray?): List<GridlinkSpan> =
        arr?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val markName = obj.string("mark") ?: return@mapNotNull null
            val mark = GridlinkMark.entries.firstOrNull { it.name == markName } ?: return@mapNotNull null
            GridlinkSpan(
                start = obj.int("start", 0),
                end = obj.int("end", 0),
                mark = mark,
                href = obj.string("href").orEmpty(),
            )
        }.orEmpty()

    private fun encodePictures(items: List<GridlinkPicture>): JsonArray =
        buildJsonArray {
            items.forEach { pic ->
                add(
                    buildJsonObject {
                        put("cid", pic.cid)
                        put("size", pic.size.name)
                        put("alt", pic.alt)
                        put("sourceWidth", pic.sourceWidth)
                        put("sourceHeight", pic.sourceHeight)
                    },
                )
            }
        }

    private fun decodePictures(arr: JsonArray?): List<GridlinkPicture> =
        arr?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val cid = obj.string("cid") ?: return@mapNotNull null
            val sizeName = obj.string("size")
            val size = GridlinkPictureSize.entries.firstOrNull { it.name == sizeName }
                ?: GRIDLINK_PICTURE_DEFAULT
            GridlinkPicture(
                cid = cid,
                size = size,
                alt = obj.string("alt").orEmpty(),
                sourceWidth = obj.int("sourceWidth", 0),
                sourceHeight = obj.int("sourceHeight", 0),
            )
        }.orEmpty()

    private fun encodeStrings(items: List<String>): JsonArray =
        buildJsonArray { items.forEach { add(JsonPrimitive(it)) } }

    private fun decodeStrings(arr: JsonArray?): List<String> =
        arr?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()

    private fun kotlinx.serialization.json.JsonObjectBuilder.putNullableString(key: String, value: String?) {
        if (value == null) put(key, JsonNull) else put(key, value)
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

    private fun JsonObject.nullableString(key: String): String? =
        when (val el = this[key]) {
            null, is JsonNull -> null
            is JsonPrimitive -> el.contentOrNull
            else -> null
        }

    private fun JsonObject.int(key: String, fallback: Int): Int =
        (this[key] as? JsonPrimitive)?.intOrNull ?: fallback

    private fun JsonObject.bool(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.booleanOrNull ?: false

    private fun JsonObject.objOrNull(key: String): JsonObject? =
        this[key]?.takeIf { it !is JsonNull } as? JsonObject

    private fun JsonObject.arrayOrNull(key: String): JsonArray? =
        this[key]?.takeIf { it !is JsonNull } as? JsonArray
}
