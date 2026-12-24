package app.gridlink.core.data.mail

import app.gridlink.core.data.account.AccountCredentials
import app.gridlink.core.imap.ImapSearchCriteria
import app.gridlink.core.imap.MimeBody
import app.gridlink.core.imap.MimeParser
import app.gridlink.core.jmap.ContentTooLargeException
import app.gridlink.core.jmap.model.Email
import app.gridlink.core.jmap.model.EmailAddress
import app.gridlink.core.jmap.model.EmailBodyPart
import app.gridlink.core.jmap.model.EmailBodyValue
import app.gridlink.core.jmap.model.citedContentIds
import app.gridlink.core.jmap.model.isBodyImage
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * Open one IMAP message by its `imap:<account>:<folder>:<uid>` id, whether or not the row is in
 * the local `emails` cache.
 *
 * Server search hits and FTS hits whose mailbox rows aged out of the window are transient and not
 * stored in `emails`. When [cachedLookup] misses, the envelope is fetched from the server by UID
 * (falling back to lifting RFC 5322 headers out of the raw source if the envelope fetch comes back
 * empty), then the raw source is parsed into the message body.
 */
internal suspend fun loadImapEmail(
    credentials: AccountCredentials,
    emailId: String,
    markRead: Boolean,
    imap: ImapMailService,
    cachedLookup: suspend () -> Email?,
    markSeen: suspend () -> Unit,
    onTooLarge: (rawChars: Int, maxChars: Int) -> Nothing = { rawChars, maxChars ->
        throw ContentTooLargeException(
            "Message source is $rawChars characters, over the $maxChars parse limit.",
            bytes = rawChars.toLong(),
            maxBytes = maxChars.toLong(),
        )
    },
): Email {
    val cached = cachedLookup()
    val mailboxId = cached?.mailboxId ?: ImapMailService.mailboxOf(emailId)?.takeIf { it.isNotEmpty() }
        ?: error("Unknown mailbox for message.")
    val uid = ImapMailService.uidOf(emailId) ?: error("Not an IMAP message.")
    val envelope = cached ?: imap.fetchByUids(credentials, mailboxId, listOf(uid)).firstOrNull()?.toEmail()
    val raw = imap.fetchSource(credentials, mailboxId, uid)
    val base = envelope ?: synthesizeImapEmailFromSource(emailId, credentials.id, mailboxId, raw)
    val body = MimeParser.parseBody(raw)
    if (body.tooLarge) {
        onTooLarge(raw.length, MimeParser.MAX_BODY_CHARS)
    }
    if (markRead && !base.isSeen) {
        runCatching { markSeen() }
    }
    return attachMimeBody(base, body).copy(
        hasAttachment = base.hasAttachment || body.attachments.isNotEmpty(),
        cc = base.cc.ifEmpty { parseImapHeaderAddresses(MimeParser.headerOf(raw, "Cc")) },
        messageId = extractHeaderIds(MimeParser.headerOf(raw, "Message-ID")),
        inReplyTo = extractHeaderIds(MimeParser.headerOf(raw, "In-Reply-To")),
        references = extractHeaderIds(MimeParser.headerOf(raw, "References")),
        dispositionNotificationTo = MimeParser.headerOf(raw, "Disposition-Notification-To"),
    )
}

/** Synthesize an [Email] envelope directly from raw RFC 5322 headers when `fetchByUids` returns empty. */
internal fun synthesizeImapEmailFromSource(
    emailId: String,
    accountId: String,
    mailboxId: String,
    raw: String,
): Email = Email(
    id = emailId,
    accountId = accountId,
    mailboxId = mailboxId,
    subject = MimeParser.decodeHeaderValue(MimeParser.headerOf(raw, "Subject")),
    receivedAt = parseImapHeaderDateIso(MimeParser.headerOf(raw, "Date")),
    from = parseImapHeaderAddresses(MimeParser.headerOf(raw, "From")),
    to = parseImapHeaderAddresses(MimeParser.headerOf(raw, "To")),
    cc = parseImapHeaderAddresses(MimeParser.headerOf(raw, "Cc")),
)

/** The `<id@host>` tokens of a Message-ID / In-Reply-To / References header, brackets preserved. */
internal fun extractHeaderIds(value: String?): List<String> {
    if (value.isNullOrBlank()) return emptyList()
    val bracketed = Regex("<[^<>]+>").findAll(value).map { it.value }.toList()
    return bracketed.ifEmpty { value.trim().split(Regex("\\s+")).map { "<$it>" } }
}

