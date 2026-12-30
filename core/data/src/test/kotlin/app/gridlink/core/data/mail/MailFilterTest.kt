package app.gridlink.core.data.mail

import app.gridlink.core.jmap.model.Email
import app.gridlink.core.jmap.model.EmailAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MailFilterTest {

    @Test
    fun blankFromAndTo_countAsInactive() {
        val blank = MailFilter(from = "   ", to = "\t ")
        assertFalse(blank.hasFrom)
        assertFalse(blank.hasTo)
        assertTrue(blank.isEmpty)
        assertFalse(blank.isActive)
        assertEquals(0, blank.count)
    }

    @Test
    fun activeFromAndTo_incrementFilterCountAlongsideFlagsAndTag() {
        val fromOnly = MailFilter(from = "alice@acme.example")
        assertTrue(fromOnly.hasFrom)
        assertFalse(fromOnly.hasTo)
        assertTrue(fromOnly.isActive)
        assertEquals(1, fromOnly.count)

        val toOnly = MailFilter(to = "Billing")
        assertFalse(toOnly.hasFrom)
        assertTrue(toOnly.hasTo)
        assertEquals(1, toOnly.count)

        val combined = MailFilter(
            unread = true,
            starred = true,
            hasAttachment = true,
            tag = "urgent",
            from = "alice",
            to = "bob",
        )
        assertEquals(6, combined.count)
    }

    @Test
    fun emailMatchesFilter_checksSenderRecipientsAndFlagsWithAndSemantics() {
        val email = Email(
            id = "m-1",
            from = listOf(EmailAddress(name = "Alice Vance", email = "alice@dalton.example")),
            to = listOf(EmailAddress(name = "Operations Desk", email = "ops@gridlink.me")),
            cc = listOf(EmailAddress(name = "Finance Team", email = "finance@gridlink.me")),
            hasAttachment = true,
            keywords = mapOf("\$flagged" to true, "tax-2026" to true),
        )

        assertTrue(email.matchesFilter(MailFilter.none))
        assertTrue(email.matchesFilter(MailFilter(from = "ALICE")))
        assertTrue(email.matchesFilter(MailFilter(from = "dalton.example")))
        assertFalse(email.matchesFilter(MailFilter(from = "bob@dalton.example")))

        // Matches To and Cc by display name or email address.
        assertTrue(email.matchesFilter(MailFilter(to = "operations")))
        assertTrue(email.matchesFilter(MailFilter(to = "finance@gridlink.me")))
        // JSON property names ("email", "name") never false-match unrelated recipients.
        assertFalse(email.matchesFilter(MailFilter(to = "email")))
        assertFalse(email.matchesFilter(MailFilter(to = "name")))

        // AND semantics across flags + tag + from + to.
        assertTrue(
            email.matchesFilter(
                MailFilter(
                    unread = true,
                    starred = true,
                    hasAttachment = true,
                    tag = "tax-2026",
                    from = "vance",
                    to = "ops@gridlink.me",
                ),
            ),
        )
        val seenCopy = email.copy(keywords = email.keywords + ("\$seen" to true))
        assertFalse(
            seenCopy.matchesFilter(
                MailFilter(unread = true, from = "vance", to = "ops@gridlink.me"),
            ),
        )
    }

    @Test
    fun subjectAndText_countAsFilters_andMatchTheirOwnFieldOnly() {
        val both = MailFilter(subject = " invoice ", text = "due")
        assertTrue(both.hasSubject && both.hasText && both.hasTyped && both.isActive)
        assertEquals(2, both.count)
        assertTrue(MailFilter(subject = " ", text = "\t").isEmpty)

        val email = Email(id = "m-2", subject = "Your Invoice", preview = "Payment is due Friday")
        assertTrue(email.matchesFilter(both))
        assertFalse(email.matchesFilter(MailFilter(subject = "due")))
        assertFalse(email.matchesFilter(MailFilter(text = "invoice")))
        assertFalse(Email(id = "m-3").matchesFilter(MailFilter(subject = "x")))
    }
}
