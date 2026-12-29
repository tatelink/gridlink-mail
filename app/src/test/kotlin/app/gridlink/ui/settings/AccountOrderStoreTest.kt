package app.gridlink.ui.settings

import androidx.test.core.app.ApplicationProvider
import app.gridlink.GridlinkApplication
import app.gridlink.TestGridlinkApplication
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 2.1.15 against the real container: the account order is the stored list, so [accounts] and the
 * live flow both follow a reorder, a new account goes to the end, a removal keeps the rest in
 * place and the backup snapshot carries the order. And the "Show All inboxes in the menu" switch:
 * on by default, off ends the merge, back on does not restart it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = TestGridlinkApplication::class)
class AccountOrderStoreTest {

    private val app: GridlinkApplication get() = ApplicationProvider.getApplicationContext()
    private val store get() = app.container.accountStore
    private val settings get() = app.container.settingsRepository

    @Before fun startEmpty() = store.clear()

    @After fun restoreDefaults() = runBlocking {
        settings.setShowAllInboxes(true)
        settings.setUnifiedInbox(false)
        store.clear()
    }

    private fun add(name: String) = store.add("https://mail.example.invalid", "$name@example.invalid", "pw", name)

    private fun addAll(vararg names: String) = names.map(::add)

    private fun names() = store.accounts().map { it.accountName }

    @Test fun `with no saved order the accounts keep the order they were added in`() {
        addAll("Work", "Gmail", "Shop")
        assertEquals(listOf("Work", "Gmail", "Shop"), names())
    }

    @Test fun `a reorder is what every reader sees`() {
        val (work, gmail, shop) = addAll("Work", "Gmail", "Shop")
        store.reorder(listOf(shop, work, gmail))
        assertEquals(listOf("Shop", "Work", "Gmail"), names())
        assertEquals(listOf("Shop", "Work", "Gmail"), store.accountsFlow.value.map { it.accountName })
        assertEquals(listOf("Shop", "Work"), store.accountsForBackup().take(2).map { it.accountName })
    }

    @Test fun `a new account goes to the end of a custom order`() {
        val (work, gmail) = addAll("Work", "Gmail")
        store.reorder(listOf(gmail, work))
        add("Shop")
        assertEquals(listOf("Gmail", "Work", "Shop"), names())
    }

    @Test fun `removing an account keeps the others in order`() {
        val (work, gmail, shop) = addAll("Work", "Gmail", "Shop")
        store.reorder(listOf(shop, gmail, work))
        store.remove(gmail)
        assertEquals(listOf("Shop", "Work"), names())
    }

    @Test fun `the All inboxes row is shown by default`() = runBlocking {
        assertTrue(settings.showAllInboxes.first())
    }

    @Test fun `hiding the row ends the merge and showing it again does not restart it`() = runBlocking {
        settings.setUnifiedInbox(true)
        assertTrue(settings.unifiedInbox.first())

        settings.setShowAllInboxes(false)
        assertFalse(settings.showAllInboxes.first())
        assertFalse(settings.unifiedInbox.first())

        settings.setShowAllInboxes(true)
        assertTrue(settings.showAllInboxes.first())
        assertFalse(settings.unifiedInbox.first())
    }

    @Test fun `the merge cannot be switched on while the row is hidden`() = runBlocking {
        settings.setShowAllInboxes(false)
        settings.setUnifiedInbox(true)
        assertFalse(settings.unifiedInbox.first())
    }
}
