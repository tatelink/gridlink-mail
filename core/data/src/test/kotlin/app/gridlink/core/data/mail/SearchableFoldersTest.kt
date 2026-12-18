package app.gridlink.core.data.mail

import app.gridlink.core.data.db.MailboxIdRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchableFoldersTest {

    private fun folders(vararg pairs: Pair<String, String?>) = pairs.map { MailboxIdRole(it.first, it.second) }

    @Test fun trashAndJunkAreLeftOut() {
        val ids = searchableFolderIds(
            folders("i" to "inbox", "a" to "archive", "j" to "junk", "t" to "trash"),
        )
        assertEquals(listOf("i", "a"), ids)
    }

    @Test fun spamIsTheOtherNameForJunk() {
        assertEquals(listOf("i"), searchableFolderIds(folders("i" to "inbox", "s" to "spam")))
    }

    @Test fun caseAndSpacingDoNotDecide() {
        assertEquals(listOf("i"), searchableFolderIds(folders("i" to "inbox", "t" to " Trash ")))
    }

    @Test fun aFolderWithoutARoleIsSearched() {
        assertEquals(listOf("i", "x"), searchableFolderIds(folders("i" to "inbox", "x" to null)))
    }

    @Test fun theGivenOrderIsKept() {
        assertEquals(
            listOf("i", "a", "s", "d", "x"),
            searchableFolderIds(
                folders("i" to "inbox", "a" to "archive", "s" to "sent", "d" to "drafts", "x" to "custom"),
            ),
        )
    }

    // excludedSearchFolderIds is the exact complement (same role source), used to exclude Trash/Junk
    // from the JMAP server search and the FTS crawl so every server behaves like the IMAP walk.
    @Test fun excludedIsJustTheTrashAndJunkFolders() {
        assertEquals(
            listOf("j", "t"),
            excludedSearchFolderIds(
                folders("i" to "inbox", "a" to "archive", "j" to "junk", "t" to "trash"),
            ),
        )
    }

    @Test fun excludedCatchesSpamAndIgnoresCaseAndSpacing() {
        assertEquals(listOf("s", "t"), excludedSearchFolderIds(folders("i" to "inbox", "s" to "SPAM", "t" to " Trash ")))
    }

    @Test fun excludedIsEmptyWhenNothingIsTrashOrJunk() {
        assertEquals(emptyList<String>(), excludedSearchFolderIds(folders("i" to "inbox", "x" to null)))
    }

    @Test fun searchableAndExcludedPartitionTheFolders() {
        val all = folders("i" to "inbox", "a" to "archive", "j" to "junk", "t" to "trash", "x" to null)
        assertEquals(listOf("i", "a", "x"), searchableFolderIds(all))
        assertEquals(listOf("j", "t"), excludedSearchFolderIds(all))
    }

    // ---- may the answer be called a total? ----
    //
    // An IMAP search only ever covers the folders the drawer has cached. When that list is empty
    // the walk falls back to the inbox alone, and calling THAT a total is how "flagged only" would
    // end up quietly hiding every star filed in a folder that was never synced — under a flat
    // "No results" if there happened to be none in the inbox.

    @Test fun aWalkOverKnownFoldersThatFinishedUnderTheCapIsATotal() {
        assertTrue(imapSearchComplete(listOf("i", "a"), walkComplete = true, found = 3, limit = 50))
    }

    @Test fun theInboxFallbackIsNeverATotal() {
        // No cached folder list: whatever the walk found, it looked at a fraction of the account.
        assertFalse(imapSearchComplete(emptyList(), walkComplete = true, found = 3, limit = 50))
        // Including — especially — when it found nothing.
        assertFalse(imapSearchComplete(emptyList(), walkComplete = true, found = 0, limit = 50))
    }

    @Test fun aWalkThatCouldNotFinishIsNeverATotal() {
        // A folder that refused to be searched, or an attachment scan stopped on its cap.
        assertFalse(imapSearchComplete(listOf("i"), walkComplete = false, found = 3, limit = 50))
        assertFalse(imapSearchComplete(listOf("i"), walkComplete = false, found = 0, limit = 50))
    }

    @Test fun fillingTheCapMeansTheServerMayHaveHadMore() {
        assertFalse(imapSearchComplete(listOf("i"), walkComplete = true, found = 50, limit = 50))
        assertTrue(imapSearchComplete(listOf("i"), walkComplete = true, found = 49, limit = 50))
    }

    @Test fun gmailAllMailAloneAnswersAWholeAccountSearch() {
        val gmail = folders(
            "INBOX" to "inbox",
            "Receipts" to null,
            "[Gmail]/All Mail" to "all",
            "[Gmail]/Trash" to "trash",
        )
        assertEquals(listOf("[Gmail]/All Mail"), imapWholeAccountSearchFolders(gmail, isGmail = true))
    }

    @Test fun anAllFolderOutsideGmailIsNotTrustedToSkipTrash() {
        // Dovecot's virtual \\All can hold Trash and Junk, so it is not searched alone: every folder is
        // walked exactly as 2.1.11 did.
        val dovecot = folders("INBOX" to "inbox", "Work" to null, "Virtual/All" to "all", "Trash" to "trash")
        assertEquals(listOf("INBOX", "Work", "Virtual/All"), imapWholeAccountSearchFolders(dovecot, isGmail = false))
    }

    @Test fun onlyGmailHostsCountAsGmail() {
        assertEquals(true, isGmailHost("imap.gmail.com"))
        assertEquals(true, isGmailHost(" IMAP.googlemail.com "))
        assertEquals(false, isGmailHost("imap.fastmail.com"))
        assertEquals(false, isGmailHost(null))
    }

    @Test fun withoutAnAllMailFolderEverySearchableFolderIsWalked() {
        val plain = folders("i" to "inbox", "r" to null, "t" to "trash")
        assertEquals(listOf("i", "r"), imapWholeAccountSearchFolders(plain))
    }
}
