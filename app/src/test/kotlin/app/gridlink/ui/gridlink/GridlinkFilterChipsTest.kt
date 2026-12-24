package app.gridlink.ui.gridlink

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import app.gridlink.core.data.mail.MailFilter
import app.gridlink.ui.theme.GridlinkMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GridlinkFilterChipsTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun buttonLabel_formatsFromToAndMultipleConditions() {
        val res = ApplicationProvider.getApplicationContext<Context>().resources
        assertEquals("Filter", gridlinkFilterButtonLabel(res, MailFilter.none, tagLabel = null))
        assertEquals(
            "From: alice@acme.com",
            gridlinkFilterButtonLabel(res, MailFilter(from = "  alice@acme.com "), tagLabel = null),
        )
        assertEquals(
            "To: ops@gridlink.me",
            gridlinkFilterButtonLabel(res, MailFilter(to = "ops@gridlink.me"), tagLabel = null),
        )
        assertEquals(
            "2 filters",
            gridlinkFilterButtonLabel(
                res,
                MailFilter(from = "alice", to = "ops"),
                tagLabel = null,
            ),
        )
        assertEquals(
            "3 filters",
            gridlinkFilterButtonLabel(
                res,
                MailFilter(unread = true, from = "alice", to = "ops"),
                tagLabel = null,
            ),
        )
    }

    @Test
    fun saver_roundTripsSixSlots_andRestoresLegacyFourSlotBundles() {
        val scope = SaverScope { true }
        val full = MailFilter(
            unread = true,
            starred = false,
            hasAttachment = true,
            tag = "invoices",
            from = "billing@vendor.test",
            to = "ap@gridlink.me",
        )
        val saved = with(GridlinkFilterSaver) { scope.save(full) }
        assertNotNull(saved)
        assertEquals(full, GridlinkFilterSaver.restore(saved!!))

        // Pre-v2.1.14 saved state had only 4 slots (unread, starred, hasAttachment, tag).
        val legacyFourSlot = listOf(true, true, false, "vip")
        val restoredLegacy = GridlinkFilterSaver.restore(legacyFourSlot)
        assertEquals(
            MailFilter(unread = true, starred = true, hasAttachment = false, tag = "vip"),
            restoredLegacy,
        )
    }

    @Test
    fun sampleMessageMatchesFilter_checksFromAndToCaseInsensitively() {
        val sample = GridlinkSample.messages.first().copy(
            sender = "Miriam Ridley",
            addressOverride = "m.ridley@hrbenefits.example",
            toLine = listOf("Tate <tate@gridlink.me>", "Ops <ops@gridlink.me>"),
            unread = true,
        )
        assertTrue(sample.matchesFilter(MailFilter(from = "ridley")))
        assertTrue(sample.matchesFilter(MailFilter(from = "HRBENEFITS")))
        assertFalse(sample.matchesFilter(MailFilter(from = "nobody@example.com")))
        assertTrue(sample.matchesFilter(MailFilter(to = "ops@gridlink.me")))
        assertFalse(sample.matchesFilter(MailFilter(to = "sales@gridlink.me")))
    }

    @Test
    fun filterSheet_rendersFromAndToInputs_updatesChipLabel_andClearsWithDismissGlyph() {
        var current by mutableStateOf(MailFilter.none)
        rule.setContent {
            GridlinkApp(initialModeOverride = GridlinkMode.NIGHT) {
                GridlinkFilterBar(
                    filter = current,
                    onFilter = { current = it },
                )
            }
        }

        rule.onNodeWithText("Filter").performClick()
        rule.onNodeWithText("FROM (SENDER)").assertExists()
        rule.onNodeWithText("TO (RECIPIENT)").assertExists()

        val inputs = rule.onAllNodes(hasSetTextAction())
        inputs[0].performTextInput("alice@acme.com")
        rule.waitForIdle()
        assertEquals("alice@acme.com", current.from)
        rule.onNodeWithText("From: alice@acme.com").assertExists()

        inputs[1].performTextInput("tate@gridlink.me")
        rule.waitForIdle()
        assertEquals("tate@gridlink.me", current.to)
        rule.onNodeWithText("2 filters").assertExists()

        // Clear the From input via its inline clear button; only To remains active.
        rule.onAllNodes(hasContentDescription("Clear filters"))[0].performClick()
        rule.waitForIdle()
        assertEquals("", current.from)
        assertEquals("tate@gridlink.me", current.to)
        rule.onNodeWithText("To: tate@gridlink.me").assertExists()
        rule.onNodeWithContentDescription("Clear filters").performClick()
        rule.waitForIdle()
        assertEquals(MailFilter.none, current)
    }
}
