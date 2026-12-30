package app.gridlink.core.data.mail

import app.gridlink.core.data.db.EmailEntity
import app.gridlink.core.data.db.ThreadWindowRow
import app.gridlink.core.data.settings.SortOrder
import app.gridlink.core.jmap.model.Email
import java.text.Collator

/**
 * The order a mail window is shown in, over rows SQL has already chosen.
 *
 * SQL decides which rows the window holds, in this same order; this decides how several accounts'
 * windows interleave, and it puts names in the reader's own alphabetical order, which SQLite cannot
 * (its order files "Émile" after "Zoe"). Equal rows always fall back to newest first.
 */
internal fun <T> windowOrder(
    sort: SortOrder,
    entity: (T) -> EmailEntity,
    unread: (T) -> Boolean,
): Comparator<T> {
    val newest = compareByDescending<T> { entity(it).sortKey }
    return when (sort) {
        SortOrder.DATE_DESC -> newest
        SortOrder.DATE_ASC -> compareBy { entity(it).sortKey }
        SortOrder.SENDER -> compareBy<T, String>(NAME_ORDER) { entity(it).senderName() }.then(newest)
        SortOrder.SUBJECT -> compareBy<T, String>(NAME_ORDER) { entity(it).subject.orEmpty().trim() }.then(newest)
        SortOrder.UNREAD_FIRST -> compareByDescending<T> { unread(it) }.then(newest)
        SortOrder.FLAGGED_FIRST -> compareByDescending<T> { entity(it).flagged }.then(newest)
    }
}

internal fun flatOrder(sort: SortOrder): Comparator<Pair<EmailEntity, Email>> =
    windowOrder(sort, entity = { it.first }, unread = { !it.first.seen })

internal fun threadOrder(sort: SortOrder): Comparator<Pair<ThreadWindowRow, Email>> =
    windowOrder(sort, entity = { it.first.email }, unread = { it.first.threadUnread })

/** The name a row is filed under, the address when the sender gave no name. */
private fun EmailEntity.senderName(): String =
    fromName?.trim()?.ifEmpty { null } ?: fromEmail.orEmpty()

/**
 * Case is ignored; names that still differ (an accent, say) stay apart, so one sender's mail is
 * never interleaved with another's.
 */
private val NAME_ORDER: Comparator<String> = Comparator { a, b ->
    val collator = Collator.getInstance().apply { strength = Collator.SECONDARY }
    val byName = collator.compare(a, b)
    if (byName != 0) byName else a.lowercase().compareTo(b.lowercase())
}
