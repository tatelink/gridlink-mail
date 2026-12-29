package app.gridlink.ui.home

import app.gridlink.MailtoDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a `mailto:` link is allowed to put in front of the user, and what it is not.
 *
 * Since 2.1.15 the composer has CC and BCC lines, so each address lands on the line the link named.
 * 🔴 A blind address must still never reach TO or CC: that would disclose an address the link
 * deliberately hid, and it would be this app doing the disclosing.
 */
class MailtoDraftConversionTest {

    private fun mailto(
        to: String = "",
        cc: String = "",
        bcc: String = "",
        subject: String = "",
        body: String = "",
    ) = MailtoDraft(to = to, cc = cc, bcc = bcc, subject = subject, body = body).toGridlinkDraft(title = "Compose")

    @Test
    fun `a bcc address lands on the blind line and nowhere visible`() {
        val draft = mailto(to = "ada@gridlink.me", bcc = "hidden@example.com")
        assertEquals(listOf("ada@gridlink.me"), draft.recipients.map { it.email })
        assertEquals(listOf("hidden@example.com"), draft.bcc.map { it.email })
        assertTrue(
            "a blind recipient must not appear anywhere visible in the draft",
            "hidden@example.com" !in draft.recipients.joinToString { it.email + it.family } &&
                draft.cc.isEmpty() &&
                "hidden@example.com" !in draft.body &&
                "hidden@example.com" !in draft.subject &&
                "hidden@example.com" !in draft.recipientQuery,
        )
    }

    @Test
    fun `a bcc-only link produces a draft with no recipients at all`() {
        val draft = mailto(bcc = "hidden@example.com", subject = "Notes")
        assertTrue("nothing on TO is correct here", draft.recipients.isEmpty())
        assertEquals(listOf("hidden@example.com"), draft.bcc.map { it.email })
        assertEquals("Notes", draft.subject)
    }

    @Test
    fun `to and cc each land on their own line, in order`() {
        val draft = mailto(to = "ada@gridlink.me,  grace@gridlink.me", cc = "kay@example.com")
        assertEquals(listOf("ada@gridlink.me", "grace@gridlink.me"), draft.recipients.map { it.email })
        assertEquals(listOf("kay@example.com"), draft.cc.map { it.email })
    }

    /** An address listed twice (a `cc` repeating a `to`) must not become two chips. */
    @Test
    fun `a repeated address collapses, case-insensitively`() {
        val draft = mailto(to = "ada@gridlink.me", cc = "ADA@gridlink.me", bcc = "Ada@Gridlink.me")
        assertEquals(listOf("ada@gridlink.me"), draft.recipients.map { it.email })
        assertTrue(draft.cc.isEmpty() && draft.bcc.isEmpty())
    }

    /**
     * The composer's own address validator is deliberately loose, and it still refuses things that
     * are deliverable. Such an address has to survive the conversion: silently shrinking the draft
     * is the one outcome that is worse than showing an odd-looking chip.
     */
    @Test
    fun `an address the validator would refuse is kept anyway`() {
        val draft = mailto(to = "root@localhost")
        assertEquals(listOf("root@localhost"), draft.recipients.map { it.email })
    }

    @Test
    fun `blank and whitespace-only entries are dropped rather than becoming empty chips`() {
        val draft = mailto(to = "ada@gridlink.me, ,  ", cc = "  ")
        assertEquals(listOf("ada@gridlink.me"), draft.recipients.map { it.email })
        assertTrue(draft.cc.isEmpty())
    }

    @Test
    fun `subject and body carry across untouched`() {
        val draft = mailto(to = "ada@gridlink.me", subject = "Re: rota", body = "line one\nline two")
        assertEquals("Re: rota", draft.subject)
        assertEquals("line one\nline two", draft.body)
    }

    /**
     * 🔴 The gallery's suggestion frame needs a half-typed query ([GridlinkComposeDraft
     * .FreshSuggesting]). A link-driven draft must never carry one, or the composer opens with a
     * search for a sample contact sitting under chips the user did not type. This test predates the
     * seed moving off `Fresh` and stays as the guard against it moving back.
     */
    @Test
    fun `the recipient search box starts empty`() {
        assertEquals("", mailto(to = "ada@gridlink.me").recipientQuery)
    }

    /** A share arrives as subject and body with no address, and must not invent one. */
    @Test
    fun `a share with no address produces an empty recipient list and no attachments`() {
        val draft = mailto(subject = "A photo", body = "look at this")
        assertTrue(draft.recipients.isEmpty())
        assertTrue("the Gridlink composer has no attachment path", draft.attachments.isEmpty())
    }

    /** Nothing here is editing a stored draft, so nothing may claim a draft's server id. */
    @Test
    fun `the draft is new, not an edit of a stored one`() {
        assertEquals(null, mailto(to = "ada@gridlink.me").draftEmailId)
    }
}
