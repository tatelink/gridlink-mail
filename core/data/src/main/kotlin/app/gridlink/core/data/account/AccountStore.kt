package app.gridlink.core.data.account

import android.content.Context
import android.util.Base64
import app.gridlink.core.data.crypto.KeystoreCrypto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/** One end of an IMAP/SMTP connection. */
data class MailEndpoint(
    val host: String,
    val port: Int,
    val security: ConnectionSecurity,
)

/** How an account authenticates. API_TOKEN is a server-generated Bearer token
 *  (e.g. a Fastmail API token), stored encrypted in the password slot; JMAP-only. */
enum class AuthType { BASIC, OAUTH, API_TOKEN }

/**
 * OAuth material for an account (present when [AccountCredentials.oauth] is set).
 * The refresh token is the long-lived secret (stored encrypted); the access token
 * is short-lived and refreshed on demand.
 */
data class OAuthCredentials(
    val accessToken: String,
    val refreshToken: String,
    val accessExpiresAtMillis: Long,
    val tokenEndpoint: String,
    val clientId: String,
) {
    /**
     * Masked on purpose: the synthesised data-class toString() prints both tokens verbatim, so
     * one day's `Log.w(TAG, "$credentials")` would write bearer material to logcat, which
     * reporters send us. No call site interpolates this today; keeping it unprintable is what
     * makes that stay true.
     */
    override fun toString(): String =
        "OAuthCredentials(accessToken=***, refreshToken=***, " +
            "accessExpiresAtMillis=$accessExpiresAtMillis, tokenEndpoint=$tokenEndpoint, clientId=$clientId)"
}

/** A configured account plus its (decrypted) secret, used to build auth. */
data class AccountCredentials(
    val server: String,
    val username: String,
    val password: String,
    val id: String = "",
    val protocol: MailProtocol = MailProtocol.JMAP,
    /**
     * The server-side JMAP account id to pin API calls to (RFC 8620 §1.6.2). Non-null for a
     * linked sub-account; null lets [app.gridlink.core.data.mail.MailRepository] fall back to the
     * session's primary mail account. Part of equals so the context cache never confuses two
     * sub-accounts that share one login/credential.
     */
    val jmapAccountId: String? = null,
    val imap: MailEndpoint? = null,
    val smtp: MailEndpoint? = null,
    /** Non-null for OAuth accounts; when set, prefer Bearer auth over the password. */
    val oauth: OAuthCredentials? = null,
    /** For API_TOKEN accounts [password] holds the token, sent as a Bearer header. */
    val authType: AuthType = AuthType.BASIC,
    /** The user's explicit CalDAV/CardDAV server, or blank to discover one. See [StoredAccount.davServer]. */
    val davServer: String = "",
    /**
     * The password for calendars and contacts when the provider wants a different one from mail, or
     * blank to use the mail password. mailbox.org with two-factor sign-in is the case that reached
     * support: each service there takes its own app password.
     */
    val davPassword: String = "",
    /**
     * The login name, when the server will not take the address as one. Null or blank means they
     * are the same thing, which is the case for most servers and every account created before this
     * field existed.
     *
     * ## 🔴 Why this is separate from [username] and must stay that way
     * [username] is the account's IDENTITY: it is the From address, the address notifications are
     * grouped under, the seed for the avatar, the value matched against a message's recipients to
     * decide "is this me". This is a CREDENTIAL and nothing else. Stalwart routinely issues logins
     * that are not addresses at all, so the two genuinely differ, and folding the login into
     * [username] would send mail from a name that is not an address while leaving the real one
     * unrecognised.
     *
     * Use [loginName] wherever a server is being authenticated to, and [username] everywhere else.
     */
    val login: String? = null,
) {
    /**
     * What to authenticate as: the login when the server needs a distinct one, otherwise the
     * address. The single place that decision is made, so no auth site has to remember the rule.
     */
    val loginName: String get() = login?.trim()?.takeIf { it.isNotEmpty() } ?: username

    /**
     * Masked on purpose: [password] holds the account password (or an API token), which the
     * synthesised data-class toString() would print verbatim into any log line or error message
     * that interpolated the object. No call site does that today; keeping it unprintable is what
     * makes that stay true.
     */
    override fun toString(): String =
        "AccountCredentials(id=$id, server=$server, username=$username, login=$login, password=***, " +
            "protocol=$protocol, jmapAccountId=$jmapAccountId, imap=$imap, smtp=$smtp, " +
            "oauth=$oauth, authType=$authType)"
}

/**
 * A mail-capable JMAP account found in a login's session (RFC 8620 §1.6.2): its server account id
 * and display name. Primary-first when passed to [AccountStore.reconcileLinkedAccounts].
 */
data class DiscoveredMailAccount(val jmapAccountId: String, val name: String)

/**
 * The pure add/prune decision behind [AccountStore.reconcileLinkedAccounts]: given a login, the
 * sub-accounts currently linked to it, and the mail accounts its session now exposes. Kept free of
 * storage and Android so the revocation prune stays unit-testable.
 */
data class LinkedAccountsDiff(
    /** The login's own JMAP account id, to pin on first discovery; null once already pinned. */
    val pinPrimaryId: String? = null,
    /** Newly-granted accounts to mint a linked [StoredAccount] for. */
    val toAdd: List<DiscoveredMailAccount> = emptyList(),
    /** Linked [StoredAccount.id]s whose server account vanished from the session (revoked). */
    val prunedIds: List<String> = emptyList(),
) {
    fun isEmpty(): Boolean = pinPrimaryId == null && toAdd.isEmpty() && prunedIds.isEmpty()
}

/**
 * Diff [existingLinked] (the sub-accounts linked to [login]) against [discovered], the session's
 * mail accounts primary-first (see JmapSession.mailAccountIds). A session shrunk back to the
 * login's own account alone prunes every sub-account — that is exactly the all-access-revoked
 * case. An empty [discovered] (a session advertising no mail account at all — a broken or
 * mail-less response) is an empty diff instead: never prune on evidence that weak.
 */
fun diffLinkedAccounts(
    login: StoredAccount,
    existingLinked: List<StoredAccount>,
    discovered: List<DiscoveredMailAccount>,
): LinkedAccountsDiff {
    val primary = discovered.firstOrNull() ?: return LinkedAccountsDiff()
    val subs = discovered.drop(1)
    val trackedJmapIds = existingLinked.mapNotNull { it.jmapAccountId }.toSet()
    val liveSubIds = subs.map { it.jmapAccountId }.toSet()
    // Self-healing: two linked records tracking the SAME server account under one login are
    // duplicates (a leftover of the pre-lock reconcile write race) — keep the oldest (records
    // are appended, so list order is age order) and prune the rest like a revocation, so any
    // duplicate minted in the race era cleans itself up on the next reconcile.
    val duplicateIds = existingLinked
        .filter { it.jmapAccountId != null }
        .groupBy { it.jmapAccountId }
        .values
        .flatMap { it.drop(1) }
        .map { it.id }
    val revokedIds = existingLinked.filter { it.jmapAccountId !in liveSubIds }.map { it.id }
    return LinkedAccountsDiff(
        pinPrimaryId = primary.jmapAccountId.takeIf { login.jmapAccountId == null },
        // Skip the login's own account and ones already tracked.
        toAdd = subs.filter { it.jmapAccountId != primary.jmapAccountId && it.jmapAccountId !in trackedJmapIds },
        prunedIds = (revokedIds + duplicateIds).distinct(),
    )
}

