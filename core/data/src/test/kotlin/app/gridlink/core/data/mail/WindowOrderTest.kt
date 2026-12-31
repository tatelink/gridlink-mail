package app.gridlink.core.data.mail

import app.gridlink.core.data.db.EmailEntity
import app.gridlink.core.data.settings.SortOrder
import org.junit.Assert.assertEquals
import org.junit.Test

/** The order windows from several accounts are merged in, which SQL has no part in. */
class WindowOrderTest {

    private fun row(id: String, at: Long, name: String? = null, seen: Boolean = true, flagged: Boolean = false) =
        EmailEntity(
            id = id, accountId = "acc", mailboxId = "inbox", threadId = null, subject = id, preview = null,
            receivedAt = null, fromName = name, fromEmail = "$id@x.y", seen = seen, flagged = flagged,
            hasAttachment = false, sortKey = at,
        )

    private fun sorted(sort: SortOrder, vararg rows: EmailEntity) =
        rows.sortedWith(windowOrder(sort, entity = { it }, unread = { !it.seen })).map { it.id }

    @Test fun `names sort as a reader files them, accents and capitals aside`() {
        val rows = arrayOf(row("z", 9, "Zoe"), row("e", 1, "\u00c9mile"), row("f", 2, "frank"), row("d", 3, "Dora"))
        assertEquals(listOf("d", "e", "f", "z"), sorted(SortOrder.SENDER, *rows))
    }

    @Test fun `one sender's mail stays together, newest first`() {
        val rows = arrayOf(row("1", 1, "Ann"), row("2", 2, "\u00c4nn"), row("3", 3, "ann"), row("4", 4, "\u00c4nn"))
        val order = sorted(SortOrder.SENDER, *rows)
        assertEquals(1, kotlin.math.abs(order.indexOf("1") - order.indexOf("3")))
        assertEquals(1, kotlin.math.abs(order.indexOf("2") - order.indexOf("4")))
        assertEquals(true, order.indexOf("3") < order.indexOf("1"))
    }

    @Test fun `a sender with no name is filed under the address`() {
        assertEquals(listOf("adam", "m"), sorted(SortOrder.SENDER, row("m", 1, "Mia"), row("adam", 2, "  ")))
    }

    @Test fun `unread and starred come first, then the date decides`() {
        val rows = arrayOf(row("old", 1, seen = false), row("mid", 2, flagged = true), row("new", 3))
        assertEquals(listOf("old", "new", "mid"), sorted(SortOrder.UNREAD_FIRST, *rows))
        assertEquals(listOf("mid", "new", "old"), sorted(SortOrder.FLAGGED_FIRST, *rows))
        assertEquals(listOf("old", "mid", "new"), sorted(SortOrder.DATE_ASC, *rows))
    }
}
