package app.gridlink.ui.gridlink

import androidx.annotation.StringRes
import app.gridlink.R
import app.gridlink.core.data.settings.SortOrder
import java.time.Instant
import java.time.OffsetDateTime

/**
 * One headed run of rows in a mail list. The heading is [title], or [name] when it is somebody's
 * name, which is drawn as they write it and not in the capitals the app's own headings take.
 */
data class GridlinkMailGroup(
    val key: String,
    val rows: List<GridlinkMessage>,
    @StringRes val title: Int? = null,
    val name: String? = null,
)

/**
 * [rows], already in [sort] order, under the headings that order earns.
 *
 * By date the headings are the days, in the direction the list runs. Under any other order a day
 * heading would be false, so the headings say what the list is sorted by instead. [day] is the day a
 * row is filed under.
 */
fun gridlinkMailGroups(
    rows: List<GridlinkMessage>,
    sort: SortOrder,
    day: (GridlinkMessage) -> GridlinkSection = { it.section },
): List<GridlinkMailGroup> = when (sort) {
    SortOrder.DATE_DESC -> gridlinkDayGroups(rows, GridlinkSection.entries, day)
    SortOrder.DATE_ASC -> gridlinkDayGroups(rows, GridlinkSection.entries.reversed(), day)
    SortOrder.SENDER ->
        rows.groupBy { it.sender.trim().lowercase() }.map { (key, mail) ->
            // The list is in the order of the names on the mail, and two of those can read as one here:
            // the reader's own addresses are all "Me". Their mail is put back in date order.
            val newestFirst = mail.sortedByDescending { it.arrived() }
            GridlinkMailGroup(key = "sender-$key", rows = newestFirst, name = mail.first().sender.trim())
        }
    SortOrder.UNREAD_FIRST -> gridlinkSplit(rows, R.string.gl_list_filter_unread) { it.unread }
    SortOrder.FLAGGED_FIRST -> gridlinkSplit(rows, R.string.gl_list_filter_starred) { it.starred }
    SortOrder.SUBJECT ->
        if (rows.isEmpty()) emptyList() else listOf(GridlinkMailGroup(key = "subject", rows = rows))
}

/** When the row arrived. No date sorts last under newest first, as it does in the list itself. */
private fun GridlinkMessage.arrived(): Instant =
    receivedAt?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() } ?: Instant.MIN

private fun gridlinkDayGroups(
    rows: List<GridlinkMessage>,
    days: List<GridlinkSection>,
    day: (GridlinkMessage) -> GridlinkSection,
): List<GridlinkMailGroup> {
    val filed = rows.groupBy(day)
    return days.mapNotNull { section ->
        filed[section]?.let { GridlinkMailGroup(key = section.name, rows = it, title = section.title) }
    }
}

private fun gridlinkSplit(
    rows: List<GridlinkMessage>,
    @StringRes first: Int,
    test: (GridlinkMessage) -> Boolean,
): List<GridlinkMailGroup> {
    val (up, rest) = rows.partition(test)
    return listOf(
        GridlinkMailGroup(key = "first", rows = up, title = first),
        GridlinkMailGroup(key = "rest", rows = rest, title = R.string.gl_list_sort_rest),
    ).filter { it.rows.isNotEmpty() }
}
