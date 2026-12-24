package app.gridlink.ui.gridlink

import android.content.Context
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import app.gridlink.ui.theme.GridlinkMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.ZonedDateTime

/**
 * The composer, driven by tap and keyboard with every callback the host wires recorded: the
 * contract between this screen and its caller. Recipients chip from a typed address on its
 * separator, from the book's suggestions, or from the "Not in your contacts" row; Send hands back
 * the request that would reopen this exact composer (a typed, un-chipped address folded in); Close
 * hands back null for an untouched or emptied-again draft and the edits otherwise; the schedule
 * sheet's presets report the moment they name; a reply draft draws its quote and its attachments.
 * Sending is never refused here (the host's sender owns the refusals and hands them back as
 * [GridlinkComposeScreen]'s `error`), so an empty composer still reports an empty draft.
 *
 * Outside the real application: the book is the sample book, there is no signature store and no
 * device contacts, which is what the screen is documented to tolerate. The file picker cannot
 * return a file under Robolectric, so attachments are seeded through the draft. JVM-hosted, no
 * device.
 */
@RunWith(RobolectricTestRunner::class)
class GridlinkComposeScreenTest {

    @get:Rule
    val rule = createComposeRule()

    private val closed = mutableListOf<GridlinkComposeRequest?>()
    private val sent = mutableListOf<GridlinkComposeRequest>()
    private val scheduled = mutableListOf<Pair<GridlinkComposeRequest, Long>>()

    private fun show(
        draft: GridlinkComposeDraft = GridlinkComposeDraft.Fresh,
        // No field focused, so the bottom bar (Attach, the large Send) is on screen; the default
        // focus lands in TO and swaps it for the header's Send.
        initialFocus: GridlinkComposeField = GridlinkComposeField.NONE,
        initiallyScheduling: Boolean = false,
        error: String? = null,
        fromChoices: List<GridlinkFromAccount> = emptyList(),
    ) {
        rule.setContent {
            GridlinkApp(initialModeOverride = GridlinkMode.DAY) {
                GridlinkComposeScreen(
                    onClose = { closed += it },
                    onSend = { sent += it },
                    onSchedule = { request, millis -> scheduled += request to millis },
                    draft = draft,
                    initialFocus = initialFocus,
                    initiallyScheduling = initiallyScheduling,
                    error = error,
                    fromChoices = fromChoices,
                )
            }
        }
    }

    // The three editors have no labels of their own; they sit in composition order.
    private fun toField() = rule.onAllNodes(hasSetTextAction())[0]
    private fun subjectField() = rule.onAllNodes(hasSetTextAction())[1]
    private fun messageField() = rule.onAllNodes(hasSetTextAction())[2]

    /** Header Send and bottom Send swap with focus, through an animation; let it finish first. */
    private fun tapSend() {
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Send").performClick()
    }

    @Test
    fun fresh_showsAnEmptyComposer_withAttachAndSendBelow() {
        show()
        rule.onNodeWithText("Compose").assertExists()
        rule.onNodeWithContentDescription("Close").assertExists()
        rule.onNodeWithText("TO").assertExists()
        rule.onNodeWithText("SUBJECT").assertExists()
        rule.onNodeWithText("Message").assertExists()
        rule.onNodeWithContentDescription("Attach a file").assertExists()
        rule.onNodeWithContentDescription("Send").assertExists()
        rule.onNodeWithText("Not in your contacts").assertDoesNotExist()
    }

    @Test
    fun sendWithNothingTyped_stillReportsAnEmptyDraft_theHostRefuses() {
        show()
        tapSend()
        assertEquals(1, sent.size)
        val draft = sent.single().draft
        assertTrue(draft.recipients.isEmpty())
        assertEquals("", draft.subject)
        assertEquals("", draft.body)
        assertTrue("send never closes by itself", closed.isEmpty())
    }

    @Test
    fun typedAddress_chipsOnItsSeparator_andTheChipCanBeRemoved() {
        show()
        toField().performTextInput("b@gridlink.me ")
        rule.onNodeWithContentDescription("Remove b@gridlink.me").assertExists()
        rule.onNodeWithText("b@gridlink.me").assertExists()
        rule.onNodeWithText("Not in your contacts").assertDoesNotExist()

        rule.onNodeWithContentDescription("Remove b@gridlink.me").performClick()
        rule.onNodeWithContentDescription("Remove b@gridlink.me").assertDoesNotExist()
    }

