package app.gridlink.core.data.mail

import app.gridlink.core.imap.ImapFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** IMAP subfolders nest under their listed parent and sort A to Z (support request 12-17-2026). */
class ImapFolderTreeTest {

    private fun folder(path: String, delim: String = "/", role: String? = null) =
        ImapFolder(name = path.substringAfterLast(delim), path = path, role = role, delimiter = delim)

    private fun priority(role: String?) = if (role == null) 6 else 0

    @Test fun subfolderNestsUnderItsParent() {
        val folders = listOf(folder("Work"), folder("Work/Clients"), folder("Work/Clients/Acme"))
        val rows = imapMailboxEntities("a", folders, ::priority)
        assertEquals(listOf(null, "Work", "Work/Clients"), rows.map { it.parentId })
    }

    @Test fun droppedContainerIsSkippedOver() {
        // Gmail's "[Gmail]" is \Noselect and never listed: its children stay at the top level.
        assertNull(imapParentPath("[Gmail]/Sent Mail", "/", setOf("INBOX", "[Gmail]/Sent Mail")))
        assertEquals("A", imapParentPath("A/B/C", "/", setOf("A", "A/B/C")))
    }

    @Test fun nothingNestsUnderInbox() {
        assertNull(imapParentPath("INBOX.Receipts", ".", setOf("INBOX", "INBOX.Receipts")))
        assertEquals("INBOX.Work", imapParentPath("INBOX.Work.Q1", ".", setOf("INBOX", "INBOX.Work", "INBOX.Work.Q1")))
    }

    @Test fun noDelimiterMeansTopLevel() {
        assertNull(imapParentPath("Flat", "", setOf("Flat")))
        assertNull(imapParentPath("Flat", "/", setOf("Flat")))
    }

    @Test fun userFoldersShareOneSortOrderSoNameDecides() {
        val folders = listOf(folder("Zeta"), folder("Alpha"), folder("INBOX", role = "inbox"))
        val rows = imapMailboxEntities("a", folders, ::priority)
        assertEquals(rows[0].sortOrder, rows[1].sortOrder)
        assertEquals(0, rows[2].sortOrder)
    }
}