/**
 * The account list as an observable value, behind [AccountStore.accountsFlow]. Split out of the
 * store — which needs Android's SharedPreferences and Keystore — so the emission rule itself can
 * be unit-tested on the JVM.
 *
 * Conflated by [MutableStateFlow]: republishing a list equal to the current one emits nothing, so
 * the idempotent reconcile that rewrites an unchanged account list costs no recomposition.
 */
internal class AccountsState(initial: List<StoredAccount>) {
    private val state = MutableStateFlow(initial)
    val flow: StateFlow<List<StoredAccount>> = state.asStateFlow()

    /** Publish the list that was just written to storage. */
    fun publish(accounts: List<StoredAccount>) {
        state.value = accounts
    }
}

/**
 * Persists one or more accounts. Account metadata is stored as JSON; each
 * password is encrypted via [KeystoreCrypto] and only the ciphertext is written.
 * The single-account methods (load/hasAccount/saveInboxMeta/…) operate on the
 * currently selected account so existing callers work unchanged.
 *
 * Concurrency: the whole account list lives in ONE prefs JSON blob, and every mutator is a
 * read-modify-write over it. Callers hit this store from several dispatchers at once (ViewModel
 * scope, PushService IO scope, workers — reconcileLinkedAccounts runs on every connect()), and
 * two interleaved read-modify-writes lose one of them — or, for reconcile, mint the same linked
 * sub-account twice, permanently. So every mutating method is [Synchronized] on the store (the
 * app has a single instance). Reads stay lock-free: [saveAccounts] swaps the blob atomically, so
 * an unlocked read sees either the old or the new list, never a torn one.
 */
class AccountStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    // Seeded from storage at construction (which also runs the legacy single-account migration),
    // then kept current by [saveAccounts] — the single choke point every list mutator goes through.
    private val live = AccountsState(accounts())

    // Same pattern for the calendar choices, which live in their own blob (see [CalendarPrefs] for
    // why they are not on the account record).
    private val calendarPrefsState = MutableStateFlow(readCalendarPrefs())

    // ---- accounts ----

    /**
     * The account list as a live value, for screens that DISPLAY it (the drawer's account
     * selector, Settings > Accounts). The prefs blob is per-process and this store is a
     * singleton, so a flow re-emitted on every write is enough: no polling, no periodic reload.
     *
     * Why it exists: the sub-account reconcile (issue #31) adds an account the moment a mailbox is
     * shared with the login and prunes it when the share is revoked. A list read once at
     * composition time then showed a mailbox that was gone, and hid one that had arrived, until
     * the screen was recreated. Equal lists are not re-emitted, so the reconcile's usual no-op
     * pass recomposes nothing.
     */
    val accountsFlow: StateFlow<List<StoredAccount>> get() = live.flow

    fun accounts(): List<StoredAccount> {
        migrateIfNeeded()
        val raw = prefs.getString(KEY_ACCOUNTS, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<StoredAccount>>(raw) }.getOrDefault(emptyList())
    }

    fun hasAccount(): Boolean = accounts().isNotEmpty()

    fun currentId(): String? {
        val list = accounts()
        val current = prefs.getString(KEY_CURRENT, null)
        return when {
            list.any { it.id == current } -> current
            else -> list.firstOrNull()?.id
        }
    }

    fun currentAccount(): StoredAccount? = accounts().firstOrNull { it.id == currentId() }

    @Synchronized
    fun setCurrent(id: String) {
        if (accounts().any { it.id == id }) prefs.edit().putString(KEY_CURRENT, id).apply()
    }

    /** Add an account (encrypting its password — or, for an API_TOKEN account, its
     *  token, protected identically) and make it current. Returns its id. */
    @Synchronized
    fun add(
        server: String,
        username: String,
        password: String,
        accountName: String = "",
        protocol: MailProtocol = MailProtocol.JMAP,
        authType: AuthType = AuthType.BASIC,
        imapHost: String = "",
        imapPort: Int = 993,
        imapSecurity: ConnectionSecurity = ConnectionSecurity.TLS,
        smtpHost: String = "",
        smtpPort: Int = 465,
        smtpSecurity: ConnectionSecurity = ConnectionSecurity.TLS,
        /** Blank = the address is the login, which is the ordinary case. */
        login: String = "",
    ): String {
        val id = UUID.randomUUID().toString()
        writePassword(id, password)
        val account = StoredAccount(
            id = id,
            server = server.trim(),
            username = username.trim(),
            login = login.trim().takeIf { it.isNotEmpty() },
            accountName = accountName,
            protocol = protocol,
            authType = authType,
            imapHost = imapHost.trim(),
            imapPort = imapPort,
            imapSecurity = imapSecurity,
            smtpHost = smtpHost.trim(),
            smtpPort = smtpPort,
            smtpSecurity = smtpSecurity,
        )
        saveAccounts(accounts() + account)
        prefs.edit().putString(KEY_CURRENT, id).apply()
        return id
    }

    /**
     * Add a JMAP account authenticated via OAuth and make it current. The refresh
     * token (the long-lived secret) is encrypted into the password slot; the
     * short-lived access token is cached in the account record. Returns its id.
     */
    @Synchronized
    fun addOAuth(
        server: String,
        username: String,
        accountName: String,
        accessToken: String,
        refreshToken: String,
        accessExpiresAtMillis: Long,
        tokenEndpoint: String,
        clientId: String,
        protocol: MailProtocol = MailProtocol.JMAP,
        imapHost: String = "",
        imapPort: Int = 993,
        imapSecurity: ConnectionSecurity = ConnectionSecurity.TLS,
        smtpHost: String = "",
        smtpPort: Int = 587,
        smtpSecurity: ConnectionSecurity = ConnectionSecurity.STARTTLS,
    ): String {
        // A second sign-in for a mailbox already stored is a fresh token for THAT account, never a
        // twin of it (GitHub #48): the tokens are re-attached, a refused password flag is cleared,
        // and it becomes current exactly as a new one would.
        findOAuthTwin(accounts(), protocol, server, imapHost, username)?.let { twin ->
            writePassword(twin.id, refreshToken)
            saveAccounts(
                accounts().map {
                    if (it.id != twin.id) {
                        it
                    } else {
                        it.copy(
                            username = username.trim(),
                            accountName = accountName.ifBlank { it.accountName },
                            authType = AuthType.OAUTH,
                            oauthAccessToken = accessToken,
                            oauthAccessExpiresAt = accessExpiresAtMillis,
                            oauthTokenEndpoint = tokenEndpoint,
                            oauthClientId = clientId,
                            authRejected = false,
                            importPending = false,
                        ).withConnection(server, imapHost, imapPort, imapSecurity, smtpHost, smtpPort, smtpSecurity)
                    }
                },
            )
            prefs.edit().putString(KEY_CURRENT, twin.id).apply()
            return twin.id
        }
        val id = UUID.randomUUID().toString()
        writePassword(id, refreshToken)
        val account = StoredAccount(
            id = id,
            server = server.trim(),
            username = username.trim(),
            accountName = accountName,
            protocol = protocol,
            authType = AuthType.OAUTH,
            oauthAccessToken = accessToken,
            oauthAccessExpiresAt = accessExpiresAtMillis,
            oauthTokenEndpoint = tokenEndpoint,
            oauthClientId = clientId,
            imapHost = imapHost,
            imapPort = imapPort,
            imapSecurity = imapSecurity,
            smtpHost = smtpHost,
            smtpPort = smtpPort,
            smtpSecurity = smtpSecurity,
        )
        saveAccounts(accounts() + account)
        prefs.edit().putString(KEY_CURRENT, id).apply()
        return id
    }

    /**
     * Persist freshly minted OAuth tokens after a refresh. A blank [refreshToken]
     * keeps the stored one (some servers don't rotate it). No-op for unknown ids.
     */
    @Synchronized
    fun updateOAuthTokens(id: String, accessToken: String, refreshToken: String, accessExpiresAtMillis: Long) {
        // Tokens live on the login record; a refresh triggered by any sub-account updates the login
        // so every sub-account sharing that login observes the fresh access token.
        val loginId = account(id)?.loginKey() ?: return
        if (refreshToken.isNotBlank()) writePassword(loginId, refreshToken)
        saveAccounts(
            accounts().map {
                if (it.id == loginId) it.copy(oauthAccessToken = accessToken, oauthAccessExpiresAt = accessExpiresAtMillis) else it
            },
        )
    }

    /** Look up a single stored account by id. */
    fun account(id: String): StoredAccount? = accounts().firstOrNull { it.id == id }

    /**
     * Update the editable server settings for an account, preserving its id and
     * inbox metadata (inboxId/inboxName/unread). No-op if the id is unknown.
     */
    @Synchronized
    fun updateAccount(
        id: String,
        server: String,
        username: String,
        accountName: String,
        signature: String? = null,
        imapHost: String? = null,
        imapPort: Int? = null,
        imapSecurity: ConnectionSecurity? = null,
        smtpHost: String? = null,
        smtpPort: Int? = null,
        smtpSecurity: ConnectionSecurity? = null,
        davServer: String? = null,
    ) {
        saveAccounts(
            accounts().map {
                if (it.id == id) {
                    it.copy(
                        server = server.trim(),
                        davServer = davServer?.trim() ?: it.davServer,
                        username = username.trim(),
                        accountName = accountName.trim(),
                        signature = signature ?: it.signature,
                        imapHost = imapHost?.trim() ?: it.imapHost,
                        imapPort = imapPort ?: it.imapPort,
                        imapSecurity = imapSecurity ?: it.imapSecurity,
                        smtpHost = smtpHost?.trim() ?: it.smtpHost,
                        smtpPort = smtpPort ?: it.smtpPort,
                        smtpSecurity = smtpSecurity ?: it.smtpSecurity,
                    )
                } else {
                    it
                }
            },
        )
    }

    /**
     * Record which data types this account should sync (see [SyncSelection]). No-op for unknown ids.
     *
     * Separate from [add] rather than an argument to it, because the choice is made on a screen that
     * cannot know the account's id until the add returns, and because it is editable afterwards. The
     * setup flow therefore adds, then calls this — an add that failed leaves no account for a stale
     * selection to attach itself to.
     *
     * 🔴 Written to the account this id names, NOT to its [StoredAccount.loginKey]. Unlike a password
     * or an OAuth token, which are one secret shared by a login and every mailbox delegated to it,
     * this is a per-mailbox preference: a shared calendar you want and a shared mailbox you only read
     * are different answers, and folding them onto the login would make one overwrite the other.
     */
    @Synchronized
    fun setSyncSelection(id: String, selection: SyncSelection) {
        saveAccounts(accounts().map { if (it.id == id) it.copy(syncSelection = selection) else it })
    }

    /** Re-encrypt and store a new password for the account (written under its login slot). */
    @Synchronized
    fun updatePassword(id: String, password: String) {
        val loginId = account(id)?.loginKey() ?: return
        writePassword(loginId, password)
        // A new password is the one event that can make a refused account work again, so it is the
        // one that re-arms background sync. Cleared for the login AND its sub-accounts: they share
        // this secret, so they were refused together and they recover together.
        saveAccounts(
            accounts().map {
                if (it.loginKey() == loginId && it.authRejected) it.copy(authRejected = false) else it
            },
        )
    }

    /** Whether this account has its own calendar and contacts password. See [AccountCredentials.davPassword]. */
    fun hasDavPassword(id: String): Boolean = prefs.contains(davPasswordKey(id))

    /**
     * Store this account's own calendar and contacts password, or drop it when [password] is blank.
     *
     * Written under the account itself, not its login like the mail password: it goes with
     * [StoredAccount.davServer], which is the account's own setting too.
     */
    @Synchronized
    fun updateDavPassword(id: String, password: String) {
        if (account(id) == null) return
        if (password.isBlank()) {
            prefs.edit().remove(davPasswordKey(id)).apply()
            return
        }
        val encrypted = KeystoreCrypto.encrypt(password.toByteArray(Charsets.UTF_8), davAadFor(id))
        prefs.edit().putString(davPasswordKey(id), Base64.encodeToString(encrypted, Base64.NO_WRAP)).apply()
    }

    /** Optional signature for an account (null id = current account); blank if none. */
    fun signature(accountId: String?): String =
        (accountId?.let { account(it) } ?: currentAccount())?.signature.orEmpty()

    /** Sending identities for an account (null id = current); never empty (has a default).
     *  A linked sub-account whose own address is unknown (see [StoredAccount.resolvedIdentities])
     *  falls back to its LOGIN's identities: sends route through the login's submission anyway
     *  (issue #31), and offering the login's addresses openly beats a silently wrong From. */
    fun identities(accountId: String?): List<StoredIdentity> {
        val account = (accountId?.let { account(it) } ?: currentAccount()) ?: return emptyList()
        return account.resolvedIdentities().ifEmpty {
            account.loginId?.let { account(it)?.resolvedIdentities() }.orEmpty()
        }
    }

    /** Persist the identity list for an account. */
    @Synchronized
    fun setIdentities(accountId: String, identities: List<StoredIdentity>) {
        saveAccounts(accounts().map { if (it.id == accountId) it.copy(identities = identities) else it })
    }

    /**
     * Persist the identities discovered from the JMAP server (RFC 8621 Identity/get).
     * No-op if the id is unknown or the list is unchanged (avoids a needless write on
     * every connect). Manual [identities] are left untouched.
     */
    @Synchronized
    fun setServerIdentities(accountId: String, identities: List<StoredIdentity>) {
        val current = account(accountId) ?: return
        if (current.serverIdentities == identities) return
        saveAccounts(accounts().map { if (it.id == accountId) it.copy(serverIdentities = identities) else it })
    }

    /** The account's chosen default sending identity id, or null if none set / unknown id. */
    fun defaultIdentityId(accountId: String?): String? =
        (accountId?.let { account(it) } ?: currentAccount())?.defaultIdentityId

    /** Persist (or clear, with null) the account's default sending identity, keyed by identity id.
     *  Serialized like every other writer: the sub-account reconcile runs on connect and rewrites
     *  the same list, so an unsynchronized read-modify-write here could drop it (issue #31). */
    @Synchronized
    fun setDefaultIdentity(accountId: String, identityId: String?) {
        saveAccounts(accounts().map { if (it.id == accountId) it.copy(defaultIdentityId = identityId) else it })
    }

    /**
     * The identity that should be pre-selected when composing for [accountId]: the one whose id
     * matches the stored [defaultIdentityId], else the account's own address, else the first
     * resolved identity — when none is set or the stored id no longer exists among the current
     * (merged manual + server) identities. See [StoredAccount.defaultIdentity].
     */
    fun defaultIdentity(accountId: String?): StoredIdentity? =
        (accountId?.let { account(it) } ?: currentAccount())?.defaultIdentity()

    // ---- calendar choices ----

    /**
     * Every stored [CalendarPrefs], by [calendarPrefsKey], as a live value. Screens combine it with
     * [accountsFlow] and read their account's entry through [calendarPrefsFor].
     */
    val calendarPrefsFlow: StateFlow<Map<String, CalendarPrefs>> get() = calendarPrefsState.asStateFlow()

    /** [accountId]'s calendar choices; empty for an unknown id. */
    fun calendarPrefs(accountId: String): CalendarPrefs =
        account(accountId)?.let { calendarPrefsFor(it, calendarPrefsState.value) } ?: CalendarPrefs()

    /**
     * Show or hide one of the account's calendars on the grid. See [CalendarPrefs.hidden].
     * No-op if the id is unknown or nothing would change.
     *
     * [calendar] is the calendar's [calendarPrefKey]; [calendarUrl] its local url, which an unhide
     * also takes out, because a set written before the keys existed holds urls.
     *
     * The first change also moves the account's old per-record set ([StoredAccount.hiddenCalendars])
     * into the keyed entry and empties it, so an unhide cannot be undone by the old copy.
     */
    @Synchronized
    fun setCalendarHidden(accountId: String, calendar: String, calendarUrl: String, hidden: Boolean) {
        val account = account(accountId) ?: return
        val current = calendarPrefsFor(account, calendarPrefsState.value)
        val next = if (hidden) current.hidden + calendar else current.hidden - calendar - calendarUrl
        if (next == current.hidden && account.hiddenCalendars.isEmpty()) return
        writeCalendarPrefs(account) { it.copy(hidden = next) }
        if (account.hiddenCalendars.isNotEmpty()) {
            saveAccounts(accounts().map { if (it.id == accountId) it.copy(hiddenCalendars = emptySet()) else it })
        }
    }

    /**
     * Keep [name] and/or [color] for one calendar (by its [calendarPrefKey]) on this device only,
     * over whatever the server says. A null leaves that half as it was; a blank clears it. For a
     * server that refused the change, so the user still sees what they chose.
     */
    @Synchronized
    fun setCalendarOverride(accountId: String, calendar: String, name: String?, color: String?) {
        val account = account(accountId) ?: return
        writeCalendarPrefs(account) { prefs ->
            prefs.copy(
                names = name?.let { edited(prefs.names, calendar, it) } ?: prefs.names,
                colors = color?.let { edited(prefs.colors, calendar, it) } ?: prefs.colors,
            )
        }
    }

    /** Drop any local name and colour for one calendar, once the server holds the real ones. */
    @Synchronized
    fun clearCalendarOverride(accountId: String, calendar: String) {
        val account = account(accountId) ?: return
        writeCalendarPrefs(account) { it.copy(names = it.names - calendar, colors = it.colors - calendar) }
    }

    /**
     * Record which calendar (by its [calendarPrefKey], null: none) the server calls the account's
     * default, as learned over JMAP ([jmap]) or CalDAV. See [CalendarPrefs.serverDefaults].
     */
    @Synchronized
    fun setServerDefaultCalendar(accountId: String, calendar: String?, jmap: Boolean) {
        val account = account(accountId) ?: return
        writeCalendarPrefs(account) { it.withServerDefault(calendar, jmap) }
    }

    /**
     * Cache keys of the [kind] items (a DavCollectionEntity kind) this phone created since the
     * account last synced. Persisted, because the app may well be closed between the two.
     */
    fun savedSinceSync(accountId: String, kind: String): Set<String> =
        prefs.getStringSet(savedKey(accountId, kind), null)?.toSet().orEmpty()

    @Synchronized
    fun rememberSaved(accountId: String, kind: String, href: String) =
        writeSaved(accountId, kind, savedSinceSync(accountId, kind) + href)

    @Synchronized
    fun forgetSaved(accountId: String, kind: String, hrefs: Set<String>) =
        writeSaved(accountId, kind, savedSinceSync(accountId, kind) - hrefs)

    private fun writeSaved(accountId: String, kind: String, hrefs: Set<String>) {
        val key = savedKey(accountId, kind)
        prefs.edit().apply { if (hrefs.isEmpty()) remove(key) else putStringSet(key, hrefs) }.apply()
    }

    private fun savedKey(accountId: String, kind: String) = "saved_since_sync:$kind:$accountId"

    private fun edited(map: Map<String, String>, key: String, value: String): Map<String, String> =
        if (value.isBlank()) map - key else map + (key to value.trim())

    private fun writeCalendarPrefs(account: StoredAccount, change: (CalendarPrefs) -> CalendarPrefs) {
        val all = calendarPrefsState.value
        val key = calendarPrefsKey(account)
        val before = calendarPrefsFor(account, all)
        val after = change(before)
        if (after == before && all.containsKey(key)) return
        val next = if (after.isEmpty()) all - key else all + (key to after)
        prefs.edit().putString(KEY_CALENDAR_PREFS, json.encodeToString(next)).apply()
        calendarPrefsState.value = next
    }

    private fun readCalendarPrefs(): Map<String, CalendarPrefs> {
        val raw = prefs.getString(KEY_CALENDAR_PREFS, null) ?: return emptyMap()
        return runCatching { json.decodeFromString<Map<String, CalendarPrefs>>(raw) }.getOrDefault(emptyMap())
    }

    /** The per-account sync window (defaults to 90 days for unknown ids). */
    fun syncWindow(id: String): SyncWindow = account(id)?.syncWindow ?: SyncWindow.DAYS_90

    /** Persist a new sync window for the account. No-op if the id is unknown. */
    @Synchronized
    fun setSyncWindow(id: String, window: SyncWindow) {
        saveAccounts(accounts().map { if (it.id == id) it.copy(syncWindow = window) else it })
    }

    /** Persist the account's accent colour (ARGB), or null for auto. No-op if the id is unknown. */
    @Synchronized
    fun setColor(id: String, color: Int?) {
        saveAccounts(accounts().map { if (it.id == id) it.copy(color = color) else it })
    }

    /** Whether new-mail notifications fire for an account (defaults to true). */
    fun notificationsEnabled(id: String): Boolean = account(id)?.notificationsEnabled ?: true

    /** Enable/disable new-mail notifications for an account. No-op if the id is unknown. */
    @Synchronized
    fun setNotificationsEnabled(id: String, enabled: Boolean) {
        saveAccounts(accounts().map { if (it.id == id) it.copy(notificationsEnabled = enabled) else it })
    }

    /**
     * Has the server refused this account's stored credential? See [StoredAccount.authRejected] for
     * why background work stops rather than retrying.
     */
    fun authRejected(id: String): Boolean = account(id)?.authRejected ?: false

    /**
     * Record that the server refused this account's credential, or that it works again.
     *
     * Writes only on a CHANGE, because [saveAccounts] publishes to every observer and the rejection
     * path is reached from a poll that repeats: re-storing `true` on each cycle would redraw the UI
     * on a timer to say nothing new. No-op if the id is unknown.
     *
     * Returns whether the flag actually moved, which is also the caller's cue to TELL the user:
     * parking an account stops its mail, and a background worker that goes quiet without saying so
     * is indistinguishable from a mail server with nothing to send. Every caller is on a repeating
     * schedule, so "did it change" is the only honest trigger for a one-off notification.
     */
    @Synchronized
    fun setAuthRejected(id: String, rejected: Boolean): Boolean {
        val list = accounts()
        if (list.firstOrNull { it.id == id }?.authRejected == rejected) return false
        saveAccounts(list.map { if (it.id == id) it.copy(authRejected = rejected) else it })
        return true
    }

    /** Extra folders watched for new mail (beyond the Inbox, which is always watched). */
    fun watchedFolders(id: String): Set<String> = account(id)?.watchedFolders ?: emptySet()

    /** Add/remove a folder from the account's watched set. No-op if the id is unknown. */
    @Synchronized
    fun setFolderWatched(id: String, folderId: String, watched: Boolean) {
        saveAccounts(
            accounts().map {
                if (it.id == id) {
                    it.copy(
                        watchedFolders = if (watched) it.watchedFolders + folderId else it.watchedFolders - folderId,
                    )
                } else {
                    it
                }
            },
        )
    }

    /**
     * Re-key a watched folder after an IMAP rename (ids are folder paths there).
     * Also rewrites watched children of [oldId] (path prefix). No-op for JMAP ids,
     * which are stable across renames.
     */
    @Synchronized
    fun replaceWatchedFolder(id: String, oldId: String, newId: String, delimiter: String = "/") {
        saveAccounts(
            accounts().map { account ->
                if (account.id == id) {
                    account.copy(
                        watchedFolders = account.watchedFolders.map { folder ->
                            when {
                                folder == oldId -> newId
                                folder.startsWith(oldId + delimiter) -> newId + folder.removePrefix(oldId)
                                else -> folder
                            }
                        }.toSet(),
                    )
                } else {
                    account
                }
            },
        )
    }

    /** Persist the account's OpenPGP settings. No-op if the id is unknown. */
    @Synchronized
    fun setPgp(id: String, enabled: Boolean, signKeyId: Long, encryptByDefault: Boolean) {
        saveAccounts(
            accounts().map {
                if (it.id == id) {
                    it.copy(
                        pgpEnabled = enabled,
                        pgpSignKeyId = signKeyId,
                        pgpEncryptByDefault = encryptByDefault,
                    )
                } else {
                    it
                }
            },
        )
    }

    /**
     * Drop the stored OpenPGP signing key of EVERY account, keeping their other PGP settings.
     * Called when the user switches OpenPGP app: see [withoutPgpSignKeys] for why all of them and
     * why only the key.
     */
    @Synchronized
    fun clearPgpSignKeys() {
        saveAccounts(withoutPgpSignKeys(accounts()))
    }

    /** Remove an account; if it was current, fall back to another (or none). */
    @Synchronized
    fun remove(id: String) {
        val editor = prefs.edit().remove(passwordKey(id)).remove(davPasswordKey(id))
        prefs.all.keys.filter { it.startsWith("saved_since_sync:") && it.endsWith(":$id") }.forEach(editor::remove)
        editor.apply()
        val remaining = accounts().filterNot { it.id == id }
        saveAccounts(remaining)
        if (currentId() == id || remaining.none { it.id == prefs.getString(KEY_CURRENT, null) }) {
            prefs.edit().putString(KEY_CURRENT, remaining.firstOrNull()?.id).apply()
        }
    }

    /** Remove every account (full reset), including the shared KeyStore key so any leftover
     *  ciphertext (e.g. in a stale prefs file) can no longer be decrypted. */
    @Synchronized
    fun clear() {
        prefs.edit().clear().apply()
        KeystoreCrypto.deleteKey()
        // Not a [saveAccounts] path (the whole file goes), so publish the emptied list by hand.
        live.publish(emptyList())
        calendarPrefsState.value = emptyMap()
    }

    // ---- current-account convenience (used by existing callers) ----

    fun load(): AccountCredentials? = currentId()?.let { credentials(it) }

    fun credentials(id: String): AccountCredentials? {
        val list = accounts()
        val account = list.firstOrNull { it.id == id } ?: return null
        // A linked sub-account borrows its login's encrypted secret and OAuth tokens: the secret
        // lives under the login id only (never duplicated), and a token refresh on the login is
        // observed by every sub-account. Standalone accounts resolve to themselves (loginKey == id).
        val login = list.firstOrNull { it.id == account.loginKey() } ?: account
        // For OAuth accounts the encrypted slot holds the refresh token, not a password.
        val secret = readPassword(login.id) ?: return null
        val oauth = if (login.authType == AuthType.OAUTH) {
            OAuthCredentials(
                accessToken = login.oauthAccessToken,
                refreshToken = secret,
                accessExpiresAtMillis = login.oauthAccessExpiresAt,
                tokenEndpoint = login.oauthTokenEndpoint,
                clientId = login.oauthClientId,
            )
        } else {
            null
        }
        return AccountCredentials(
            server = account.server,
            davServer = account.davServer,
            davPassword = readDavPassword(id),
            username = account.username,
            // The login's, for the same reason its auth type is: a sub-account authenticates as
            // whoever its login authenticates as, and it has no credential of its own.
            login = login.login,
            password = if (oauth == null) secret else "",
            id = id,
            protocol = account.protocol,
            jmapAccountId = account.jmapAccountId,
            oauth = oauth,
            // The login's, not the record's: a sub-account authenticates however its login does
            // (e.g. Bearer for an API-token login), and stays correct if the login's auth type
            // ever changes after the sub-account was created.
            authType = login.authType,
            imap = if (account.protocol == MailProtocol.IMAP) {
                MailEndpoint(account.imapHost, account.imapPort, account.imapSecurity)
            } else {
                null
            },
            smtp = if (account.protocol == MailProtocol.IMAP) {
                MailEndpoint(account.smtpHost, account.smtpPort, account.smtpSecurity)
            } else {
                null
            },
        )
    }

    fun allCredentials(): List<AccountCredentials> = accounts().mapNotNull { credentials(it.id) }

    // ---- linked sub-accounts (issue #31) ----

    /** Sub-accounts linked to [loginId] (they share its credential). Empty for a standalone login. */
    fun linkedAccounts(loginId: String): List<StoredAccount> = accounts().filter { it.loginId == loginId }

    /**
     * Reconcile the sub-accounts linked to [loginId] against the mail accounts its JMAP session
     * exposes. [discovered] is primary-first (see JmapSession.mailAccountIds): the head is the
     * login's own mail account, the tail are the extra ones a single credential may reach
     * (delegated / shared mailboxes). Creates a linked [StoredAccount] for each newly-granted
     * account and prunes any whose access was revoked, returning the pruned ids so the caller can
     * purge their caches. Idempotent — writes nothing and returns empty when nothing changed, so it
     * is safe to call on every session refresh. Never touches a login's inbox metadata or secret.
     */
    @Synchronized
    fun reconcileLinkedAccounts(loginId: String, discovered: List<DiscoveredMailAccount>): List<String> {
        val list = accounts()
        val login = list.firstOrNull { it.id == loginId } ?: return emptyList()
        val existingLinked = list.filter { it.loginId == loginId }
        val diff = diffLinkedAccounts(login, existingLinked, discovered)
        if (diff.isEmpty()) return emptyList()

        val updated = list.toMutableList()
        // Pin the login's own JMAP account id on first discovery, so later reconciles can tell the
        // login apart from its sub-accounts and matching stays stable.
        diff.pinPrimaryId?.let { pin ->
            updated[updated.indexOfFirst { it.id == loginId }] = login.copy(jmapAccountId = pin)
        }
        diff.toAdd.forEach { sub ->
            updated += StoredAccount(
                id = UUID.randomUUID().toString(),
                server = login.server,
                username = login.username,
                login = login.login,
                accountName = sub.name,
                loginId = loginId,
                jmapAccountId = sub.jmapAccountId,
                protocol = login.protocol,
                authType = login.authType,
            )
        }
        if (diff.prunedIds.isNotEmpty()) {
            updated.removeAll { it.id in diff.prunedIds }
            if (currentId() in diff.prunedIds) prefs.edit().putString(KEY_CURRENT, loginId).apply()
        }
        saveAccounts(updated)
        return diff.prunedIds
    }

    /**
     * Remove an account and cascade: removing a login also removes the sub-accounts linked to it
     * (their secret is the login's, so they cannot outlive it); removing a single sub-account leaves
     * the login and its siblings intact. Returns every removed id so the caller can purge caches and
     * notification baselines. Falls the current account back to a survivor when it was removed.
     */
    @Synchronized
    fun removeCascading(id: String): List<String> {
        val target = account(id) ?: return emptyList()
        val ids = (listOf(id) + if (target.isLinked) emptyList() else linkedAccounts(id).map { it.id }).distinct()
        prefs.edit().apply { ids.forEach { remove(passwordKey(it)).remove(davPasswordKey(it)) } }.apply()
        val remaining = accounts().filterNot { it.id in ids }
        saveAccounts(remaining)
        if (currentId() in ids || remaining.none { it.id == prefs.getString(KEY_CURRENT, null) }) {
            prefs.edit().putString(KEY_CURRENT, remaining.firstOrNull()?.id).apply()
        }
        return ids
    }

    /**
     * Put the accounts in the user's order (Settings > Accounts, drag or the row's menu). [orderedIds]
     * may name only the accounts that screen shows; see [applyAccountOrder] for the rest. The order
     * IS the stored list, so every reader of [accounts] and [accountsFlow] follows it at once.
     */
    @Synchronized
    fun reorder(orderedIds: List<String>) {
        val list = accounts()
        val next = applyAccountOrder(list, orderedIds)
        if (next != list) saveAccounts(next)
    }

    // ---- backup export / import (configuration only, never secrets) ----

    /**
     * Accounts as a secret-free snapshot for a settings backup: the encrypted password/refresh
     * token slot is never touched, and the short-lived OAuth access token plus device/sync state
     * (inbox id/name, unread) are cleared so the file carries only portable configuration.
     */
    // OAuth accounts are excluded: their only secret (the refresh token) can't be exported, and
    // there is no password prompt to revive them on restore, so a backed-up OAuth account would be
    // permanently inert. The user re-adds those via the normal OAuth sign-in on the new device.
    // API-token accounts are excluded for the same reason (the sign-in prompt asks for a password).
    // Linked sub-accounts (issue #31) are excluded too: they carry no secret of their own and are
    // re-discovered from the login's session on the first connect after a restore.
    fun accountsForBackup(): List<StoredAccount> = accounts()
        .filter { it.authType == AuthType.BASIC && !it.isLinked }
        .map {
            it.copy(
                oauthAccessToken = "",
                oauthAccessExpiresAt = 0,
                inboxId = null,
                inboxName = "Inbox",
                unread = 0,
            )
        }

    /**
     * Merge backed-up account configuration in. Each incoming account is added ONLY if no existing
     * account already has the same protocol + server + username (case-insensitive), gets a fresh id,
     * and is stored WITHOUT a password — so [credentials] returns null and the account stays inert
     * until the user signs in. Returns how many were actually added; makes the first added account
     * current only when there were no accounts before. Never overwrites an existing account.
     */
    @Synchronized
    fun importAccounts(incoming: List<StoredAccount>): Int {
        val existing = accounts()
        // IMAP accounts carry a blank server (the endpoint is the IMAP host); JMAP keys on server.
        fun endpoint(a: StoredAccount) = if (a.protocol == MailProtocol.IMAP) a.imapHost else a.server
        fun key(a: StoredAccount) =
            Triple(a.protocol, endpoint(a).trim().lowercase(), a.username.trim().lowercase())
        val seen = existing.map(::key).toMutableSet()
        val added = mutableListOf<StoredAccount>()
        for (a in incoming) {
            val k = key(a)
            if (endpoint(a).isBlank() || a.username.isBlank() || k in seen) continue
            seen += k
            added += a.copy(
                id = UUID.randomUUID().toString(),
                oauthAccessToken = "",
                oauthAccessExpiresAt = 0,
                inboxId = null,
                inboxName = "Inbox",
                unread = 0,
                importPending = true,
            )
        }
        if (added.isEmpty()) return 0
        saveAccounts(existing + added)
        if (existing.isEmpty()) prefs.edit().putString(KEY_CURRENT, added.first().id).apply()
        return added.size
    }

    /** Attach freshly granted OAuth material to an existing (imported, inert) account, making it
     *  live: the refresh token goes into the encrypted slot, the access token is cached. Optionally
     *  corrects the username to the provider's canonical address. Returns false for an unknown id. */
    @Synchronized
    fun attachOAuth(
        id: String,
        username: String? = null,
        accessToken: String,
        refreshToken: String,
        accessExpiresAtMillis: Long,
        tokenEndpoint: String,
        clientId: String,
    ): Boolean {
        if (accounts().none { it.id == id }) return false
        writePassword(id, refreshToken)
        saveAccounts(
            accounts().map {
                if (it.id == id) it.copy(
                    authType = AuthType.OAUTH,
                    username = username?.trim().takeUnless { u -> u.isNullOrBlank() } ?: it.username,
                    oauthAccessToken = accessToken,
                    oauthAccessExpiresAt = accessExpiresAtMillis,
                    oauthTokenEndpoint = tokenEndpoint,
                    oauthClientId = clientId,
                    importPending = false,
                ) else it
            },
        )
        return true
    }

    /** Accounts still awaiting their one-time import sign-in (inert, imported, not yet dismissed). */
    fun pendingImportAccounts(): List<StoredAccount> =
        accounts().filter { it.importPending && credentials(it.id) == null }

    /** Clear an account's import-pending flag (on a successful sign-in), so it leaves the
     *  "accounts to sign in" list and becomes a normal account. No-op for an unknown id. */
    @Synchronized
    fun setImportPending(id: String, pending: Boolean) {
        if (accounts().none { it.id == id }) return
        saveAccounts(accounts().map { if (it.id == id) it.copy(importPending = pending) else it })
    }

    /** Re-insert a dismissed imported account unchanged (undo of a swipe-dismiss): back on the
     *  "to sign in" list, still inert. No-op if an account with this id already exists. */
    @Synchronized
    fun readdImportedAccount(account: StoredAccount) {
        if (accounts().any { it.id == account.id }) return
        saveAccounts(accounts() + account.copy(importPending = true))
    }

    /** Switch an account to password (BASIC) auth, dropping any OAuth material and its stored slot,
     *  so it stays inert until a password is entered. Used for the OAuth→app-password fallback. */
    @Synchronized
    fun convertToBasicAuth(id: String) {
        if (accounts().none { it.id == id }) return
        prefs.edit().remove(passwordKey(id)).apply()
        saveAccounts(
            accounts().map {
                if (it.id == id) it.copy(
                    authType = AuthType.BASIC,
                    oauthAccessToken = "", oauthAccessExpiresAt = 0,
                    oauthTokenEndpoint = "", oauthClientId = "",
                ) else it
            },
        )
    }

    // [accountName] is the server-derived name; it is intentionally NOT written back
    // here so a user-chosen display name (set at add time / in account settings) is
    // never clobbered by a sync. A blank name falls back to the address via label().
    @Synchronized
    fun saveInboxMeta(mailboxId: String, mailboxName: String, @Suppress("UNUSED_PARAMETER") accountName: String, unread: Int) {
        val id = currentId() ?: return
        saveAccounts(
            accounts().map {
                if (it.id == id) {
                    it.copy(inboxId = mailboxId, inboxName = mailboxName, unread = unread)
                } else {
                    it
                }
            },
        )
    }

    fun accountName(): String = currentAccount()?.accountName.orEmpty()

    /** Display label for the current account: its name, or the address if unnamed. */
    fun accountLabel(): String = currentAccount()?.label().orEmpty()
    fun inboxMailboxId(): String? = currentAccount()?.inboxId
    fun inboxMailboxName(): String = currentAccount()?.inboxName ?: "Inbox"
    fun unreadCount(): Int = currentAccount()?.unread ?: 0

    // ---- unified inbox (all accounts) ----

    /** Known inbox mailbox ids across every account (those synced at least once). */
    fun allInboxMailboxIds(): List<String> = accounts().mapNotNull { it.inboxId }

    /** (account id, inbox id) pairs across every account — for reads that must stay
     *  account-scoped even when same-server accounts' mailbox ids collide. */
    fun allInboxScopes(): List<Pair<String, String>> =
        accounts().mapNotNull { a -> a.inboxId?.let { a.id to it } }

    /** Combined unread count across every account, for the unified-inbox header. */
    fun totalUnreadCount(): Int = accounts().sumOf { it.unread }

    /**
     * Mirror a drawer-count nudge into the stored inbox snapshot: when a local action changes
     * the unread count of [accountId]'s inbox, move the persisted meta too. The JMAP unified
     * header no longer reads this (it sums the live per-inbox aggregates), but the mirror keeps
     * the stored counter honest between refreshes for IMAP accounts — whose meta still feeds
     * "All inboxes (N)" — and for the offline snapshot. No-op unless [mailboxId] is that
     * account's inbox; the next refresh restores server truth.
     */
    @Synchronized
    fun adjustInboxUnread(accountId: String, mailboxId: String, delta: Int) {
        if (delta == 0) return
        val list = accounts()
        if (list.none { it.id == accountId && it.inboxId == mailboxId }) return
        saveAccounts(
            list.map {
                if (it.id == accountId && it.inboxId == mailboxId) {
                    it.copy(unread = (it.unread + delta).coerceAtLeast(0))
                } else {
                    it
                }
            },
        )
    }

    /**
     * Replace [accountId]'s stored inbox unread with the server's count from a background pass.
     *
     * No-op unless [mailboxId] is the inbox the account already has: unlike [saveInboxMetaFor]
     * this never re-points the inbox, it only refreshes the number of the one already learned.
     */
    @Synchronized
    fun setInboxUnread(accountId: String, mailboxId: String, unread: Int) {
        val list = accounts()
        val updated = withInboxUnread(list, accountId, mailboxId, unread)
        if (updated != list) saveAccounts(updated)
    }

    /** Record a specific account's inbox id/name/unread (used by the unified refresh fan-out). */
    @Synchronized
    fun saveInboxMetaFor(accountId: String, mailboxId: String, mailboxName: String, @Suppress("UNUSED_PARAMETER") accountName: String, unread: Int) {
        saveAccounts(
            accounts().map {
                if (it.id == accountId) {
                    it.copy(inboxId = mailboxId, inboxName = mailboxName, unread = unread)
                } else {
                    it
                }
            },
        )
    }

    // ---- push preference ----

    fun pushAllAccounts(): Boolean = prefs.getBoolean(KEY_PUSH_ALL, false)
    fun setPushAllAccounts(value: Boolean) = prefs.edit().putBoolean(KEY_PUSH_ALL, value).apply()

    /** Whether the user has chosen a delivery for any account, so the old global switch no longer decides. */
    fun perAccountDelivery(): Boolean = prefs.getBoolean(KEY_PER_ACCOUNT_DELIVERY, false)

    /**
     * How [id] gets new mail right now. See [resolveDelivery].
     *
     * A linked sub-account (issue #31) has no choice of its own and no control on its page: it rides
     * its login's connection, so it follows the login. Before anyone has chosen, the old rule still
     * covers it in its own right too (current account, or push-all on), so switching to a
     * sub-account keeps it checked exactly as 2.1.11 did. Found by the Gemini review 12-17-2026: a
     * sub-account frozen at "only when I open" with no way to change it.
     */
    fun deliveryFor(id: String): AccountDelivery {
        val account = account(id)
        val perAccount = perAccountDelivery()
        val owner = account?.takeIf { it.isLinked }?.loginId
            ?.takeIf { it.isNotBlank() && it != id }
            ?.let { account(it) }
            ?.takeIf { !it.isLinked }
        if (owner != null) {
            // Before anyone chose: exactly 2.1.11's rule for this account itself. After: its login's.
            if (!perAccount) {
                return resolveDelivery(null, id, currentId(), pushAllAccounts(), perAccount = false)
            }
            return deliveryFor(owner.id)
        }
        return resolveDelivery(account?.delivery, id, currentId(), pushAllAccounts(), perAccount)
    }

    /**
     * Choose how [id] gets new mail.
     *
     * The first choice ever made freezes every other account at what it was getting until then, so
     * picking Instant for one account cannot quietly take push away from the current one (or hand it
     * to all of them) the next time the user switches accounts.
     */
    @Synchronized
    fun setDelivery(id: String, delivery: AccountDelivery) {
        // A linked sub-account follows its login (see [deliveryFor]) and is never frozen on its own.
        if (accounts().none { it.id == id && !it.isLinked }) return
        val current = currentId()
        val pushAll = pushAllAccounts()
        val perAccount = perAccountDelivery()
        // If the current account is a sub-account it was Instant under the old rule; from now on it
        // follows its login, so the login is frozen at Instant to keep it that way (Gemini review #2).
        val currentLogin = accounts().firstOrNull { it.id == current && it.isLinked }?.loginId
            ?.takeIf { !perAccount }
        saveAccounts(
            accounts().map {
                when {
                    it.id == id -> it.copy(delivery = delivery)
                    it.isLinked -> it
                    it.delivery == null && it.id == currentLogin -> it.copy(delivery = AccountDelivery.INSTANT)
                    it.delivery == null -> it.copy(
                        delivery = resolveDelivery(null, it.id, current, pushAll, perAccount),
                    )
                    else -> it
                }
            },
        )
        prefs.edit().putBoolean(KEY_PER_ACCOUNT_DELIVERY, true).apply()
    }

    /** Whether [accountId] is set to Manual delivery (pull-to-refresh only). */
    fun isManualDelivery(accountId: String): Boolean = deliveryFor(accountId) == AccountDelivery.MANUAL

    /** Every account checked in the background at all (INSTANT or PERIODIC). */
    fun watchedCredentials(): List<AccountCredentials> =
        allCredentials().filter { deliveryFor(it.id).isBackgroundWatched }

    /** Every account that should hold a live connection or UnifiedPush (INSTANT). */
    fun instantCredentials(): List<AccountCredentials> =
        allCredentials().filter { deliveryFor(it.id) == AccountDelivery.INSTANT }

    // ---- app-lock preference ----

    fun appLockEnabled(): Boolean = prefs.getBoolean(KEY_APP_LOCK, false)
    fun setAppLockEnabled(value: Boolean) = prefs.edit().putBoolean(KEY_APP_LOCK, value).apply()

    // ---- internals ----

    private fun saveAccounts(list: List<StoredAccount>) {
        prefs.edit().putString(KEY_ACCOUNTS, json.encodeToString(list)).apply()
        live.publish(list)
    }

    private fun writePassword(id: String, password: String) {
        val encrypted = Base64.encodeToString(
            KeystoreCrypto.encrypt(password.toByteArray(Charsets.UTF_8), aadFor(id)),
            Base64.NO_WRAP,
        )
        prefs.edit().putString(passwordKey(id), encrypted).apply()
    }

    private fun readPassword(id: String): String? {
        val encrypted = prefs.getString(passwordKey(id), null) ?: return null
        val raw = Base64.decode(encrypted, Base64.NO_WRAP)
        // Current format binds the blob to this account id via AAD.
        runCatching {
            String(KeystoreCrypto.decrypt(raw, aadFor(id)), Charsets.UTF_8)
        }.getOrNull()?.let { return it }
        // Legacy blob (encrypted before AAD binding): decrypt unbound, then transparently
        // re-write it bound to the account so future reads use the hardened path.
        return runCatching {
            String(KeystoreCrypto.decrypt(raw), Charsets.UTF_8)
        }.getOrNull()?.also { writePassword(id, it) }
    }

    private fun readDavPassword(id: String): String {
        val encrypted = prefs.getString(davPasswordKey(id), null) ?: return ""
        return runCatching {
            String(KeystoreCrypto.decrypt(Base64.decode(encrypted, Base64.NO_WRAP), davAadFor(id)), Charsets.UTF_8)
        }.getOrDefault("")
    }

    private fun davAadFor(id: String) = "davpw:$id".toByteArray(Charsets.UTF_8)

    private fun davPasswordKey(id: String) = "davpw_$id"

    /** AAD tying a password blob to its account slot, so it can't be swapped between accounts. */
    private fun aadFor(id: String) = "pw:$id".toByteArray(Charsets.UTF_8)

    private fun passwordKey(id: String) = "pw_$id"

    /** Migrate a pre-multi-account single account into the accounts list once.
     *  Writes KEY_ACCOUNTS outside [saveAccounts], but needs no publish: the only call that can
     *  find anything to migrate is the [live] seeding read in the constructor, whose result
     *  already includes the migrated account. */
    @Synchronized
    private fun migrateIfNeeded() {
        if (prefs.contains(KEY_ACCOUNTS)) return
        val server = prefs.getString(LEGACY_SERVER, null) ?: return
        val username = prefs.getString(LEGACY_USERNAME, null) ?: return
        val passwordEnc = prefs.getString(LEGACY_PASSWORD, null) ?: return
        val id = UUID.randomUUID().toString()
        val account = StoredAccount(
            id = id,
            server = server,
            username = username,
            accountName = prefs.getString(LEGACY_ACCOUNT_NAME, "").orEmpty(),
            inboxId = prefs.getString(LEGACY_INBOX_ID, null),
            inboxName = prefs.getString(LEGACY_INBOX_NAME, "Inbox") ?: "Inbox",
            unread = prefs.getInt(LEGACY_UNREAD, 0),
        )
        prefs.edit()
            .putString(KEY_ACCOUNTS, json.encodeToString(listOf(account)))
            .putString(KEY_CURRENT, id)
            .putString(passwordKey(id), passwordEnc)
            .remove(LEGACY_SERVER)
            .remove(LEGACY_USERNAME)
            .remove(LEGACY_PASSWORD)
            .remove(LEGACY_ACCOUNT_NAME)
            .remove(LEGACY_INBOX_ID)
            .remove(LEGACY_INBOX_NAME)
            .remove(LEGACY_UNREAD)
            .apply()
    }

    private companion object {
        const val PREFS_NAME = "gridlink_account"
        const val KEY_ACCOUNTS = "accounts"
        const val KEY_CURRENT = "current"
        const val KEY_PUSH_ALL = "push_all_accounts"
        const val KEY_PER_ACCOUNT_DELIVERY = "per_account_delivery"
        const val KEY_APP_LOCK = "app_lock_enabled"
        const val KEY_CALENDAR_PREFS = "calendar_prefs"

        // Legacy single-account keys (migrated on first run).
        const val LEGACY_SERVER = "server"
        const val LEGACY_USERNAME = "username"
        const val LEGACY_PASSWORD = "password_enc"
        const val LEGACY_ACCOUNT_NAME = "account_name"
        const val LEGACY_INBOX_ID = "inbox_id"
        const val LEGACY_INBOX_NAME = "inbox_name"
        const val LEGACY_UNREAD = "unread"
    }
}