    @Test
    fun typedAddressStillInTheField_isFoldedIntoSend_withTheQueryCleared() {
        show()
        toField().performTextInput("b@gridlink.me")
        subjectField().performTextInput("Schedule")
        tapSend()
        val request = sent.single()
        assertEquals(listOf("b@gridlink.me"), request.draft.recipients.map { it.email })
        assertEquals("", request.draft.recipientQuery)
        assertEquals("Schedule", request.draft.subject)
        // Blank on the draft: the header draws the screen's own name for it, in the reader's language.
        assertEquals("", request.draft.title)
    }

    @Test
    fun partialName_offersTheBooksWordPrefixMatches_andATapChipsOne() {
        show()
        toField().performTextInput("ma")
        rule.onNodeWithText("Malcolm Bexley").assertExists()
        rule.onNodeWithText("Thea Maddox").assertExists()
        rule.onNodeWithText("Marden Halloway").assertExists()
        rule.onNodeWithText("m.bexley@gridlink.me").assertExists()

        rule.onNodeWithText("Malcolm Bexley").performClick()
        rule.onNodeWithContentDescription("Remove Malcolm Bexley").assertExists()
        rule.onNodeWithText("M. Bexley").assertExists()
        // The query is spent on the chip, so the other suggestions go.
        rule.onNodeWithText("Thea Maddox").assertDoesNotExist()
    }

    @Test
    fun unknownAddress_isOfferedAsNotInContacts_andATapChipsIt() {
        show()
        toField().performTextInput("zz@gridlink.me")
        rule.onNodeWithText("Not in your contacts").assertExists()
        rule.onNode(hasText("zz@gridlink.me") and hasText("Not in your contacts")).performClick()
        rule.onNodeWithContentDescription("Remove zz@gridlink.me").assertExists()
        rule.onNodeWithText("Not in your contacts").assertDoesNotExist()
    }

    @Test
    fun closeUntouched_reportsNull() {
        show()
        rule.onNodeWithContentDescription("Close").performClick()
        assertEquals(1, closed.size)
        assertNull(closed.single())
    }

    @Test
    fun closeAfterAnEdit_carriesTheEdit_andEmptiedAgainReportsNull() {
        show()
        subjectField().performTextInput("Hello")
        messageField().performTextInput("First line.")
        rule.onNodeWithContentDescription("Close").performClick()
        val kept = closed.single()
        assertNotNull(kept)
        assertEquals("Hello", kept!!.draft.subject)
        assertEquals("First line.", kept.draft.body)

        // Emptied again: a fresh draft that says nothing is nothing worth keeping.
        subjectField().performTextClearance()
        messageField().performTextClearance()
        rule.onNodeWithContentDescription("Close").performClick()
        assertEquals(2, closed.size)
        assertNull(closed[1])
    }

    @Test
    fun aRefusalFromTheHost_isShownOnTheComposer() {
        show(error = "Add someone to send this to.")
        rule.onNodeWithText("Add someone to send this to.").assertIsDisplayed()
    }

    @Test
    fun scheduling_offersThePresets_andTomorrowReportsItsMoment() {
        show(initiallyScheduling = true)
        // The time is spelt the phone's way (the ICU of the test SDK puts a narrow no-break space
        // before "AM"), so it is read off the presets rather than typed out here.
        val context = ApplicationProvider.getApplicationContext<Context>()
        val expected = gridlinkSchedulePresets(context, ZonedDateTime.now()).first { it.label == "Tomorrow" }
        rule.onNodeWithText("SEND LATER").assertExists()
        rule.onNodeWithText("Tomorrow").assertExists()
        rule.onNodeWithText(expected.time).assertExists()
        rule.onNodeWithText("Pick a time").assertExists()

        rule.onNodeWithText("Tomorrow").performClick()
        val (request, millis) = scheduled.single()
        assertEquals(expected.millis, millis)
        assertEquals(GridlinkComposeDraft.Fresh.title, request.draft.title)
        assertTrue("schedule never closes by itself", closed.isEmpty())
    }

