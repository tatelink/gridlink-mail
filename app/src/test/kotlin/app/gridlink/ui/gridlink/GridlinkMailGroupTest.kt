package app.gridlink.ui.gridlink

import app.gridlink.R
import app.gridlink.core.data.settings.SortOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The headings a list wears in each order, and that no row is ever lost between them. */
class GridlinkMailGroupTest {

    private fun mail(
        id: String,
        sender: String,
        section: GridlinkSection = GridlinkSection.TODAY,
        unread: Boolean = false,
        starred: Boolean = false,
    ) = GridlinkMessage(
        id = id, sender = sender, domain = "x.y", subject = id, timestamp = "", unread = unread, starred = starred,
        section = section,
    )

    private val rows = listOf(
        mail("1", "Zoe", unread = true),
        mail("2", "adam", GridlinkSection.YESTERDAY, starred = true),
        mail("3", "Zoe", GridlinkSection.EARLIER),
    )

    private fun ids(sort: SortOrder, from: List<GridlinkMessage> = rows) =
        gridlinkMailGroups(from, sort).map { group -> group.rows.map { it.id } }

    @Test fun `the days run the way the list does`() {
        assertEquals(listOf(listOf("1"), listOf("2"), listOf("3")), ids(SortOrder.DATE_DESC))
        assertEquals(listOf(listOf("3"), listOf("2"), listOf("1")), ids(SortOrder.DATE_ASC, rows.reversed()))
    }

    @Test fun `by sender each name heads its own mail, written as it is`() {
        val bySender = listOf(rows[1], rows[0], rows[2])
        val groups = gridlinkMailGroups(bySender, SortOrder.SENDER)
        assertEquals(listOf("adam", "Zoe"), groups.map { it.name })
        assertEquals(listOf(listOf("2"), listOf("1", "3")), groups.map { g -> g.rows.map { it.id } })
    }

    @Test fun `mail from two names that read as one is newest first under the one heading`() {
        val me = listOf(
            mail("home-old", "Me").copy(receivedAt = "2026-11-07T10:00:00Z"),
            mail("undated", "Me"),
            mail("work-new", "Me").copy(receivedAt = "2026-11-07T13:00:00+02:00"),
        )
        assertEquals(listOf(listOf("work-new", "home-old", "undated")), ids(SortOrder.SENDER, me))
    }

    @Test fun `unread and starred head the list, with the rest under its own heading`() {
        val unread = gridlinkMailGroups(rows, SortOrder.UNREAD_FIRST)
        assertEquals(listOf(R.string.gl_list_filter_unread, R.string.gl_list_sort_rest), unread.map { it.title })
        assertEquals(listOf(listOf("1"), listOf("2", "3")), unread.map { g -> g.rows.map { it.id } })
        assertEquals(listOf(listOf("2"), listOf("1", "3")), ids(SortOrder.FLAGGED_FIRST))
    }

    @Test fun `an empty list has no headings, and every order keeps every row under a key of its own`() {
        SortOrder.entries.forEach { sort ->
            assertTrue(gridlinkMailGroups(emptyList(), sort).isEmpty())
            val groups = gridlinkMailGroups(rows, sort)
            assertEquals(setOf("1", "2", "3"), groups.flatMap { it.rows }.map { it.id }.toSet())
            assertEquals(groups.size, groups.map { it.key }.toSet().size)
        }
    }
}
