package app.gridlink.ui.gridlink

import app.gridlink.core.data.text.htmlToText
import app.gridlink.ui.emailhtml.upgradeResourceUrls
import app.gridlink.ui.settings.signatureBlock
import java.util.Base64
import java.util.Locale
import java.util.UUID

/**
 * Where a signature goes when the composer opens, and how rich HTML company signatures travel from
 * the composer preview card into multipart MIME / JMAP messages and back out of saved drafts.
 *
 * ## Appended, never prepended
 * Plain-text signatures go at the END of whatever the draft already holds: [GridlinkComposeDraft.bodySpans]
 * are character ranges over the body text, so inserting anything ahead of them silently shifts
 * every mark in the message. When an identity carries a rich HTML signature (`signatureHtml`), the
 * editable text field is kept completely free of stripped plain-text signature clutter; instead,
 * the composer renders the HTML signature card below the body and attaches both the HTML signature
 * block (with `data:image/...;base64` logos promoted to `cid:` inline parts) and the plain-text
 * fallback block when writing the outgoing message or draft.
 */

internal const val GRIDLINK_HTML_SIGNATURE_OPEN = "<div class=\"gridlink_sig\">"
internal const val GRIDLINK_HTML_SIGNATURE_CLOSE = "</div>"
internal const val GRIDLINK_HTML_SIGNATURE_DELIMITER = "-- <br>"

/**
 * Which plain-text signature belongs inside the editable [GridlinkComposeScreen] body field: empty
 * whenever [signatureHtml] is present (the HTML card owns the signature instead), else [signature].
 */
internal fun gridlinkPlainSignatureForBody(signature: String, signatureHtml: String): String =
    if (signatureHtml.isNotBlank()) "" else signature

/**
 * The body a composer should open with, or null when the draft should open exactly as passed.
 */
internal fun composeBodyWithSignature(
    body: String,
    signature: String,
    isReply: Boolean,
    onReplies: Boolean,
    delimiter: Boolean,
    signatureHtml: String = "",
): String? {
    val plain = gridlinkPlainSignatureForBody(signature, signatureHtml)
    if (plain.isBlank()) return null
    if (isReply && !onReplies) return null
    return body + signatureBlock(plain, delimiter)
}

/**
 * The body after the From line changed identity, or null to leave it exactly as it is.
 *
 * When switching from a plain-text-signed identity to an HTML-signed identity, pass `next = ""`
 * (via [gridlinkPlainSignatureForBody]) so the old plain-text tail is cleanly stripped.
 */
internal fun gridlinkSwapSignature(
    body: String,
    seeded: String?,
    next: String,
    isReply: Boolean,
    onReplies: Boolean,
    delimiter: Boolean,
): String? {
    val old = seeded?.takeIf { it.isNotBlank() }?.let { signatureBlock(it, delimiter) }
        ?: return composeBodyWithSignature(body, next, isReply, onReplies, delimiter)
    if (!body.endsWith(old)) return null
    val stem = body.removeSuffix(old)
    return composeBodyWithSignature(stem, next, isReply, onReplies, delimiter) ?: stem
}

/**
 * Active HTML signature block for an outgoing draft, or null when omitted or suppressed on replies.
 *
 * Wraps the markup in `<div class="gridlink_sig">...</div>` with `-- <br>` prepended when
 * [delimiter] is enabled.
 */
internal fun composeHtmlSignatureBlock(
    signatureHtml: String,
    isReply: Boolean = false,
    onReplies: Boolean = true,
    delimiter: Boolean = true,
    omitted: Boolean = false,
): String? {
    if (omitted || signatureHtml.isBlank()) return null
    if (isReply && !onReplies) return null
    val trimmed = signatureHtml.trim()
    if (trimmed.startsWith(GRIDLINK_HTML_SIGNATURE_OPEN)) return trimmed
    val prefix = if (delimiter) GRIDLINK_HTML_SIGNATURE_DELIMITER else ""
    return "$GRIDLINK_HTML_SIGNATURE_OPEN$prefix$trimmed$GRIDLINK_HTML_SIGNATURE_CLOSE"
}

/**
 * Unwraps a `<div class="gridlink_sig">...</div>` block into `(rawInnerHtml, hasDelimiter)`.
 */