    @Test
    fun replyDraft_drawsItsQuoteAndAttachment_andRemoveDropsTheAttachment() {
        show(draft = GridlinkComposeDraft.Reply)
        rule.onNodeWithText("Reply").assertExists()
        rule.onNodeWithText(GridlinkComposeDraft.Reply.quoted!!.attribution).assertExists()
        rule.onNodeWithText(GridlinkComposeDraft.Reply.quoted!!.text).assertExists()
        rule.onNodeWithText("wk32_schedule_1155.pdf").assertExists()
        rule.onNodeWithText("84 KB").assertExists()
        messageField().assert(hasText(GridlinkComposeDraft.Reply.body))

        rule.onNodeWithContentDescription("Remove wk32_schedule_1155.pdf").performClick()
        rule.onNodeWithText("wk32_schedule_1155.pdf").assertDoesNotExist()
        tapSend()
        assertTrue(sent.single().draft.attachments.isEmpty())
        assertEquals("Reply", sent.single().draft.title)
    }

    @Test
    fun focusInTheBody_showsTheFormatToolbar_andMovesSendToTheHeader() {
        show(initialFocus = GridlinkComposeField.BODY)
        rule.waitForIdle()
        listOf(
            "Bold", "Italic", "Underline", "Strikethrough", "Bulleted list", "Numbered list",
            "Quote", "Heading", "Subheading", "Link",
        ).forEach { rule.onNodeWithContentDescription(it).assertExists() }
        rule.onNodeWithContentDescription("Send").assertExists()
        rule.onNodeWithContentDescription("Attach a file").assertDoesNotExist()
    }

    // ---- From line ----

    private val twoAccounts = listOf(
        GridlinkFromAccount(
            accountId = "work",
            label = "Work",
            identities = listOf(GridlinkFromIdentity("Tate", "tate@work.test")),
            defaultEmail = "tate@work.test",
        ),
        GridlinkFromAccount(
            accountId = "home",
            label = "Home",
            identities = listOf(GridlinkFromIdentity("", "me@home.test")),
            defaultEmail = "me@home.test",
        ),
    )

    @Test fun `one address in total keeps the composer without a From line`() {
        show(fromChoices = twoAccounts.take(1))
        rule.onAllNodes(hasTestTag("gridlink-compose-from")).assertCountEquals(0)
    }

    @Test fun `the From line shows the active account's address by default`() {
        show(fromChoices = twoAccounts)
        rule.onNodeWithTag("gridlink-compose-from").assertIsDisplayed()
        rule.onNodeWithText("Tate <tate@work.test>").assertIsDisplayed()
    }

    @Test fun `a reply opens as the account the message arrived at`() {
        show(draft = GridlinkComposeDraft.Fresh.copy(from = GridlinkFrom("home")), fromChoices = twoAccounts)
        rule.onNodeWithText("me@home.test").assertIsDisplayed()
    }

    @Test fun `picking another address sends as that address`() {
        show(fromChoices = twoAccounts)
        rule.onNodeWithTag("gridlink-compose-from").performClick()
        rule.onNodeWithTag("gridlink-from-1-me@home.test").performClick()
        rule.waitForIdle()
        tapSend()
        assertEquals(GridlinkFrom("home", "me@home.test"), sent.single().draft.from)
    }

    @Test fun `sending untouched still names the address explicitly`() {
        show(fromChoices = twoAccounts)
        tapSend()
        assertEquals(GridlinkFrom("work", "tate@work.test"), sent.single().draft.from)
    }

    @Test
    fun aReplyAllsCcRow_showsTheCopiedPeople_andSendKeepsThemInCcWithTheThreading() {
        val draft = GridlinkComposeDraft.Fresh.copy(
            title = "Reply all",
            recipients = listOf(gridlinkTypedRecipient("b@gridlink.me")!!),
            cc = listOf(gridlinkTypedRecipient("c@gridlink.me")!!, gridlinkTypedRecipient("d@gridlink.me")!!),
            subject = "Re: Plan",
            inReplyTo = listOf("orig@example.com"),
            references = listOf("root@example.com", "orig@example.com"),
        )
        show(draft = draft)
        rule.onNodeWithText("CC").assertExists()
        rule.onNodeWithContentDescription("Remove d@gridlink.me").performClick()
        tapSend()
        val sentDraft = sent.single().draft
        assertEquals(listOf("b@gridlink.me"), sentDraft.recipients.map { it.email })
        assertEquals(listOf("c@gridlink.me"), sentDraft.cc.map { it.email })
        assertEquals(listOf("orig@example.com"), sentDraft.inReplyTo)
        assertEquals(listOf("root@example.com", "orig@example.com"), sentDraft.references)
    }

