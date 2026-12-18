package app.gridlink.core.data.account

/**
 * The account an OAuth sign-in for ([protocol], [server], [imapHost], [username]) is already stored
 * as, or null when it is new.
 *
 * A sign-in that saves the account but then fails its first sync (Outlook is slow to serve a freshly
 * consented mailbox) reports an error, the user tries again, and every try used to append another
 * account with the same address: GitHub #48, "two accounts (same email address), one has not been
 * synced". A second sign-in for the same mailbox is a fresh token for the account already there, so
 * the caller re-attaches it instead of adding a twin.
 *
 * Same mailbox = same protocol, same address (case-insensitive, trimmed), and the same server: the
 * JMAP host for JMAP, the IMAP host for IMAP. A shared or linked sub-account never matches, it is a
 * different mailbox reached through someone else's login.
 */
internal fun findOAuthTwin(
    accounts: List<StoredAccount>,
    protocol: MailProtocol,
    server: String,
    imapHost: String,
    username: String,
): StoredAccount? {
    val user = username.trim()
    if (user.isEmpty()) return null
    return accounts.firstOrNull {
        it.protocol == protocol &&
            it.loginId == null &&
            it.username.trim().equals(user, ignoreCase = true) &&
            when (protocol) {
                MailProtocol.IMAP -> it.imapHost.trim().equals(imapHost.trim(), ignoreCase = true)
                // Trailing slash ignored: "https://host" and "https://host/" are one server.
                else -> it.server.trim().trimEnd('/').equals(server.trim().trimEnd('/'), ignoreCase = true)
            }
    }
}
