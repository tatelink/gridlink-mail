package app.gridlink.ui.gridlink

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import app.gridlink.ui.theme.GridlinkMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The drawer's "All inboxes" row long-press menu (2.1.15): Open merges, Hide turns the row off. */
@RunWith(RobolectricTestRunner::class)
class GridlinkMenuUnifiedActionsTest {
    @get:Rule
    val rule = createComposeRule()

    private val selected = mutableListOf<Boolean>()
    private var hidden = 0

    private fun setPanel() {
        rule.setContent {
            GridlinkApp(initialModeOverride = GridlinkMode.DAY) {
                GridlinkMenuPanel(
                    account = "me@example.com",
                    sync = GridlinkSyncState.SYNCED,
                    mode = GridlinkMode.DAY,
                    followingClock = false,
                    onSelectMode = {},
                    onSelect = {},
                    onDismiss = {},
                    unified = GridlinkUnifiedInbox(active = false, unread = 3, accountLabel = "Work"),
                    onSelectUnified = { selected += it },
                    onHideUnified = { hidden++ },
                )
            }
        }
    }

    @Test fun `long-press then Hide turns the row off without opening it`() {
        setPanel()
        rule.onNodeWithText("All inboxes").performTouchInput { longClick() }
        rule.onNodeWithText("Hide All inboxes").performClick()
        assertEquals(1, hidden)
        assertEquals(emptyList<Boolean>(), selected)
    }

    @Test fun `long-press then Open merges the inboxes`() {
        setPanel()
        rule.onNodeWithText("All inboxes").performTouchInput { longClick() }
        rule.onNodeWithText("Open All inboxes").performClick()
        assertEquals(listOf(true), selected)
        assertEquals(0, hidden)
    }
}