internal fun unwrapHtmlSignatureBlock(signatureBlockHtml: String): Pair<String, Boolean> {
    val trimmed = signatureBlockHtml.trim()
    val inner = if (
        trimmed.startsWith(GRIDLINK_HTML_SIGNATURE_OPEN) &&
        trimmed.endsWith(GRIDLINK_HTML_SIGNATURE_CLOSE)
    ) {
        trimmed
            .removePrefix(GRIDLINK_HTML_SIGNATURE_OPEN)
            .removeSuffix(GRIDLINK_HTML_SIGNATURE_CLOSE)
    } else {
        trimmed
    }
    return if (inner.startsWith(GRIDLINK_HTML_SIGNATURE_DELIMITER)) {
        inner.removePrefix(GRIDLINK_HTML_SIGNATURE_DELIMITER) to true
    } else {
        inner to false
    }
}

/**
 * Derives the RFC 3676 plain-text signature block corresponding to [signatureBlockHtml], preserving
 * the trailing space on `-- ` when the HTML block carries `-- <br>`.
 */
internal fun plainSignatureFromHtmlBlock(
    signatureBlockHtml: String?,
    fallbackPlain: String = "",
): String {
    if (signatureBlockHtml.isNullOrBlank()) return ""
    val (innerHtml, delimiter) = unwrapHtmlSignatureBlock(signatureBlockHtml)
    val text = fallbackPlain.takeIf { it.isNotBlank() } ?: htmlToText(innerHtml)
    return signatureBlock(text, delimiter)
}

/**
 * Appends [signatureBlockHtml] to [bodyHtml] (before any reply quote is added).
 */
internal fun appendHtmlSignature(bodyHtml: String, signatureBlockHtml: String?): String {
    if (signatureBlockHtml.isNullOrBlank()) return bodyHtml
    val trimmed = signatureBlockHtml.trim()
    val wrapped = if (trimmed.startsWith(GRIDLINK_HTML_SIGNATURE_OPEN)) {
        trimmed
    } else {
        "$GRIDLINK_HTML_SIGNATURE_OPEN$trimmed$GRIDLINK_HTML_SIGNATURE_CLOSE"
    }
    return if (bodyHtml.isEmpty()) wrapped else "$bodyHtml<br><br>$wrapped"
}

/**
 * Splits a saved draft's HTML part back into `(bodyHtmlWithoutSignature, signatureBlockHtml?)` so
 * [parseFormattedHtml] can recover the body's formatting marks and inline pictures while the
 * signature returns to the HTML signature card.
 *
 * Counts nested `<div>` / `</div>` tags so company signatures with multi-level `<div>` layouts
 * never split prematurely.
 */
internal fun splitHtmlSignatureBlock(html: String): Pair<String, String?> {
    val start = html.lastIndexOf(GRIDLINK_HTML_SIGNATURE_OPEN)
    if (start < 0) return html to null
    var depth = 0
    var cursor = start
    var endExclusive = -1
    while (cursor < html.length && endExclusive < 0) {
        val nextTag = DIV_TAG.find(html, cursor) ?: break
        if (nextTag.groupValues[1].isEmpty()) {
            depth += 1
        } else {
            depth -= 1
            if (depth == 0) {
                endExclusive = nextTag.range.last + 1
            }
        }
        cursor = nextTag.range.last + 1
    }
    if (endExclusive < 0 || html.substring(endExclusive).isNotBlank()) return html to null
    val sigBlock = html.substring(start, endExclusive)
    val bodyPrefix = html.substring(0, start).replace(TRAILING_DOUBLE_BR, "")
    return bodyPrefix to sigBlock
}

/**
 * Replaces `src="cid:<id>"` inside a reopened draft's [signatureHtml] with `data:` URIs from
 * [inlineDataUris] (`cid -> data:image/...;base64,...`), so the reopened signature card renders
 * embedded logos and re-promotes them cleanly on the next save or send.
 */
internal fun rehydrateSignatureCidImages(
    signatureHtml: String,
    inlineDataUris: Map<String, String>,
): String {
    if (inlineDataUris.isEmpty() || !signatureHtml.contains("cid:", ignoreCase = true)) {
        return signatureHtml
    }
    return CID_SRC_ATTR.replace(signatureHtml) { match ->
        val quote = match.groupValues[1]
        val cid = match.groupValues[2]
        val dataUri = inlineDataUris[cid]
        if (dataUri != null) "src=$quote$dataUri$quote" else match.value
    }
}

/** One base64 `data:image/...` extracted from an HTML signature into a real inline `cid:` part. */
internal class SignatureInlineImage(
    val cid: String,
    val mimeType: String,
    val fileName: String,
    val bytes: ByteArray,
)

/** Result of [extractSignatureDataImages]: the rewritten HTML and the inline parts to attach. */
internal class HtmlSignaturePrepared(
    val html: String,
    val images: List<SignatureInlineImage>,
)

