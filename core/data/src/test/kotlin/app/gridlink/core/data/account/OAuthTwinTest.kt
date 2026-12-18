package app.gridlink.core.data.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** GitHub #48: a second OAuth sign-in for a stored mailbox must find it, never add a twin. */
class OAuthTwinTest {

    private val outlook = StoredAccount(
        id = "outlook-1",
        server = "",
        username = "Sam.Doe@outlook.com",
        protocol = MailProtocol.IMAP,
        imapHost = "outlook.office365.com",
    )
    private val jmap = StoredAccount(id = "jmap-1", server = "https://mail.example.org", username = "alex@example.org")
    private val shared = jmap.copy(id = "shared-1", loginId = "jmap-1")

    private fun find(protocol: MailProtocol, server: String, imapHost: String, user: String) =
        findOAuthTwin(listOf(shared, outlook, jmap), protocol, server, imapHost, user)?.id

    @Test fun sameOutlookAddressMatchesWhateverItsCase() {
        assertEquals("outlook-1", find(MailProtocol.IMAP, "", "outlook.office365.com", " sam.doe@OUTLOOK.com "))
    }

    @Test fun otherOutlookAddressIsNew() {
        assertNull(find(MailProtocol.IMAP, "", "outlook.office365.com", "other@outlook.com"))
    }

    @Test fun sameAddressOnAnotherImapHostIsNew() {
        assertNull(find(MailProtocol.IMAP, "", "imap.example.org", "sam.doe@outlook.com"))
    }

    @Test fun jmapMatchesOnServerAndNeverOnASharedSubAccount() {
        assertEquals("jmap-1", find(MailProtocol.JMAP, "https://mail.example.org", "", "alex@example.org"))
        assertNull(find(MailProtocol.JMAP, "https://other.example.org", "", "alex@example.org"))
    }

    @Test fun protocolMustMatch() {
        assertNull(find(MailProtocol.JMAP, "", "outlook.office365.com", "sam.doe@outlook.com"))
    }

    @Test fun blankAddressNeverMatches() {
        assertNull(find(MailProtocol.IMAP, "", "outlook.office365.com", "  "))
    }
}
