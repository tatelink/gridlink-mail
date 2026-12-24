package app.gridlink.core.data.account

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [resolveDelivery]: an install that never chose keeps exactly what 2.1.11 did (the old
 * "Push for all accounts" switch), and once any account has a choice the old switch stops deciding.
 */
class AccountDeliveryTest {

    private fun resolve(
        stored: AccountDelivery? = null,
        id: String = "b",
        current: String? = "a",
        pushAll: Boolean = false,
        perAccount: Boolean = false,
    ) = resolveDelivery(stored, id, current, pushAll, perAccount)

    @Test fun `never chosen, push-all off, the current account is instant`() {
        assertEquals(AccountDelivery.INSTANT, resolve(id = "a"))
    }

    @Test fun `never chosen, push-all off, any other account is only read on opening`() {
        assertEquals(AccountDelivery.ON_OPEN, resolve())
    }

    @Test fun `never chosen, push-all on, every account is instant`() {
        assertEquals(AccountDelivery.INSTANT, resolve(pushAll = true))
    }

    @Test fun `an account's own choice always wins`() {
        assertEquals(AccountDelivery.PERIODIC, resolve(stored = AccountDelivery.PERIODIC, id = "a"))
        assertEquals(AccountDelivery.ON_OPEN, resolve(stored = AccountDelivery.ON_OPEN, pushAll = true))
        assertEquals(
            AccountDelivery.MANUAL,
            resolve(stored = AccountDelivery.MANUAL, id = "a", pushAll = true, perAccount = true),
        )
    }

    @Test fun `after the first choice, an account added later starts on instant`() {
        assertEquals(AccountDelivery.INSTANT, resolve(perAccount = true))
    }

    @Test fun `manual and on-open are excluded from background watch while instant and periodic are watched`() {
        assertTrue(AccountDelivery.INSTANT.isBackgroundWatched)
        assertTrue(AccountDelivery.PERIODIC.isBackgroundWatched)
        assertFalse(AccountDelivery.ON_OPEN.isBackgroundWatched)
        assertFalse(AccountDelivery.MANUAL.isBackgroundWatched)
    }

    @Test fun `StoredAccount round-trips MANUAL delivery through JSON`() {
        val account = StoredAccount(
            id = "acc-manual",
            server = "https://mail.example.org",
            username = "manual@example.org",
            delivery = AccountDelivery.MANUAL,
        )
        val encoded = Json.encodeToString(account)
        val decoded = Json.decodeFromString<StoredAccount>(encoded)
        assertEquals(AccountDelivery.MANUAL, decoded.delivery)
    }
}
