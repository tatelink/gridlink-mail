package app.gridlink.core.data.mail

import app.gridlink.core.jmap.model.Email
import app.gridlink.core.jmap.model.EmailAddress

/**
 * The quick filters a mail list can be narrowed by: unread, starred, has an attachment, tag,
 * sender (`from`) and recipient (`to`).
 *
 * ## Why one value and not three booleans
 * Every one of these has to travel the whole way from a chip in the list's header to the WHERE
 * clause of the cache query, through the view model's window key and the repository. As three
 * positional booleans that is three call sites growing three `false`s each, and a caller that
 * transposes two of them compiles and answers a different question in silence. One value moves
 * as one argument and cannot be reordered.
 *
 * 🔴 The three combine with AND, never OR. "Starred and has an attachment" means both, which is
 * what someone hunting for the invoice they starred expects. An OR would make every additional
 * filter widen the list, so tapping a second chip would show MORE mail than the first one did.
 *
 * [none] is the resting state and is what a caller that does not filter passes. It is deliberately
 * not a default parameter value anywhere below the UI: a list query silently defaulting to
 * "unfiltered" is how a filter chip ends up drawn active over an unfiltered list.
 */
data class MailFilter(
    val unread: Boolean = false,
    val starred: Boolean = false,
    val hasAttachment: Boolean = false,
    /**
     * One custom keyword (tag) to narrow to, or null for "any tag / no tag filter".
     *
     * ⚠️ One and not a set, unlike its three neighbours, and that asymmetry is deliberate. The
     * other three are fixed properties that read naturally conjoined ("starred AND has an
     * attachment"); tags are user-invented and AND-ing two of them answers "messages carrying
     * BOTH", which is almost never what tapping a second tag means and leaves an empty list with
     * no explanation. Picking a tag replaces the previous pick, the way switching folders does.
     *
     * Always the wire keyword ([app.gridlink.core.data.db.EmailKeywords.toKeyword]'s output),
     * never the display label: the label carries capitals and spaces that no server would store.
     */
    val tag: String? = null,
    /** Case-insensitive substring match against sender display name or email address. */
    val from: String = "",
    /** Case-insensitive substring match against To/Cc recipient display name or email address. */
    val to: String = "",
    /** Case-insensitive substring match against the subject line. */
    val subject: String = "",
    /**
     * Text inside the message. The phone keeps only a preview line of each cached message, so a
     * preview hit answers at once and the server's body search answers for the rest: see
     * [InboxScope.textIds].
     */
    val text: String = "",
) {
    /** True when a non-blank sender filter is active. */
    val hasFrom: Boolean get() = from.isNotBlank()

    /** True when a non-blank recipient filter is active. */
    val hasTo: Boolean get() = to.isNotBlank()

    /** True when a non-blank subject filter is active. */
    val hasSubject: Boolean get() = subject.isNotBlank()

    /** True when a non-blank message text filter is active. */
    val hasText: Boolean get() = text.isNotBlank()

    /** Any typed filter, which an open search answers even with nothing typed in the pill. */
    val hasTyped: Boolean get() = hasFrom || hasTo || hasSubject || hasText

    /** True when nothing is being filtered — the query degenerates to the plain window. */
    val isEmpty: Boolean
        get() = !unread && !starred && !hasAttachment && tag == null && !hasTyped

    /** True when at least one filter is on, i.e. the list on screen is a subset. */
    val isActive: Boolean get() = !isEmpty

    /** How many filters are on. Drives "3 filters" style summaries; never used as a boolean. */
    val count: Int
        get() = listOf(unread, starred, hasAttachment, tag != null, hasFrom, hasTo, hasSubject, hasText).count { it }

    companion object {
        val none = MailFilter()
    }
}

/**
 * Whether [this] domain [Email] satisfies every active criterion in [filter] (AND semantics).
 *
 * Used both to post-verify recipient JSON matches (so `"name"`/`"email"` property keys in
 * `recipientsJson` never false-match) and to filter local FTS/cache search hits by the active
 * filter bar state.
 */
fun Email.matchesFilter(filter: MailFilter): Boolean {
    if (filter.isEmpty) return true
    return matchesFilterFlags(filter) &&
        from.matchesAddressNeedle(filter.from.trim()) &&
        matchesRecipient(filter) &&
        subject.orEmpty().contains(filter.subject.trim(), ignoreCase = true) &&
        preview.orEmpty().contains(filter.text.trim(), ignoreCase = true)
}

/** The To/Cc half alone, which SQL can only approximate over the packed recipients column. */
internal fun Email.matchesRecipient(filter: MailFilter): Boolean =
    (to + cc).matchesAddressNeedle(filter.to.trim())

private fun Email.matchesFilterFlags(filter: MailFilter): Boolean =
    (!filter.unread || !isSeen) &&
        (!filter.starred || isFlagged) &&
        (!filter.hasAttachment || hasAttachment) &&
        (filter.tag == null || keywords[filter.tag] == true)

private fun List<EmailAddress>.matchesAddressNeedle(needle: String): Boolean =
    needle.isEmpty() || any { addr ->
        addr.name?.contains(needle, ignoreCase = true) == true ||
            addr.email.contains(needle, ignoreCase = true)
    }
