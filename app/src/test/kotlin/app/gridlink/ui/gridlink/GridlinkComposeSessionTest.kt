package app.gridlink.ui.gridlink

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.SavedStateHandle
import app.gridlink.ui.theme.GridlinkMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Verifies that an open composer and its live edited buffer ([LiveComposeEdits]) survive
 * configuration changes (fold/unfold, screen rotation) and process death via [SavedStateHandle]
 * until the user explicitly closes, sends, or schedules the draft.
 */
@RunWith(RobolectricTestRunner::class)
class GridlinkComposeSessionTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun codecRoundTrip_preservesBodyTextCursorSpansPicturesRecipientsAndReplyQuote() {
        val fixture = CodecRoundTripFixture()
        val originalHandle = SavedStateHandle()
        val session = GridlinkComposeSession(originalHandle)
        session.open(fixture.request)
        session.updateEdits(fixture.edited(session.sessionNonce))

        // Simulate process death + recreation by copying SavedStateHandle keys into a fresh handle.
        val restoredMap = originalHandle.keys().associateWith { key -> originalHandle.get<Any?>(key) }
        val recreatedSession = GridlinkComposeSession(SavedStateHandle(restoredMap))

        assertNotNull(recreatedSession.composing)
        assertEquals(fixture.request, recreatedSession.composing)
        assertEquals(fixture.quote, recreatedSession.composing!!.draft.quoted)
        assertEquals(listOf("msg-1@acme.example"), recreatedSession.composing!!.draft.inReplyTo)

        val restoredEdits = recreatedSession.liveEdits
        assertNotNull(restoredEdits)
        assertEquals(fixture.editedBody, restoredEdits!!.bodyText)
        assertEquals(7, restoredEdits.bodySelectionStart)
        assertEquals(13, restoredEdits.bodySelectionEnd)
        assertEquals(fixture.spans, restoredEdits.bodySpans)
        assertEquals(listOf(fixture.picture), restoredEdits.pictures)
        assertEquals(listOf(fixture.toContact), restoredEdits.recipients)
        assertEquals("carol@acme", restoredEdits.toInput)
        assertEquals(5, restoredEdits.toSelectionStart)
        assertEquals(10, restoredEdits.toSelectionEnd)
        assertEquals(listOf(fixture.ccContact), restoredEdits.cc)
        assertEquals("Re: Ship check (updated)", restoredEdits.subject)
        assertEquals(4, restoredEdits.subjectSelectionStart)
        assertEquals(8, restoredEdits.subjectSelectionEnd)
        assertTrue(restoredEdits.omitHtmlSignature)
        assertTrue(restoredEdits.scheduling)
        assertEquals(GridlinkComposeField.BODY, restoredEdits.focused)
        assertEquals(GridlinkFrom("acc-work", "ops@work.test"), restoredEdits.from)

        recreatedSession.clear()
        assertNull(recreatedSession.composing)
        assertNull(recreatedSession.liveEdits)
    }

    @Test
    fun initialComposeSeed_runsOnceAndDoesNotResurrectAfterClose() {
        val handle = SavedStateHandle()
        val first = GridlinkComposeSession(handle)
        first.seedInitialIfNeeded(GridlinkComposeRequest(GridlinkComposeDraft.Reply))
        assertNotNull(first.composing)

        first.clear()
        assertNull(first.composing)

        val recreatedMap = handle.keys().associateWith { key -> handle.get<Any?>(key) }
        val afterRotation = GridlinkComposeSession(SavedStateHandle(recreatedMap))
        afterRotation.seedInitialIfNeeded(GridlinkComposeRequest(GridlinkComposeDraft.Reply))
        assertNull(afterRotation.composing)
    }

    @Test
    fun composeScreen_survivesActivityRecreationWithTypedTextRecipientsAndDismissedHtmlSig() {
        val accounts = sampleFromAccounts()
        val firstHandle = SavedStateHandle()
        val firstSession = GridlinkComposeSession(firstHandle)
        firstSession.open(
            GridlinkComposeRequest(
                draft = GridlinkComposeDraft.Fresh.copy(
                    subject = "Ship check",
                    body = "Initial note.",
                    from = GridlinkFrom("corp", "tate@corp.test"),
                ),
                focus = GridlinkComposeField.NONE,
            ),
        )

        var activeSession by mutableStateOf<GridlinkComposeSession?>(firstSession)
        val sentRequests = mutableListOf<GridlinkComposeRequest>()
        setComposeSessionContent(accounts, { activeSession }, sentRequests)

        // Type an extra recipient, edit subject & body, and dismiss the HTML signature card.
        val fields = rule.onAllNodes(hasSetTextAction())
        fields[0].performTextInput("ops@gridlink.me ")
        fields[1].performTextInput(" - unfolded")
        fields[2].performTextInput(" Extra fold test.")
        rule.onNodeWithContentDescription("Remove signature from this message").performClick()
        rule.waitForIdle()

        // Tear down composition completely (simulating Activity destroy on fold/rotation)...
        val snapshot = firstHandle.keys().associateWith { key -> firstHandle.get<Any?>(key) }
        activeSession = null
        rule.waitForIdle()

        // ...and recreate from SavedStateHandle alone.
        val restoredSession = GridlinkComposeSession(SavedStateHandle(snapshot))
        assertNotNull(restoredSession.composing)
        activeSession = restoredSession
        rule.waitForIdle()

        rule.onNodeWithContentDescription("Remove ops@gridlink.me").assertExists()
        val restoredFields = rule.onAllNodes(hasSetTextAction())
        restoredFields[1].assert(hasText("Ship check - unfolded"))
        restoredFields[2].assert(hasText("Initial note. Extra fold test."))
        rule.onAllNodes(hasTestTag("gridlink-compose-html-signature")).assertCountEquals(0)

        // Sending clears the session so a subsequent rotation stays closed.
        rule.onNodeWithContentDescription("Send").performClick()
        rule.waitForIdle()
        assertEquals(1, sentRequests.size)
        assertNull(restoredSession.composing)
        assertNull(restoredSession.liveEdits)
        assertFalse(sentRequests.single().draft.recipients.none { it.email == "ops@gridlink.me" })
    }

    private fun setComposeSessionContent(
        accounts: List<GridlinkFromAccount>,
        sessionProvider: () -> GridlinkComposeSession?,
        sentRequests: MutableList<GridlinkComposeRequest>,
    ) {
        rule.setContent {
            GridlinkApp(initialModeOverride = GridlinkMode.NIGHT) {
                val current = sessionProvider()
                val req = current?.composing
                if (current != null && req != null) {
                    GridlinkComposeScreen(
                        onClose = { current.clear() },
                        onSend = {
                            sentRequests += it
                            current.clear()
                        },
                        draft = req.draft,
                        initialFocus = req.focus,
                        initiallyScheduling = req.scheduling,
                        fromChoices = accounts,
                        session = current,
                    )
                }
            }
        }
    }
}

