package app.gridlink.ui.emailhtml

/**
 * Bare web and email addresses in a message's TEXT, made into links (support 12-24-2026, Jimmy:
 * "links like the one you sent me for GitHub aren't clickable"). Gmail and every desktop client do
 * this; a reader that does not leaves a URL that can only be copied by hand.
 *
 * Works on markup, not on a DOM, and only ever touches text between tags:
 *  - nothing inside a tag (an `href`, a `src`, an attribute that happens to hold a URL);
 *  - nothing inside an existing `<a>`, so a link the sender wrote is never wrapped twice;
 *  - nothing inside `<style>`, `<script>`, `<title>`, `<textarea>` or `<svg>`.
 *
 * The text it sees is already HTML-escaped (a plain body goes through `escapeHtml` first, and a
 * rich body is the sender's markup), so `&amp;` inside a URL is the URL's own `&` and is kept as
 * part of it. A trailing `.`, `,`, `)` and friends is sentence punctuation, not URL, and is left
 * outside the link, except for a `)` that closes a `(` inside the URL (Wikipedia links).
 */
internal fun linkifyHtml(html: String): String {
    if (!LINK_HINT.containsMatchIn(html)) return html
    val out = StringBuilder(html.length + 64)
    var i = 0
    var anchorDepth = 0
    var opaque: String? = null
    while (i < html.length) {
        val c = html[i]
        if (c == '<') {
            val end = html.indexOf('>', i)
            if (end < 0) {
                out.append(html, i, html.length)
                break
            }
            val tag = html.substring(i, end + 1)
            val name = TAG_NAME.find(tag)?.groupValues?.get(2)?.lowercase()
            val closing = tag.startsWith("</")
            if (opaque != null) {
                if (closing && name == opaque) opaque = null
            } else if (name == "a") {
                if (closing) {
                    if (anchorDepth > 0) anchorDepth--
                } else if (!tag.endsWith("/>")) {
                    anchorDepth++
                }
            } else if (!closing && name in LINKIFY_OPAQUE && !tag.endsWith("/>")) {
                opaque = name
            }
            out.append(tag)
            i = end + 1
            continue
        }
        val next = html.indexOf('<', i).let { if (it < 0) html.length else it }
        val text = html.substring(i, next)
        out.append(if (anchorDepth == 0 && opaque == null) linkifyText(text) else text)
        i = next
    }
    return out.toString()
}

/** One run of escaped text with no tags in it. */
private fun linkifyText(text: String): String {
    if (!LINK_HINT.containsMatchIn(text)) return text
    val out = StringBuilder(text.length + 32)
    var last = 0
    for (match in CANDIDATE.findAll(text)) {
        val start = match.range.first
        // Mid-word ("foohttp://"): not a link a person wrote.
        if (start > 0 && text[start - 1].isLetterOrDigit()) continue
        val raw = trimTrailing(match.value)
        if (raw.isEmpty()) continue
        val href = when {
            raw.contains('@') && !raw.contains("://") && !raw.startsWith("www.", ignoreCase = true) ->
                if (EMAIL.matches(raw)) "mailto:$raw" else continue
            raw.startsWith("www.", ignoreCase = true) -> "https://$raw"
            else -> raw
        }
        out.append(text, last, start)
        out.append("<a href=\"").append(href.replace("\"", "&quot;")).append("\">").append(raw).append("</a>")
        last = start + raw.length
    }
    out.append(text, last, text.length)
    return out.toString()
}

/** Sentence punctuation after a URL, and an unbalanced closing bracket. */
private fun trimTrailing(candidate: String): String {
    var s = candidate
    while (s.isNotEmpty()) {
        val c = s.last()
        when {
            s.endsWith("&gt;") -> s = s.dropLast(4)
            s.endsWith("&quot;") -> s = s.dropLast(6)
            s.endsWith("&amp;") -> s = s.dropLast(5)
            c in ".,;:!?'\"" -> s = s.dropLast(1)
            c == ')' && s.count { it == '(' } < s.count { it == ')' } -> s = s.dropLast(1)
            c == ']' && s.count { it == '[' } < s.count { it == ']' } -> s = s.dropLast(1)
            else -> return s
        }
    }
    return s
}

private val LINK_HINT = Regex("""(?i)https?://|www\.|@""")
private val TAG_NAME = Regex("""^</?\s*(!--)?([A-Za-z][A-Za-z0-9-]*)""")
private val LINKIFY_OPAQUE = setOf("style", "script", "title", "textarea", "svg")

/** `http(s)://…`, `www.…`, or something shaped like an address; refined in [linkifyText]. */
private val CANDIDATE = Regex(
    """(?i)(?:https?://|www\.)[^\s<>"]+|[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""",
)
private val EMAIL = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}""")
