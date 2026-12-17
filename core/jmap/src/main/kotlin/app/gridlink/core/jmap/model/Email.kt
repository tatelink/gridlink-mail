package app.gridlink.core.jmap.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** An email address with optional display name (RFC 8621 §4.1.2.3). */
@Serializable
data class EmailAddress(
    val name: String? = null,
    val email: String = "",
) {
    /** Display name if present, otherwise the bare address. */
    fun display(): String = name?.takeIf { it.isNotBlank() } ?: email
}

/** A part of an email body (RFC 8621 §4.1.4). */
@Serializable
data class EmailBodyPart(
    val partId: String? = null,
    val blobId: String? = null,
    val size: Long = 0,
    val type: String? = null,
    val charset: String? = null,
    val name: String? = null,
    val disposition: String? = null,
    val cid: String? = null,
    /** IMAP transfer-encoding (base64 / quoted-printable) for decoding a fetched part; null for JMAP. */
    val encoding: String? = null,
)

/**
 * A single raw header field of a message (RFC 8621 §4.1.3): its [name] and raw [value], exactly
 * as they appear on the wire. Fetched only for the "view headers" action — order and duplicates
 * are preserved by requesting the `headers` property (an ordered array of these).
 */
@Serializable
data class EmailHeader(
    val name: String = "",
    val value: String = "",
)

/** The decoded content of a body part (RFC 8621 §4.1.4). */
@Serializable
data class EmailBodyValue(
    val value: String = "",
    val isEncodingProblem: Boolean = false,
    val isTruncated: Boolean = false,
)

/**
 * A JMAP Email (RFC 8621 §4). List views populate the lightweight fields;
 * the detail view additionally fetches recipients and body parts/values.
 */
