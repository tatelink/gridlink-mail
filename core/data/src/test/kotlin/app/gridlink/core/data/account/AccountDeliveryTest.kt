package app.gridlink.core.data.account

import org.junit.Assert.assertEquals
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
    }

    @Test fun `after the first choice, an account added later starts on instant`() {
        assertEquals(AccountDelivery.INSTANT, resolve(perAccount = true))
    }
}
