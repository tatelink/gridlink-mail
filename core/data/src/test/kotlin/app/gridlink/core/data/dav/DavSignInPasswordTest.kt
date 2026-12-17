package app.gridlink.core.data.dav

import app.gridlink.core.data.account.AccountCredentials
import app.gridlink.core.data.account.AuthType
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which password calendars and contacts sign in with. */
class DavSignInPasswordTest {
    private fun account(authType: AuthType, dav: String = "") =
        AccountCredentials("mail.example.com", "me", "mail-secret", authType = authType, davPassword = dav)

    @Test fun theMailPasswordServesBoth_untilCalendarsHaveTheirOwn() {
        assertEquals("mail-secret", account(AuthType.BASIC).davSignInPassword())
        assertEquals("dav-secret", account(AuthType.BASIC, dav = "dav-secret").davSignInPassword())
    }

    @Test fun aTokenIsNeverOfferedAsAPassword_butARealOneIs() {
        for (type in listOf(AuthType.OAUTH, AuthType.API_TOKEN)) {
            assertEquals("", account(type).davSignInPassword())
            assertEquals("dav-secret", account(type, dav = "dav-secret").davSignInPassword())
        }
    }
}