private class CodecRoundTripFixture {
    val toContact = gridlinkTypedRecipient("alice@acme.example")!!
    val ccContact = gridlinkTypedRecipient("bob@acme.example")!!
    val picture = GridlinkPicture(
        cid = "pic-001@gridlink",
        size = GridlinkPictureSize.MEDIUM,
        alt = "System diagram",
        sourceWidth = 1280,
        sourceHeight = 720,
    )
    val spans = listOf(
        GridlinkSpan(start = 0, end = 6, mark = GridlinkMark.BOLD),
        GridlinkSpan(start = 7, end = 13, mark = GridlinkMark.LINK, href = "https://gridlink.me"),
    )
    val quote = GridlinkQuote(
        attribution = "On Tue, Dec 22, 2026 at 9:14 AM, Alice <alice@acme.example> wrote:",
        html = "<blockquote>Can we ship 2.1.14 today?</blockquote>",
        text = "Can we ship 2.1.14 today?",
    )
    val editedBody = "Urgent update\n${GRIDLINK_PICTURE_CHAR}\nFollow-up notes"
    val request = GridlinkComposeRequest(
        draft = GridlinkComposeDraft(
            title = "Reply",
            recipients = listOf(toContact),
            recipientQuery = "",
            subject = "Re: Ship check",
            body = "Initial reply",
            quoted = quote,
            attachments = listOf(GridlinkAttachment("report.pdf", "120 KB", id = "staged:7")),
            draftEmailId = "draft-99",
            bodySpans = spans,
            from = GridlinkFrom("acc-work", "tate@work.test"),
            draftAccountId = "acc-work",
            cc = listOf(ccContact),
            inReplyTo = listOf("msg-1@acme.example"),
            references = listOf("root@acme.example", "msg-1@acme.example"),
            pictures = listOf(picture),
            signatureHtml = "<div class=\"gridlink_sig\">-- <br><b>Tate</b></div>",
            omitHtmlSignature = false,
        ),
        focus = GridlinkComposeField.BODY,
        scheduling = false,
    )

    fun edited(nonce: Long) = LiveComposeEdits(
        sessionNonce = nonce,
        from = GridlinkFrom("acc-work", "ops@work.test"),
        recipients = listOf(toContact),
        toInput = "carol@acme",
        toSelectionStart = 5,
        toSelectionEnd = 10,
        cc = listOf(ccContact),
        ccBccOpen = true,
        subject = "Re: Ship check (updated)",
        subjectSelectionStart = 4,
        subjectSelectionEnd = 8,
        bodyText = editedBody,
        bodySelectionStart = 7,
        bodySelectionEnd = 13,
        bodySpans = spans,
        pictures = listOf(picture),
        attachments = listOf(GridlinkAttachment("report.pdf", "120 KB", id = "staged:7")),
        omitHtmlSignature = true,
        seededSignature = null,
        signatureEvaluated = true,
        focused = GridlinkComposeField.BODY,
        scheduling = true,
    )
}

private fun sampleFromAccounts(): List<GridlinkFromAccount> = listOf(
    GridlinkFromAccount(
        accountId = "corp",
        label = "Company",
        identities = listOf(
            GridlinkFromIdentity(
                name = "Tate",
                email = "tate@corp.test",
                signature = "Tate",
                signatureHtml = "<div><b>Tate Corp</b></div>",
            ),
        ),
        defaultEmail = "tate@corp.test",
    ),
    GridlinkFromAccount(
        accountId = "alt",
        label = "Alt",
        identities = listOf(GridlinkFromIdentity("Alt", "alt@corp.test")),
        defaultEmail = "alt@corp.test",
    ),
)