    @Test
    fun noCc_drawsNoCcRow() {
        show()
        rule.onNodeWithText("CC").assertDoesNotExist()
    }

    // ---- Rich HTML Signatures & From switching ----

    private val plainVsHtmlAccounts = listOf(
        GridlinkFromAccount(
            accountId = "plain",
            label = "Personal",
            identities = listOf(
                GridlinkFromIdentity(
                    name = "Tate",
                    email = "tate@personal.test",
                    signature = "Tate Personal",
                    signatureHtml = "",
                ),
            ),
            defaultEmail = "tate@personal.test",
        ),
        GridlinkFromAccount(
            accountId = "corp",
            label = "Company",
            identities = listOf(
                GridlinkFromIdentity(
                    name = "Tate Corp",
                    email = "tate@corp.test",
                    signature = "Tate Corp",
                    signatureHtml = "<table><tr><td><b>Tate Corp</b></td></tr></table>",
                ),
            ),
            defaultEmail = "tate@corp.test",
        ),
    )

    @Test
    fun htmlSignatureIdentity_rendersHtmlCardWithoutPollutingBodyField_andRemoveOmitsIt() {
        show(
            draft = GridlinkComposeDraft.Fresh.copy(from = GridlinkFrom("corp", "tate@corp.test")),
            fromChoices = plainVsHtmlAccounts,
        )
        rule.waitForIdle()
        rule.onNodeWithTag("gridlink-compose-html-signature").assertExists()
        rule.onNodeWithText("HTML SIGNATURE").assertExists()
        // Body editor stays completely clean of stripped plain-text signature clutter.
        messageField().assert(hasText(""))

        messageField().performTextInput("Hello from company")
        tapSend()
        val firstSent = sent.single().draft
        assertEquals("Hello from company", firstSent.body)
        assertEquals(
            "<div class=\"gridlink_sig\">-- <br><table><tr><td><b>Tate Corp</b></td></tr></table></div>",
            firstSent.signatureHtml,
        )

        // Tapping × removes the HTML signature for this draft.
        rule.onNodeWithContentDescription("Remove signature from this message").performClick()
        rule.onAllNodes(hasTestTag("gridlink-compose-html-signature")).assertCountEquals(0)
        tapSend()
        val secondSent = sent.last().draft
        assertNull(secondSent.signatureHtml)
        assertTrue(secondSent.omitHtmlSignature)
    }

    @Test
    fun switchingFromPlainIdentityToHtmlIdentity_stripsPlainSignatureAndShowsHtmlCard() {
        show(fromChoices = plainVsHtmlAccounts)
        rule.waitForIdle()
        // Initially on plain-text identity: body holds plain signature, no HTML card.
        messageField().assert(hasText("\n\n-- \nTate Personal"))
        rule.onAllNodes(hasTestTag("gridlink-compose-html-signature")).assertCountEquals(0)

        // Switch From to HTML-signed company identity: plain tail stripped, HTML card shown.
        rule.onNodeWithTag("gridlink-compose-from").performClick()
        rule.onNodeWithTag("gridlink-from-1-tate@corp.test").performClick()
        rule.waitForIdle()
        messageField().assert(hasText(""))
        rule.onNodeWithTag("gridlink-compose-html-signature").assertExists()

        // Switch back to plain-text identity: HTML card gone, plain signature restored.
        rule.onNodeWithTag("gridlink-compose-from").performClick()
        rule.onNodeWithTag("gridlink-from-0-tate@personal.test").performClick()
        rule.waitForIdle()
        rule.onAllNodes(hasTestTag("gridlink-compose-html-signature")).assertCountEquals(0)
        messageField().assert(hasText("\n\n-- \nTate Personal"))
    }
}