/** Attach a parsed [MimeBody] to an [Email] so the message view can render it. */
internal fun attachMimeBody(email: Email, body: MimeBody): Email {
    val cited = citedContentIds(body.html?.takeIf { it.isNotBlank() })
    val attachments = body.attachments.map {
        val isInlineImage = isBodyImage(it.type, it.cid, cited)
        EmailBodyPart(
            partId = it.section,
            name = it.name,
            type = it.type,
            size = it.size.toLong(),
            cid = it.cid,
            disposition = if (isInlineImage) "inline" else "attachment",
            encoding = it.encoding,
        )
    }
    val html = body.html
    val text = body.text
    return when {
        !html.isNullOrBlank() -> email.copy(
            htmlBody = listOf(EmailBodyPart(partId = "html", type = "text/html")),
            bodyValues = mapOf("html" to EmailBodyValue(value = html)),
            attachments = attachments,
        )
        !text.isNullOrBlank() -> email.copy(
            textBody = listOf(EmailBodyPart(partId = "text", type = "text/plain")),
            bodyValues = mapOf("text" to EmailBodyValue(value = text)),
            attachments = attachments,
        )
        else -> email.copy(attachments = attachments)
    }
}

/** Parse an RFC 5322 `From` / `To` / `Cc` header into [EmailAddress] entries. */
internal fun parseImapHeaderAddresses(rawHeader: String?): List<EmailAddress> {
    if (rawHeader.isNullOrBlank()) return emptyList()
    return splitHeaderAddressList(rawHeader).mapNotNull { token ->
        val trimmed = token.trim()
        if (trimmed.isEmpty()) return@mapNotNull null
        val angleStart = trimmed.lastIndexOf('<')
        val angleEnd = trimmed.lastIndexOf('>')
        if (angleStart >= 0 && angleEnd > angleStart) {
            val rawName = trimmed.substring(0, angleStart).trim().trim('"').trim()
            val decodedName = MimeParser.decodeHeaderValue(rawName)?.takeIf { it.isNotBlank() }
            val addr = MimeParser.decodeHeaderValue(trimmed.substring(angleStart + 1, angleEnd).trim()).orEmpty()
            if (addr.isBlank() && decodedName == null) null else EmailAddress(name = decodedName, email = addr)
        } else {
            val addr = MimeParser.decodeHeaderValue(trimmed.trim('"'))?.trim().orEmpty()
            if (addr.isEmpty()) null else EmailAddress(name = null, email = addr)
        }
    }
}

private fun splitHeaderAddressList(header: String): List<String> {
    val result = mutableListOf<String>()
    val current = StringBuilder()
    var inQuotes = false
    var escaped = false
    var angleDepth = 0
    for (c in header) {
        if (escaped) {
            current.append(c)
            escaped = false
            continue
        }
        when {
            inQuotes && c == '\\' -> {
                current.append(c)
                escaped = true
            }
            c == '"' -> {
                inQuotes = !inQuotes
                current.append(c)
            }
            !inQuotes && c == ',' && angleDepth == 0 -> {
                result += current.toString()
                current.setLength(0)
            }
            else -> {
                if (!inQuotes) angleDepth = updateAngleDepth(angleDepth, c)
                current.append(c)
            }
        }
    }
    if (current.isNotEmpty()) result += current.toString()
    return result
}

private fun updateAngleDepth(current: Int, ch: Char): Int = when (ch) {
    '<' -> current + 1
    '>' -> (current - 1).coerceAtLeast(0)
    else -> current
}

internal fun parseImapHeaderDateIso(rawDate: String?): String? {
    if (rawDate.isNullOrBlank()) return null
    val cleaned = rawDate.replace(Regex("\\s*\\([^)]*\\)"), "").trim()
    val instant = runCatching { ZonedDateTime.parse(cleaned, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }
        .recoverCatching { OffsetDateTime.parse(cleaned).toInstant() }
        .recoverCatching { Instant.parse(cleaned) }
        .getOrNull()
    return instant?.toString()
}

/**
 * Run [ImapMailService.search] while streaming each folder's cumulative partial results back on the
 * caller's coroutine context (so callers inside a Kotlin `flow {}` builder can safely `emit`).
 */
internal suspend fun runProgressiveImapSearch(
    imap: ImapMailService,
    credentials: AccountCredentials,
    folders: List<String>,
    criteria: ImapSearchCriteria,
    requireAttachment: Boolean,
    limit: Int,
    onProgress: suspend (MailSearchResult) -> Unit,
): ImapSearchHits = coroutineScope {
    val channel = Channel<List<Email>>(Channel.UNLIMITED)
    val deferred = async {
        try {
            imap.search(
                credentials = credentials,
                mailboxIds = folders,
                criteria = criteria,
                requireAttachment = requireAttachment,
                limit = limit,
                onFolderHits = { partial ->
                    channel.trySend(partial.map { it.toEmail() })
                },
            )
        } finally {
            channel.close()
        }
    }
    for (partial in channel) {
        onProgress(MailSearchResult(emails = partial, complete = false))
    }
    deferred.await()
}
