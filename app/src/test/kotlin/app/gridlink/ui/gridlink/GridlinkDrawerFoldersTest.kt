package app.gridlink.ui.gridlink

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import app.gridlink.ui.theme.GridlinkMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Verifies drawer subfolder collapsing, collapsed descendant unread rollup, automatic ancestor
 * expansion for the currently open mailbox, and per-account SharedPreferences persistence.
 */
@RunWith(RobolectricTestRunner::class)
class GridlinkDrawerFoldersTest {

    @get:Rule
    val rule = createComposeRule()

    private val december = GridlinkFolder(
        id = "work-2026-12",
        name = "12",
        unread = 5,
    )
    private val year2026 = GridlinkFolder(
        id = "work-2026",
        name = "2026",
        unread = 2,
        children = listOf(december),
    )
    private val work = GridlinkFolder(
        id = "work",
        name = "Work",
        unread = 3,
        children = listOf(year2026),
    )
    private val inbox = GridlinkFolder(
        id = "inbox",
        name = "Inbox",
        role = GridlinkFolderRole.INBOX,
        unread = 1,
    )
    private val tree = listOf(inbox, work)

    @Before
    fun clearPrefs() {
        ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("gridlink_drawer_folders", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun totalUnreadWhenCollapsed_sumsNestedDescendantsAndSkipsDrafts() {
        assertEquals(10, work.totalUnreadWhenCollapsed())
        assertEquals(7, year2026.totalUnreadWhenCollapsed())
        assertEquals(5, december.totalUnreadWhenCollapsed())

        val withDraftChild = GridlinkFolder(
            id = "parent",
            name = "Parent",
            unread = 2,
            children = listOf(
                GridlinkFolder("d", "Drafts", role = GridlinkFolderRole.DRAFTS, unread = 9),
                GridlinkFolder("sub", "Sub", unread = 4),
            ),
        )
        assertEquals(6, withDraftChild.totalUnreadWhenCollapsed())
    }

    @Test
    fun drawerEffectiveExpandedIds_autoIncludesAllAncestorsOfOpenFolder() {
        val expanded = drawerEffectiveExpandedIds(
            persisted = setOf("other"),
            folders = tree,
            openFolderId = "work-2026-12",
        )
        assertEquals(setOf("other", "work", "work-2026"), expanded)
    }

    @Test
    fun collapsedParentShowsRolledUpUnread_chevronTogglesWithoutClosing_andRowTapOpensFolder() {
        val selected = mutableListOf<String>()
        var dismissed = false

        rule.setContent {
            GridlinkApp(initialModeOverride = GridlinkMode.NIGHT) {
                GridlinkMenuPanel(
                    account = "Work Account",
                    sync = GridlinkSyncState.SYNCED,
                    mode = GridlinkMode.NIGHT,
                    followingClock = false,
                    onSelectMode = {},
                    onSelect = {},
                    onDismiss = { dismissed = true },
                    folders = tree,
                    onSelectFolder = { selected += it.id },
                    here = GridlinkHere(inbox = true),
                )
            }
        }

        // Friendly account name displays in drawer header.
        rule.onNodeWithText("Work Account").assertExists()

        // Initially collapsed: child "2026" is hidden and "Work" badges 3 + 2 + 5 = 10 unread.
        rule.onAllNodesWithText("2026").assertCountEquals(0)
        rule.onNodeWithText("10").assertExists()

        // Tapping the chevron expands "Work" without selecting it or closing the drawer.
        rule.onNodeWithContentDescription("Expand").performClick()
        rule.waitForIdle()
        assertFalse(dismissed)
        assertTrue(selected.isEmpty())
        rule.onNodeWithText("2026").assertExists()
        // Expanded "Work" shows its own unread (3), while collapsed child "2026" rolls up 2 + 5 = 7.
        rule.onNodeWithText("3").assertExists()
        rule.onNodeWithText("7").assertExists()

        // Persisted per account in SharedPreferences.
        val prefs = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("gridlink_drawer_folders", Context.MODE_PRIVATE)
        assertEquals(setOf("work"), prefs.getStringSet("expanded:Work Account", emptySet()))

        // Tapping the "Work" row itself opens the folder in 1 tap.
        rule.onNodeWithText("Work").performClick()
        assertEquals(listOf("work"), selected)
    }

    @Test
    fun openDeepSubfolder_autoExpandsAllAncestorsInDrawer() {
        rule.setContent {
            GridlinkApp(initialModeOverride = GridlinkMode.NIGHT) {
                GridlinkMenuPanel(
                    account = "Work Account",
                    sync = GridlinkSyncState.SYNCED,
                    mode = GridlinkMode.NIGHT,
                    followingClock = false,
                    onSelectMode = {},
                    onSelect = {},
                    onDismiss = {},
                    folders = tree,
                    here = GridlinkHere(folderId = "work-2026-12"),
                )
            }
        }

        rule.onNodeWithText("Work").assertExists()
        rule.onNodeWithText("2026").assertExists()
        rule.onNodeWithText("12").assertExists()
    }
}