/**
 * Extracts `<img ... src="data:image/(png|jpeg|jpg|gif|webp);base64,..." ...>` tags from
 * [signatureHtml] into inline `cid:` parts, leaving `https://` and existing `cid:` URLs untouched.
 */
internal fun extractSignatureDataImages(
    signatureHtml: String,
    token: String = UUID.randomUUID().toString().replace("-", "").take(CID_TOKEN_LEN),
): HtmlSignaturePrepared {
    if (!signatureHtml.contains("data:image/", ignoreCase = true)) {
        return HtmlSignaturePrepared(signatureHtml, emptyList())
    }
    val images = mutableListOf<SignatureInlineImage>()
    val seenByPayload = mutableMapOf<String, String>()
    val rewritten = IMG_TAG.replace(signatureHtml) { imgMatch ->
        val tag = imgMatch.value
        val srcMatch = DATA_IMAGE_SRC.find(tag) ?: return@replace tag
        val rawSubtype = srcMatch.groupValues[DATA_SUBTYPE_GROUP].lowercase(Locale.ROOT)
        val rawBase64 = srcMatch.groupValues[DATA_PAYLOAD_GROUP].filterNot(Char::isWhitespace)
        val decoded = runCatching { Base64.getDecoder().decode(rawBase64) }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return@replace tag
        val normalizedSubtype = if (rawSubtype == "jpg") "jpeg" else rawSubtype
        val mimeType = "image/$normalizedSubtype"
        val dedupeKey = "$mimeType:$rawBase64"
        val cid = seenByPayload.getOrPut(dedupeKey) {
            val index = images.size + 1
            val ext = extensionForImageSubtype(normalizedSubtype)
            val generatedCid = "glsig-$token-$index@gridlink"
            images += SignatureInlineImage(
                cid = generatedCid,
                mimeType = mimeType,
                fileName = "signature-$index.$ext",
                bytes = decoded,
            )
            generatedCid
        }
        tag.replaceRange(srcMatch.range, "src=\"cid:$cid\"")
    }
    return HtmlSignaturePrepared(rewritten, images)
}

/**
 * Builds the standalone HTML5 document rendered inside the composer's HTML signature preview card.
 *
 * Upgrades scheme-less or `http://` image URLs to `https://` while preserving exact inline CSS,
 * brand colours, table layouts, and `https:`, `data:`, and `cid:` company logos on a natural white
 * signature canvas.
 */
internal fun buildHtmlSignaturePreviewDocument(rawSignatureHtml: String): String {
    val upgraded = upgradeResourceUrls(unwrapHtmlSignatureBlock(rawSignatureHtml).first)
    return buildString(upgraded.length + HTML_PREVIEW_OVERHEAD) {
        append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        append("<meta http-equiv=\"Content-Security-Policy\" content=\"")
        append("default-src 'none'; img-src https: data: cid:; ")
        append("style-src 'unsafe-inline'; font-src data: https:;\">")
        append("<style>")
        append("html,body{margin:0;padding:10px 12px;background:#FFFFFF;color:#1A1A1A;")
        append("font-family:-apple-system,Roboto,sans-serif;font-size:14px;line-height:1.4;")
        append("-webkit-user-select:none;user-select:none;overflow-x:auto;}")
        append("img{max-width:100%;height:auto;}")
        append("a{pointer-events:none;}")
        append("</style></head><body>")
        append(upgraded)
        append("</body></html>")
    }
}

private fun extensionForImageSubtype(subtype: String): String = when (subtype) {
    "jpeg" -> "jpg"
    "png" -> "png"
    "gif" -> "gif"
    "webp" -> "webp"
    else -> "bin"
}

private const val CID_TOKEN_LEN = 12
private const val DATA_SUBTYPE_GROUP = 2
private const val DATA_PAYLOAD_GROUP = 3
private const val HTML_PREVIEW_OVERHEAD = 512

private val DIV_TAG = Regex("(?i)<(/?)div\\b[^>]*>")
private val TRAILING_DOUBLE_BR = Regex("(?i)(?:<br\\s*/?>){1,2}\\s*$")
private val IMG_TAG = Regex("(?is)<img\\b[^>]*>")
private val DATA_IMAGE_SRC = Regex(
    """(?is)\bsrc\s*=\s*(["'])\s*data:image/(png|jpeg|jpg|gif|webp)\s*;\s*base64\s*,([A-Za-z0-9+/=\s]+)\1""",
)
private val CID_SRC_ATTR = Regex("""(?i)\bsrc\s*=\s*(["'])cid:([^"']+)\1""")