/**
 * [accounts] with [accountId]'s stored inbox unread set to [unread], when [mailboxId] is that
 * account's known inbox; otherwise [accounts] unchanged. The decision behind
 * [AccountStore.setInboxUnread], kept apart from storage so a JVM test can run it.
 */
internal fun withInboxUnread(
    accounts: List<StoredAccount>,
    accountId: String,
    mailboxId: String,
    unread: Int,
): List<StoredAccount> = accounts.map {
    if (it.id == accountId && it.inboxId == mailboxId && it.unread != unread) {
        it.copy(unread = unread.coerceAtLeast(0))
    } else {
        it
    }
}

/**
 * This account with the connection settings a fresh sign-in arrived with (GitHub #48 follow-up,
 * Gemini review #2): signing in again to fix a wrong port or a missing SMTP server must not keep
 * the broken values. Blank hosts mean "not given" and keep what was stored.
 */
private fun StoredAccount.withConnection(
    server: String,
    imapHost: String,
    imapPort: Int,
    imapSecurity: ConnectionSecurity,
    smtpHost: String,
    smtpPort: Int,
    smtpSecurity: ConnectionSecurity,
): StoredAccount {
    var out = this
    if (server.isNotBlank()) out = out.copy(server = server.trim())
    if (imapHost.isNotBlank()) {
        out = out.copy(imapHost = imapHost.trim(), imapPort = imapPort, imapSecurity = imapSecurity)
    }
    if (smtpHost.isNotBlank()) {
        out = out.copy(smtpHost = smtpHost.trim(), smtpPort = smtpPort, smtpSecurity = smtpSecurity)
    }
    return out
}
