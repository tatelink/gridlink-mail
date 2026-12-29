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
    val out = StringBuilder(html.length + LINK_SLACK)
    val state = MarkupState()
    var i = 0
    while (i < html.length) {
        val next = if (html[i] == '<') copyTag(html, i, out, state) else copyText(html, i, out, state)
        i = next
    }
    return out.toString()
}

/** Where the walk is: inside how many `<a>`, and inside which opaque element, if any. */
private class MarkupState {
    var anchorDepth = 0
    var opaque: String? = null
    val linkable: Boolean get() = anchorDepth == 0 && opaque == null

    fun enter(tag: String) {
        val name = TAG_NAME.find(tag)?.groupValues?.get(2)?.lowercase() ?: return
        val closing = tag.startsWith("</")
        val selfClosing = tag.endsWith("/>")
        val inside = opaque
        when {
            inside != null -> if (closing && name == inside) opaque = null
            name == "a" && closing -> anchorDepth = (anchorDepth - 1).coerceAtLeast(0)
            name == "a" && !selfClosing -> anchorDepth++
            !closing && !selfClosing && name in LINKIFY_OPAQUE -> opaque = name
        }
    }
}

/** Copies the tag starting at [at] unchanged and returns where the walk continues. */
private fun copyTag(html: String, at: Int, out: StringBuilder, state: MarkupState): Int {
    val end = html.indexOf('>', at)
    if (end < 0) {
        out.append(html, at, html.length)
        return html.length
    }
    val tag = html.substring(at, end + 1)
    state.enter(tag)
    out.append(tag)
    return end + 1
}

/** Copies the text run starting at [at], linkified when allowed, and returns where it ends. */
private fun copyText(html: String, at: Int, out: StringBuilder, state: MarkupState): Int {
    val next = html.indexOf('<', at).let { if (it < 0) html.length else it }
    val text = html.substring(at, next)
    out.append(if (state.linkable) linkifyText(text) else text)
    return next
}

/** One run of escaped text with no tags in it. */
private fun linkifyText(text: String): String {
    if (!LINK_HINT.containsMatchIn(text)) return text
    val out = StringBuilder(text.length + LINK_SLACK)
    var last = 0
    for (match in CANDIDATE.findAll(text)) {
        val link = linkFor(text, match) ?: continue
        out.append(text, last, match.range.first)
        out.append("<a href=\"").append(link.second.replace("\"", "&quot;")).append("\">")
            .append(link.first).append("</a>")
        last = match.range.first + link.first.length
    }
    out.append(text, last, text.length)
    return out.toString()
}

/** The visible text and the href for one candidate, or null when it is not a link. */
private fun linkFor(text: String, match: MatchResult): Pair<String, String>? {
    val start = match.range.first
    // Mid-word ("foohttp://"): not a link a person wrote.
    if (start > 0 && text[start - 1].isLetterOrDigit()) return null
    val raw = trimTrailing(match.value).takeIf { it.isNotEmpty() } ?: return null
    val www = raw.startsWith("www.", ignoreCase = true)
    val href = when {
        raw.contains('@') && !raw.contains("://") && !www -> if (EMAIL.matches(raw)) "mailto:$raw" else null
        www -> "https://$raw"
        else -> raw
    }
    return href?.let { raw to it }
}

/** Sentence punctuation after a URL, and an unbalanced closing bracket. */
private fun trimTrailing(candidate: String): String {
    var s = candidate
    while (s.isNotEmpty()) {
        val entity = TRAILING_ENTITIES.firstOrNull { s.endsWith(it) }
        val c = s.last()
        s = when {
            entity != null -> s.dropLast(entity.length)
            c in ".,;:!?'\"" -> s.dropLast(1)
            c == ')' && s.count { it == '(' } < s.count { it == ')' } -> s.dropLast(1)
            c == ']' && s.count { it == '[' } < s.count { it == ']' } -> s.dropLast(1)
            else -> return s
        }
    }
    return s
}

/** Room for a few added `<a href>` wrappers before the builder has to grow. */
private const val LINK_SLACK = 64
private val TRAILING_ENTITIES = listOf("&gt;", "&quot;", "&amp;")
private val LINK_HINT = Regex("""(?i)https?://|www\.|@""")
private val TAG_NAME = Regex("""^</?\s*(!--)?([A-Za-z][A-Za-z0-9-]*)""")
private val LINKIFY_OPAQUE = setOf("style", "script", "title", "textarea", "svg")

/** `http(s)://…`, `www.…`, or something shaped like an address; refined in [linkifyText]. */
private val CANDIDATE = Regex(
    """(?i)(?:https?://|www\.)[^\s<>"]+|[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""",
)
private val EMAIL = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}""")