@Serializable
data class Email(
    val id: String,
    /**
     * Owning account, populated when the email comes from the local cache; null
     * for messages parsed straight from a JMAP response (the account is implicit
     * in the request). Lets the cross-account unified inbox route each row's
     * actions back to the right account.
     */
    val accountId: String? = null,
    /**
     * Blob id of the whole raw RFC 5322 message, requested by the body-fetch calls.
     * Lets the reader download the exact source, e.g. to decrypt/verify OpenPGP mail.
     */
    val blobId: String? = null,
    /** Source mailbox, populated from the local cache; lets a swipe action be undone (moved back). */
    val mailboxId: String? = null,
    /**
     * The set of mailboxes this email belongs to (`{mailboxId: true}`), as returned by JMAP
     * when requested (e.g. Thread/get → Email/get). Empty unless the call asked for it; used to
     * file a server-fetched thread member under its real folder when caching it.
     */
    val mailboxIds: Map<String, Boolean> = emptyMap(),
    val threadId: String? = null,
    val subject: String? = null,
    val preview: String? = null,
    val receivedAt: String? = null,
    val from: List<EmailAddress> = emptyList(),
    val to: List<EmailAddress> = emptyList(),
    val cc: List<EmailAddress> = emptyList(),
    /** Populated by the single-message fetch only (needed to reopen a draft for editing, #63). */
    val bcc: List<EmailAddress> = emptyList(),
    val messageId: List<String> = emptyList(),
    /** The In-Reply-To header ids, so an edited reply draft keeps its threading (#63). */
    val inReplyTo: List<String> = emptyList(),
    val references: List<String> = emptyList(),
    val hasAttachment: Boolean = false,
    val keywords: Map<String, Boolean> = emptyMap(),
    val htmlBody: List<EmailBodyPart> = emptyList(),
    val textBody: List<EmailBodyPart> = emptyList(),
    val attachments: List<EmailBodyPart> = emptyList(),
    val bodyValues: Map<String, EmailBodyValue> = emptyMap(),
    /**
     * All header fields in their original order (duplicates kept), populated only when the
     * `headers` property is explicitly requested — i.e. the reader's "view headers" action
     * (issue #60). Empty for every normal fetch, so the ordinary reader path is unchanged.
     */
    val headers: List<EmailHeader> = emptyList(),
    /**
     * The `List-Unsubscribe` header (RFC 2369), Raw, fetched by the single-message call.
     *
     * JMAP lets a client ask for any header by name (RFC 8621 §4.1.3). The Raw form (no `:as…`
     * suffix) is the value exactly as sent: a leading space and possibly folded lines around the
     * `<uri>, <uri>` list, which `gridlinkUnsubscribeOf` already tolerates. Null when the message has
     * no such header, which is most of them, and on every IMAP account.
     *
     * 🔴 Raw, never `asText`. RFC 8621 §4.1.2.3 forbids `asText` on RFC 2369 headers and requires
     * the server to fail the WHOLE `Email/get` with invalidArguments. Cyrus (Fastmail) does exactly
     * that, so `asText` here made every message on a Fastmail account fail to open (2.1.6 and
     * earlier). Raw is legal for every header on every server.
     */
    @SerialName("header:List-Unsubscribe")
    val listUnsubscribe: String? = null,
    /**
     * The `List-Unsubscribe-Post` header (RFC 8058), which is the sender promising that a single
     * POST is enough and no confirmation page will follow. Its only legal value is
     * `List-Unsubscribe=One-Click`; anything else, including its absence, means the HTTPS link has
     * to be opened in a browser instead. See `GridlinkUnsubscribe` for what is made of the pair.
     */
    @SerialName("header:List-Unsubscribe-Post:asText")
    val listUnsubscribePost: String? = null,
    /**
     * `Disposition-Notification-To` (RFC 8098): the sender asking to be told when this is read.
     *
     * A request, never an obligation, and nothing in this app acts on it without a tap — see
     * [app.gridlink.core.data.mail.Mdn]. Fetched by name like the unsubscribe pair above, and set on
     * the IMAP path from the raw source, so a receipt request is seen on both protocols rather than
     * being a JMAP-only feature.
     */
    @SerialName("header:Disposition-Notification-To:asText")
    val dispositionNotificationTo: String? = null,
) {
    /** Whether the message has been read ($seen keyword). */
    val isSeen: Boolean get() = keywords["\$seen"] == true

    /** Whether the message is flagged/starred ($flagged keyword). */
    val isFlagged: Boolean get() = keywords["\$flagged"] == true

    /**
     * Whether this is a draft ($draft keyword). A trashed draft keeps the keyword even though it
     * has left the Drafts folder, so the list row can flag it as a draft anywhere it surfaces —
     * otherwise, since 1.3.11 shows its recipient, it is indistinguishable from a sent mail (#69).
     */
    val isDraft: Boolean get() = keywords["\$draft"] == true

    /**
     * The HTML body content, if the message has a genuine `text/html` part.
     *
     * JMAP servers (per RFC 8621 §4.1.4) fill `htmlBody` with the `text/plain` part when a
     * message has no HTML version, so `htmlBody.first()` can be plain text. Treating that as
     * HTML renders it in normal flow and collapses the paragraph breaks (issue #4). Only
     * return a part that is actually `text/html`; otherwise the caller falls back to
     * [textContent], which is rendered in a `<pre>` that preserves line breaks.
     */
    fun htmlContent(): String? =
        htmlBody.firstOrNull { it.type.equals("text/html", ignoreCase = true) }
            ?.partId?.let { bodyValues[it]?.value }

    /** The plain-text body content, if present. */
    fun textContent(): String? =
        textBody.firstOrNull()?.partId?.let { bodyValues[it]?.value }

    /** No readable body of either kind came with this message. A mail of only files is one too. */
    fun hasNoText(): Boolean = htmlContent().isNullOrBlank() && textContent().isNullOrBlank()

    /** Every non-text part, wherever the server filed it (see [isInlineMedia]), each one once. */
    private fun mediaAndAttachmentParts(): List<EmailBodyPart> =
        (attachments + textBody.filter(::isInlineMedia) + htmlBody.filter(::isInlineMedia))
            .distinctBy { it.partId ?: it }

    /**
     * Image parts the HTML body cites by Content-ID ([isBodyImage]), rendered in the body; none
     * without HTML. JMAP parts carry a blobId, IMAP parts a partId (the MIME section); either is
     * fetchable.
     *
     * 🔴 Cited, not merely carrying a Content-ID. Gmail gives every attached photo one, so reading
     * the header alone filed a photo-only message as "all inline": the paperclip showed in the
     * list and the open message showed nothing at all (GitHub #47, upstream #297).
     */
    fun inlineImageParts(): List<EmailBodyPart> {
        val cited = citedContentIds(htmlContent())
        return mediaAndAttachmentParts().filter {
            (it.blobId != null || it.partId != null) && isBodyImage(it.type, it.cid, cited)
        }
    }

    /**
     * Inline images this message carries that are past what we will load automatically
     * (see [app.gridlink.core.jmap.DownloadLimits]). They are not fetched, so the reader has to
     * say they are missing rather than quietly render a body with holes in it.
     */
    fun oversizedInlineImageCount(): Int = inlineImageParts().count {
        !app.gridlink.core.jmap.DownloadLimits.allows(
            it.size,
            app.gridlink.core.jmap.DownloadLimits.INLINE_IMAGE_MAX_BYTES,
        )
    }

    /**
     * Calendar invite parts (text/calendar, e.g. a meeting REQUEST) that can be fetched —
     * JMAP parts carry a blobId, IMAP parts a partId. Surfaced as an event preview card,
     * not as a plain attachment row (see [fileAttachmentParts]).
     */
    fun calendarParts(): List<EmailBodyPart> =
        attachments.filter {
            it.type?.startsWith("text/calendar") == true && (it.blobId != null || it.partId != null)
        }

    /** Attachments shown as downloadable files (everything that isn't an inline image or invite). */
    fun fileAttachmentParts(): List<EmailBodyPart> {
        val inline = inlineImageParts().toSet()
        return mediaAndAttachmentParts().filter { part ->
            // A calendar invite shows only as the event card, never also as a redundant file row.
            if (part.type?.startsWith("text/calendar") == true) return@filter false
            // PGP/MIME control parts (version blob, detached signature) are protocol
            // plumbing surfaced via the crypto badge, not user files.
            //
            // S/MIME's detached signature is the same thing under another name: `smime.p7s` is a
            // DER blob no reader can open, offered beside a badge that already says the message is
            // signed. The `x-` spelling is here because Outlook has emitted it for decades.
            //
            // 🔴 `application/pkcs7-mime` is deliberately NOT in this list. That is the OPAQUE form,
            // where the message itself is sealed inside the blob rather than sitting beside it, so
            // dropping its row on mail this app cannot unwrap would take away the only handle the
            // reader has on the content. A useless chip beats a message with no way in.
            if (part.type in CRYPTO_CONTROL_TYPES) {
                return@filter false
            }
            // An inline image renders in the body, never also as a redundant file row.
            if (part in inline) return@filter false
            // JMAP parts carry a blobId; IMAP parts a partId (the MIME section).
            part.blobId != null || part.partId != null
        }
    }
}

/**
 * Crypto plumbing that must never draw an attachment row: the reader cannot open any of it, and the
 * crypto badge already says everything these parts mean.
 *
 * 🔴 A file-level private, NOT a companion object on [Email]. `@Serializable` generates the
 * companion that carries `Email.serializer()`, so declaring a private one here compiles the class
 * fine and then breaks every caller in `JmapClient` with "cannot access companion object".
 */
private val CRYPTO_CONTROL_TYPES = setOf(
    "application/pgp-encrypted",
    "application/pgp-signature",
    "application/pkcs7-signature",
    "application/x-pkcs7-signature",
)

/**
 * RFC 8621 §4.1.4 lists an image inline in a multipart/mixed in [Email.textBody] and
 * [Email.htmlBody], and a server may repeat it in [Email.attachments]. A part without a type is a
 * synthetic text part.
 */
private fun isInlineMedia(part: EmailBodyPart): Boolean =
    part.type?.startsWith("text/", ignoreCase = true) == false
