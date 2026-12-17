package app.gridlink.core.jmap.model

import java.io.ByteArrayOutputStream

/**
 * The key a `cid:` URL names among a message's inline images: percent-decoded, since the WebView
 * hands `cid:<x>` over as `cid:%3Cx%3E`, then trimmed of spaces and angle brackets the way
 * [partContentId] trims a part's header. The identifier itself stays case-sensitive. Null when [url]
 * is not a `cid:` URL.
 */
fun cidUrlContentId(url: String): String? {
    if (!url.startsWith(CID_SCHEME, ignoreCase = true)) return null
    return percentDecode(url.substring(CID_SCHEME.length)).trim().trim('<', '>')
}

/** A part's `Content-ID` as the key its image is served under, or null when it has none. */
fun partContentId(cid: String?): String? = cid?.trim()?.trim('<', '>')?.takeIf { it.isNotEmpty() }

/**
 * Every Content-ID [html] points at through a `cid:` URL, in an `<img>` or anywhere else (a CSS
 * `url(cid:…)` counts), each as [cidUrlContentId] reads it. A URL ends at a quote, a blank, `)` or
 * `>`; a `>` ending one written `cid:<x>` costs nothing, the brackets being trimmed anyway.
 *
 * A `cid:` glued to a preceding letter or digit (`acid:`) is not a URL. Missing a citation lists an
 * image the body then draws as a hole; inventing one hides a photo the body never shows, leaving it
 * nowhere on screen, so the scan errs towards missing.
 */
fun citedContentIds(html: String?): Set<String> {
    if (html.isNullOrEmpty()) return emptySet()
    val cited = mutableSetOf<String>()
    var at = html.indexOf(CID_SCHEME, ignoreCase = true)
    while (at >= 0) {
        var end = at + CID_SCHEME.length
        if (at == 0 || !html[at - 1].isLetterOrDigit()) {
            while (end < html.length && html[end] !in URL_ENDS && !html[end].isWhitespace()) end++
            cidUrlContentId(html.substring(at, end))?.takeIf { it.isNotEmpty() }?.let(cited::add)
        }
        at = html.indexOf(CID_SCHEME, end, ignoreCase = true)
    }
    return cited
}

/**
 * Whether a part is an image of the body rather than a file to list: an image whose Content-ID the
 * message's HTML cites. One with a Content-ID the HTML never names (Gmail gives every attached photo
 * one) is shown nowhere else than in the attachment list, so it must be listed.
 */
fun isBodyImage(type: String?, cid: String?, cited: Set<String>): Boolean =
    type?.startsWith("image/") == true && partContentId(cid)?.let { it in cited } == true

private const val CID_SCHEME = "cid:"

private val URL_ENDS = charArrayOf('"', '\'', ')', '>')

private const val HEX = 16

/** `%` and its two digits. */
private const val ESCAPE_LENGTH = 3

/** `%XX` sequences decoded as UTF-8; a malformed escape is kept as written. `+` stays a `+`. */
private fun percentDecode(s: String): String {
    if ('%' !in s) return s
    val out = ByteArrayOutputStream(s.length)
    var i = 0
    while (i < s.length) {
        val c = s[i]
        val hi = if (c == '%' && i + 2 < s.length) Character.digit(s[i + 1], HEX) else -1
        val lo = if (hi >= 0) Character.digit(s[i + 2], HEX) else -1
        if (hi >= 0 && lo >= 0) {
            out.write(hi * HEX + lo)
            i += ESCAPE_LENGTH
        } else {
            val bytes = c.toString().toByteArray(Charsets.UTF_8)
            out.write(bytes, 0, bytes.size)
            i++
        }
    }
    return out.toString(Charsets.UTF_8.name())
}
