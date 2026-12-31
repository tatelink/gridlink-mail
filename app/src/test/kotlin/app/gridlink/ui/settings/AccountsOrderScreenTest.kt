package app.gridlink.ui.settings

import android.os.Looper
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import app.gridlink.GridlinkApplication
import app.gridlink.TestGridlinkApplication
import app.gridlink.ui.gridlink.GridlinkApp
import app.gridlink.ui.theme.GridlinkMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Settings > Accounts in 2.1.15: a grip per row only with two or more accounts, the row's long-press
 * menu offering only the moves that row can make, a move landing in the store, and the "Show All
 * inboxes in the menu" switch appearing with the second account and writing the setting.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = TestGridlinkApplication::class, qualifiers = "w800dp-h1280dp")
class AccountsOrderScreenTest {

    @get:Rule
    val rule = createComposeRule()

    private val app: GridlinkApplication get() = ApplicationProvider.getApplicationContext()
    private val store get() = app.container.accountStore
    private val settings get() = app.container.settingsRepository

    @Before fun startEmpty() = store.clear()

    @After fun restoreDefaults() {
        runBlocking {
            settings.setShowAllInboxes(true)
            settings.mergedInboxExcluded.first().forEach { settings.setInMergedInbox(it, included = true) }
        }
        store.clear()
    }

    private fun add(name: String) = store.add("https://mail.example.invalid", "$name@example.invalid", "pw", name)

    private fun show() {
        val accounts = AccountsViewModel(app)
        rule.setContent {
            GridlinkApp(initialModeOverride = GridlinkMode.DAY) {
                SettingsScreen(
                    onBack = {},
                    initialRoute = "accounts",
                    viewModel = SettingsViewModel(app),
                    accountsViewModel = accounts,
                )
            }
        }
    }

    private fun waitFor(condition: () -> Boolean) {
        rule.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    @Test fun `one account has no grip and no All inboxes switch`() {
        add("Work")
        show()
        rule.onNodeWithText("Work").assertExists()
        rule.onAllNodesWithContentDescription("Drag to reorder").assertCountEquals(0)
        rule.onNodeWithText("Show \"All inboxes\" in the menu").assertDoesNotExist()
    }

    @Test fun `two accounts get a grip each and the switch`() {
        add("Work")
        add("Gmail")
        show()
        rule.onAllNodesWithContentDescription("Drag to reorder").assertCountEquals(2)
        rule.onNodeWithText("ALL INBOXES").assertExists()
        rule.onNodeWithText("Show \"All inboxes\" in the menu").assertExists()
    }

    @Test fun `the top row's menu offers only the moves it can make, and a move is saved`() {
        add("Work")
        add("Gmail")
        add("Shop")
        show()
        // The account's own card; its name is also in the All inboxes list below.
        rule.onAllNodesWithText("Work")[0].performTouchInput { longClick() }
        // The inert lines are shown but do nothing: the menu stays up and the order stays put.
        // Unmerged: the inert lines merge into the card, whose centre is a live line.
        rule.onNodeWithText("Move up", useUnmergedTree = true).performClick()
        rule.onNodeWithText("Move to top", useUnmergedTree = true).performClick()
        rule.onNodeWithText("Move down").assert(hasClickAction())
        rule.onNodeWithText("Account settings").assert(hasClickAction())
        assertEquals(listOf("Work", "Gmail", "Shop"), store.accounts().map { it.accountName })
        rule.onNodeWithText("Move to bottom").performClick()
        waitFor { store.accounts().map { it.accountName } == listOf("Gmail", "Shop", "Work") }
    }

    @Test fun `the switch turns the All inboxes row off`() {
        add("Work")
        add("Gmail")
        show()
        // The first switch on the screen; the ones under it pick the accounts.
        rule.onAllNodes(isToggleable())[0].assertIsOn().performClick()
        waitFor { runBlocking { !settings.showAllInboxes.first() } }
        assertEquals(false, runBlocking { settings.showAllInboxes.first() })
    }

    @Test fun `each account has a switch for All inboxes, and the last one on stays on`() {
        val work = add("Work")
        add("Gmail")
        show()
        rule.onNodeWithText("INCLUDED ACCOUNTS").assertExists()
        rule.onAllNodes(isToggleable()).assertCountEquals(3)
        rule.onAllNodes(isToggleable())[1].assertIsOn().performClick()
        waitFor { runBlocking { settings.mergedInboxExcluded.first() } == setOf(work) }
        rule.onNodeWithText("At least one account stays on").assertExists()
        rule.onAllNodes(isToggleable())[2].assertIsOn().assertIsNotEnabled()
    }

    @Test fun `with the All inboxes row hidden there is nothing to pick`() {
        add("Work")
        add("Gmail")
        runBlocking { settings.setShowAllInboxes(false) }
        show()
        rule.onNodeWithText("INCLUDED ACCOUNTS").assertDoesNotExist()
    }
}
