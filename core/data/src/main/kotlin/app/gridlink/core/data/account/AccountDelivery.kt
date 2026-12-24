package app.gridlink.core.data.account

import kotlinx.serialization.Serializable

/**
 * How one account gets its new mail (support request 12-17-2026: 15 accounts, push wanted on a few).
 *
 * - [INSTANT]: a live connection (IMAP IDLE / JMAP EventSource) or UnifiedPush, plus the 30-minute
 *   safety poll. The global Battery saver still turns every INSTANT account into a 30-minute one.
 * - [PERIODIC]: the 30-minute background check only, no connection held open.
 * - [ON_OPEN]: nothing in the background; the account is read while the app is open.
 * - [MANUAL]: checked only when the user pulls down to refresh; no background or launch checks, and
 *   no new-mail notifications.
 */
@Serializable
enum class AccountDelivery {
    INSTANT,
    PERIODIC,
    ON_OPEN,
    MANUAL,
    ;

    /** True when background push or the 30-minute worker watches this account. */
    val isBackgroundWatched: Boolean
        get() = this == INSTANT || this == PERIODIC
}

/**
 * The delivery an account actually gets.
 *
 * [stored] is the user's own choice for that account. Before anyone chose (every install up to 2.1.11)
 * there is none, and the answer is what the old global switch meant, so nothing changes for them:
 * "Push for all accounts" on = every account instant; off = the current account instant and the rest
 * read only on opening, which is exactly what the app did. Once the user has chosen for any account
 * ([perAccount]), the old switch stops deciding, and an account with no choice of its own (one added
 * afterwards) starts on INSTANT, like a first account always has.
 */
fun resolveDelivery(
    stored: AccountDelivery?,
    accountId: String,
    currentId: String?,
    pushAllAccounts: Boolean,
    perAccount: Boolean,
): AccountDelivery = stored ?: when {
    perAccount -> AccountDelivery.INSTANT
    pushAllAccounts || accountId == currentId -> AccountDelivery.INSTANT
    else -> AccountDelivery.ON_OPEN
}
