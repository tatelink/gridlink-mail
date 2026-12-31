package app.gridlink.core.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MailListsTest {

    @Test fun `every account is merged until one is left out`() {
        assertEquals(listOf("a", "b", "c"), mergedInboxAccounts(listOf("a", "b", "c"), emptySet()))
        assertEquals(listOf("a", "c"), mergedInboxAccounts(listOf("a", "b", "c"), setOf("b")))
        assertEquals(listOf("c"), mergedInboxAccounts(listOf("a", "b", "c"), setOf("a", "b")))
    }

    @Test fun `one account is nothing to merge`() {
        assertTrue(mergedInboxAccounts(listOf("a"), emptySet()).isEmpty())
        assertTrue(mergedInboxAccounts(emptyList(), setOf("a")).isEmpty())
    }

    @Test fun `with every account left out the list is not a blank one`() {
        assertEquals(listOf("a", "b"), mergedInboxAccounts(listOf("a", "b"), setOf("a", "b", "gone")))
    }

    @Test fun `folder orders survive the store, and junk reads as newest first`() {
        val sorts = mapOf(
            folderSortKey("acc", "inbox/x") to SortOrder.SENDER,
            ALL_INBOXES_SORT_KEY to SortOrder.DATE_ASC,
        )
        assertEquals(sorts, FolderSortCodec.decode(FolderSortCodec.encode(sorts)))
        assertTrue(FolderSortCodec.decode("not json").isEmpty())
        assertTrue(FolderSortCodec.decode(null).isEmpty())
        assertEquals(mapOf("k" to SortOrder.SENDER), FolderSortCodec.decode("""{"k":"SENDER","j":"BY_MOON"}"""))
    }
}
