package app.gridlink.ui.settings

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.gridlink.R
import app.gridlink.container
import app.gridlink.core.data.account.AccountCredentials
import app.gridlink.core.data.account.AccountDelivery
import app.gridlink.core.data.account.AccountMove
import app.gridlink.core.data.account.AuthType
import app.gridlink.core.data.account.ConnectionSecurity
import app.gridlink.core.data.account.MailEndpoint
import app.gridlink.core.data.account.MailProtocol
import app.gridlink.core.data.account.StoredAccount
import app.gridlink.core.data.account.StoredIdentity
import app.gridlink.core.data.account.SyncWindow
import app.gridlink.core.data.account.moved
import app.gridlink.core.data.mail.OAuthDeniedException
import app.gridlink.core.data.mail.OAuthProvider
import app.gridlink.core.data.pgp.PgpResult
import app.gridlink.pgp.PgpProviders
import app.gridlink.push.NewMailNotifier
import app.gridlink.push.PushController
import app.gridlink.ui.components.resolveAccountColors
import app.gridlink.ui.connect.oauthFailureMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Backs the Accounts list and per-account detail screens in Settings. */
class AccountsViewModel(application: Application) : AndroidViewModel(application) {
    private val store = application.container.accountStore
    private val storage = application.container.storageRepository
    private val dav = application.container.davRepository
    private val mail = application.container.mailRepository
    private val pgp = application.container.pgpEngine
    private val settings = application.container.settingsRepository

    /** The "Separator line above the signature" setting (#90), so the identity editor's signature
     *  preview shows what the composer will actually write — with the "-- " line or without it.
     *  Read here rather than in the composable: the preview must never claim a shape the composer
     *  does not produce. */
    val signatureDelimiter: StateFlow<Boolean> = settings.signatureDelimiter
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** Live from the store, not a snapshot refreshed after this screen's own edits: the same
     *  screen also has to follow writes it did not make — discovery adding or pruning a shared
     *  account under a login (issue #31) changes what "Shared accounts: …" must say. */
    val accounts: StateFlow<List<StoredAccount>> = store.accountsFlow

    private val _currentId = MutableStateFlow(store.currentId())
    val currentId = _currentId.asStateFlow()

    /** Imported accounts still awaiting their one-time sign-in (inert, not yet dismissed). Reactive:
     *  derived from [accounts] so signing one in or dismissing it drops it from the Backup list. */
    val pendingImportAccounts: StateFlow<List<StoredAccount>> = accounts
        .map { list -> list.filter { it.importPending && store.credentials(it.id) == null } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, store.pendingImportAccounts())

    /** Whether an account has a stored credential (false == inert, awaiting sign-in). */
    fun isSignedIn(id: String): Boolean = store.credentials(id) != null

    /** Swipe-dismiss: disconnect and REMOVE the imported account entirely (it leaves the account
     *  list; the user can re-import it later). Undoable via [restoreImport]. */
    fun dismissImport(id: String) {
        store.remove(id)
        refresh()
    }

    /** Undo a dismiss: re-add the removed account, back on the "accounts to sign in" list. */
    fun restoreImport(account: StoredAccount) {
        store.readdImportedAccount(account)
        refresh()
    }

    /** Cached-message count for the account detail screen currently open. */
    private val _cacheCount = MutableStateFlow(0)
    val cacheCount = _cacheCount.asStateFlow()

    /** "Test connection" result on the account detail screen. */
    sealed interface ConnTest {
        data object Idle : ConnTest
        data object Testing : ConnTest
        data object Ok : ConnTest
        data class Failed(val message: String) : ConnTest
    }

    private val _connTest = MutableStateFlow<ConnTest>(ConnTest.Idle)
    val connTest = _connTest.asStateFlow()

    fun clearConnTest() { _connTest.value = ConnTest.Idle }

    /**
     * Try the (possibly edited) server settings without saving. A blank password
     * falls back to the stored one, so testing after only changing the host works.
     */
    fun testConnection(
        accountId: String,
        server: String,
        username: String,
        password: String,
        isImap: Boolean,
        imapHost: String,
        imapPort: Int?,
        imapSecurity: ConnectionSecurity,
        smtpHost: String,
        smtpPort: Int?,
        smtpSecurity: ConnectionSecurity,
    ) {
        _connTest.value = ConnTest.Testing
        viewModelScope.launch {
            val stored = store.credentials(accountId)
            val pw = password.ifBlank { stored?.password.orEmpty() }
            val credentials = AccountCredentials(
                server = server.trim(),
                username = username.trim(),
                password = pw,
                id = accountId,
                protocol = if (isImap) MailProtocol.IMAP else MailProtocol.JMAP,
                imap = if (isImap) MailEndpoint(imapHost.trim(), imapPort ?: 0, imapSecurity) else null,
                smtp = if (isImap) MailEndpoint(smtpHost.trim(), smtpPort ?: 0, smtpSecurity) else null,
                // Keep the stored auth mode so API-token accounts test with Bearer, not Basic.
                authType = store.account(accountId)?.authType ?: AuthType.BASIC,
                // Carry the stored OAuth tokens: without them an OAuth account tests with an empty
                // password and always fails, a false negative (audit A5).
                oauth = stored?.oauth,
            )
            _connTest.value = mail.testConnection(credentials).fold(
                onSuccess = { ConnTest.Ok },
                onFailure = { ConnTest.Failed(it.message ?: it.javaClass.simpleName) },
            )
        }
    }

    /** Re-read the selected account after any change ([accounts] itself follows the store). */
    fun refresh() {
        _currentId.value = store.currentId()
    }

    fun account(id: String): StoredAccount? = store.account(id)

    /** Whether this account is watched in the background for new mail (Instant or Every 30 minutes).
     *  An unwatched account's notifications toggle is inert, so the UI greys it (issue A8). */
    fun isWatched(id: String): Boolean = store.deliveryFor(id).isBackgroundWatched

    /** Whether anyone has chosen per account yet; before that, the 2.1.11 rule still applies. */
    fun perAccountDelivery(): Boolean = store.perAccountDelivery()

    /** How this account gets new mail (support 12-17-2026). */
    fun delivery(id: String): AccountDelivery = store.deliveryFor(id)

    /** Change how this account gets new mail, then re-arm push so it takes effect at once. */
    fun setDelivery(id: String, delivery: AccountDelivery) {
        store.setDelivery(id, delivery)
        refresh()
        PushController.apply(getApplication(), userInitiated = true)
    }

    fun syncWindow(id: String): SyncWindow = store.syncWindow(id)

    fun setSyncWindow(id: String, window: SyncWindow) {
        store.setSyncWindow(id, window)
        refresh()
    }

    /** Set the account's accent colour (ARGB), or null for auto. */
    fun setColor(id: String, color: Int?) {
        store.setColor(id, color)
        refresh()
    }

    /** Enable/disable new-mail notifications for an account; re-arm push to apply. */
    fun setNotificationsEnabled(id: String, enabled: Boolean) {
        store.setNotificationsEnabled(id, enabled)
        if (enabled) {
            // The account's baselines froze while it was excluded from every diff pass;
            // drop them so re-enabling reseeds silently instead of bursting weeks of mail.
            NewMailNotifier.clear(getApplication(), id)
        }
        refresh()
        PushController.apply(getApplication(), userInitiated = true)
    }

    /** Load this account's cached-message count into [cacheCount]. */
    fun loadCacheCount(id: String) {
        viewModelScope.launch { _cacheCount.value = storage.accountMessageCount(id) }
    }

    /** Clear just this account's cached mail, then refresh the displayed count. */
    fun clearAccountCache(id: String) {
        viewModelScope.launch {
            storage.clearAccountCache(id)
            mail.resetSyncState()
            _cacheCount.value = storage.accountMessageCount(id)
        }
    }

    fun switchTo(id: String) {
        store.setCurrent(id)
        refresh()
    }

    /** Save the order the Accounts list now shows (a drag released). See [AccountStore.reorder]. */
    fun reorder(orderedIds: List<String>) {
        keepAutoColors()
        store.reorder(orderedIds)
    }

    /** One step from the row's long-press menu, over the ids the Accounts list shows. */
    fun move(shownIds: List<String>, id: String, move: AccountMove) {
        keepAutoColors()
        store.reorder(shownIds.moved(id, move))
    }

    /**
     * An account with no chosen colour gets one by its place in the list ([resolveAccountColors]),
     * so moving it would repaint it and every account it passed. Freeze those colours first, so an
     * account keeps the colour the user already knows it by.
     */
    private fun keepAutoColors() {
        val accounts = store.accounts()
        val resolved = resolveAccountColors(accounts.map { it.id to it.color })
        accounts.filter { it.color == null }.forEach { account ->
            resolved[account.id]?.let { store.setColor(account.id, it) }
        }
    }

    /** The "Show All inboxes in the menu" switch. See [SettingsRepository.showAllInboxes]. */
    val showAllInboxes: StateFlow<Boolean> = settings.showAllInboxes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    // On the app scope: the screen can be left on the same tap, and a cancelled write would leave
    // the switch drawn off over a drawer that still shows the row.
    fun setShowAllInboxes(show: Boolean) {
        getApplication<Application>().container.appScope.launch { settings.setShowAllInboxes(show) }
    }

    /** Accounts switched off under "Included accounts". See [SettingsRepository.mergedInboxExcluded]. */
    val mergedInboxExcluded: StateFlow<Set<String>> = settings.mergedInboxExcluded
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    fun setInMergedInbox(id: String, included: Boolean) {
        getApplication<Application>().container.appScope.launch { settings.setInMergedInbox(id, included) }
    }

    /** Persist edits. A blank [password] keeps the existing one. */
    fun save(
        id: String,
        accountName: String,
        server: String,
        username: String,
        password: String,
        signature: String? = null,
        identities: List<StoredIdentity>? = null,
        defaultIdentityId: String? = null,
        imapHost: String? = null,
        imapPort: Int? = null,
        imapSecurity: ConnectionSecurity? = null,
        smtpHost: String? = null,
        smtpPort: Int? = null,
        smtpSecurity: ConnectionSecurity? = null,
        davServer: String? = null,
    ) {
        store.updateAccount(
            id, server = server, username = username, accountName = accountName, signature = signature,
            imapHost = imapHost, imapPort = imapPort, imapSecurity = imapSecurity,
            smtpHost = smtpHost, smtpPort = smtpPort, smtpSecurity = smtpSecurity,
            davServer = davServer,
        )
        if (identities != null) store.setIdentities(id, identities)
        store.setDefaultIdentity(id, defaultIdentityId)
        if (password.isNotBlank()) {
            store.updatePassword(id, password)
            // Saving a password signs in an inert BASIC import — take it off the pending list.
            store.setImportPending(id, false)
        }
        refresh()
    }

    /** Whether the account has its own calendar and contacts password. */
    fun hasDavPassword(id: String): Boolean = store.hasDavPassword(id)

    /** Keep a separate calendar and contacts password, or go back to the mail one when blank. */
    fun saveDavPassword(id: String, password: String) = store.updateDavPassword(id, password)

    // --- Sign in an inert (imported) account via Microsoft OAuth device flow ---

    /** Device-flow sign-in state for the account detail screen of an inert OAuth account. */
    sealed interface AccountSignIn {
        data object Idle : AccountSignIn
        data object Starting : AccountSignIn
        data class Approval(
            val userCode: String,
            val verificationUri: String,
            val verificationUriComplete: String?,
        ) : AccountSignIn
        data object Connecting : AccountSignIn
        data class Failed(val message: String, val offerAppPassword: Boolean) : AccountSignIn
        data object Success : AccountSignIn
    }

    private val _accountSignIn = MutableStateFlow<AccountSignIn>(AccountSignIn.Idle)
    val accountSignIn: StateFlow<AccountSignIn> = _accountSignIn.asStateFlow()
    private var accountSignInJob: Job? = null

    /** Launch the Microsoft device flow for an inert OAuth [accountId] and drive it to completion. */
    fun startAccountOAuth(accountId: String) {
        val account = store.account(accountId) ?: return
        val provider = OAuthProvider.forImapHost(account.imapHost) ?: return
        if (_accountSignIn.value != AccountSignIn.Idle && _accountSignIn.value !is AccountSignIn.Failed) return
        _accountSignIn.value = AccountSignIn.Starting
        accountSignInJob = viewModelScope.launch {
            val result = mail.runProviderDeviceFlow(provider) { device ->
                _accountSignIn.value = AccountSignIn.Approval(
                    device.userCode, device.verificationUri, device.verificationUriComplete,
                )
            }
            result.fold(
                onSuccess = { tokens ->
                    _accountSignIn.value = AccountSignIn.Connecting
                    runCatching { mail.signInImportedOAuth(accountId, provider, tokens) }.fold(
                        onSuccess = {
                            store.setImportPending(accountId, false)
                            refresh()
                            _accountSignIn.value = AccountSignIn.Success
                        },
                        onFailure = { e ->
                            _accountSignIn.value = AccountSignIn.Failed(
                                e.message ?: getApplication<Application>().getString(R.string.gl_misc_sign_in_failed),
                                offerAppPassword = true,
                            )
                        },
                    )
                },
                onFailure = { e ->
                    val msg = if (e is OAuthDeniedException) {
                        oauthFailureMessage(getApplication(), e.failure)
                    } else {
                        e.message ?: getApplication<Application>().getString(R.string.gl_misc_sign_in_failed)
                    }
                    _accountSignIn.value = AccountSignIn.Failed(msg, offerAppPassword = true)
                },
            )
        }
    }

    /** Cancel an in-progress device flow; the account stays inert and retryable. */
    fun cancelAccountOAuth() {
        accountSignInJob?.cancel()
        accountSignInJob = null
        _accountSignIn.value = AccountSignIn.Idle
    }

    /** Reset sign-in state (e.g. on entering/leaving the account detail screen). */
    fun resetAccountSignIn() { _accountSignIn.value = AccountSignIn.Idle }

    /** OAuth→app-password fallback: drop OAuth material so a password field signs the account in. */
    fun switchAccountToAppPassword(accountId: String) {
        accountSignInJob?.cancel()
        accountSignInJob = null
        store.convertToBasicAuth(accountId)
        refresh()
        _accountSignIn.value = AccountSignIn.Idle
    }

    // --- OpenPGP (OpenKeychain) ---

    /** Whether an OpenPGP provider is installed and bindable. */
    private val _pgpAvailable = MutableStateFlow(false)
    val pgpAvailable = _pgpAvailable.asStateFlow()

    /** Sign-key chooser round-trip state for the account detail screen. */
    sealed interface PgpSetup {
        data object Idle : PgpSetup
        data class NeedsInteraction(val pendingIntent: PendingIntent) : PgpSetup
        data class Failed(val message: String?) : PgpSetup
    }

    private val _pgpSetup = MutableStateFlow<PgpSetup>(PgpSetup.Idle)
    val pgpSetup = _pgpSetup.asStateFlow()

    /** The OpenPGP apps installed right now. Refreshed on entering the screen, never cached for
     *  the process lifetime: providers are installed and removed while the app lives. */
    private val _pgpProviders = MutableStateFlow<List<String>>(emptyList())
    val pgpProviders = _pgpProviders.asStateFlow()

    /** The one Gridlink will actually bind — the stored choice while it is still installed, the
     *  default otherwise ([PgpProviders.resolve]). It is what the row must show: naming the stored
     *  choice instead would keep printing an app that was uninstalled. */
    private val _pgpProviderInUse = MutableStateFlow<String?>(null)
    val pgpProviderInUse = _pgpProviderInUse.asStateFlow()

    /**
     * ⛔ Both values are computed FIRST and published together, with no suspension between the two
     * assignments. Publishing the list before resolving the choice opens a frame where the row is
     * drawn (two providers) with nothing in use — and a tap in that frame used to read "in use =
     * nothing", which is not a provider anyone can be switching away from.
     *
     * ⛔ The package-manager query runs on IO: `queryIntentServices` is a binder round trip to
     * `system_server`, and `viewModelScope` is the main thread.
     *
     * ⭐ The last line writes down the provider in use when nothing was written down yet, so a
     * device with a single OpenPGP app does not silently change provider the day a second one is
     * installed ([PgpProviders.providerToPin]). It settles after one pass — the second visit finds
     * a stored value and writes nothing — and it clears no signing key: the provider it records is
     * the one already in use, which is not a switch of keyring.
     */
    fun refreshPgpAvailable() {
        viewModelScope.launch {
            val installed = withContext(Dispatchers.IO) { PgpProviders.installed(getApplication()) }
            val stored = settings.pgpProvider.first()
            val inUse = PgpProviders.resolve(installed, stored)
            _pgpProviders.value = installed
            _pgpProviderInUse.value = inUse
            _pgpAvailable.value = pgp.isAvailable()
            PgpProviders.providerToPin(stored, inUse)?.let { settings.setPgpProvider(it) }
        }
    }

    /**
     * Persist [packageName] as the OpenPGP app to use, and — only when that is a real switch of
     * keyring ([PgpProviders.switchErasesKeys]) — drop every account's signing key.
     *
     * ⛔ What is in use is re-read HERE, from storage, never taken from [_pgpProviderInUse]: that
     * one is screen state, and a tap can land before it holds anything. Reading it would then say
     * "nothing in use", and the keys of every account would be destroyed for a choice that changed
     * nothing.
     *
     * ⭐ The choice is written BEFORE the keys are cleared (WYSIWYG): between the two writes what
     * the screen shows must already be what the app uses, never the reverse.
     */
    fun setPgpProvider(packageName: String) {
        viewModelScope.launch {
            val installed = withContext(Dispatchers.IO) { PgpProviders.installed(getApplication()) }
            val inUse = PgpProviders.resolve(installed, settings.pgpProvider.first())
            settings.setPgpProvider(packageName)
            _pgpProviderInUse.value = packageName
            if (PgpProviders.switchErasesKeys(inUse, packageName)) {
                store.clearPgpSignKeys()
                refresh()
            }
            _pgpAvailable.value = pgp.isAvailable()
        }
    }

    fun clearPgpSetup() { _pgpSetup.value = PgpSetup.Idle }

    /**
     * Open the provider's sign-key chooser for this account (hinted with its
     * address). On success the key is persisted and PGP enabled; a
     * [PgpSetup.NeedsInteraction] state asks the UI to run the pending intent
     * and call back with its result Intent.
     */
    fun choosePgpKey(accountId: String, interactionResult: Intent? = null) {
        val account = store.account(accountId) ?: return
        viewModelScope.launch {
            when (val result = pgp.getSignKeyId(account.username, interactionResult)) {
                is PgpResult.Success -> {
                    store.setPgp(
                        accountId,
                        enabled = true,
                        signKeyId = result.value,
                        encryptByDefault = account.pgpEncryptByDefault,
                    )
                    refresh()
                    _pgpSetup.value = PgpSetup.Idle
                }
                is PgpResult.UserInteractionRequired ->
                    _pgpSetup.value = PgpSetup.NeedsInteraction(result.pendingIntent)
                is PgpResult.Error -> _pgpSetup.value = PgpSetup.Failed(result.message)
                PgpResult.NotAvailable -> _pgpSetup.value = PgpSetup.Failed(null)
            }
        }
    }

    /** Toggle PGP off (keeps the chosen key), or update encrypt-by-default. */
    fun setPgp(accountId: String, enabled: Boolean, encryptByDefault: Boolean) {
        val account = store.account(accountId) ?: return
        store.setPgp(accountId, enabled, account.pgpSignKeyId, encryptByDefault)
        refresh()
    }

    /**
     * Sign out and purge that account's cached mail + the attachment cache. Signing out a login
     * cascades to the JMAP sub-accounts linked to it (issue #31): they share its credential, so
     * they cannot outlive it — each has its cache, notification baseline and push torn down too.
     */
    fun signOut(id: String) {
        val app = getApplication<Application>()
        // Everything this sign-out will remove, resolved BEFORE removal so UnifiedPush teardown
        // (which needs the credentials) and the cache purge can run per removed account.
        val target = store.account(id)
        val toRemove = buildList {
            add(id)
            if (target != null && !target.isLinked) addAll(store.linkedAccounts(id).map { it.id })
        }.distinct()
        store.allCredentials().filter { it.id in toRemove }.forEach {
            app.container.unifiedPushManager.teardown(it)
        }
        val removed = store.removeCascading(id).ifEmpty { toRemove }
        removed.forEach { NewMailNotifier.clear(app, it) }
        refresh()
        mail.resetSyncState()
        viewModelScope.launch {
            removed.forEach {
                mail.disconnectImap(it)
                storage.purgeAccount(it)
                // Its calendars and address books too: without this a removed account's events and
                // contacts stayed in the database for good, out of sight but never deleted.
                dav.clearAccount(it)
            }
            // Then anything else left by an account that is no longer configured (Codeberg
            // #121): the per-id purges above only cover what THIS sign-out removed, and a row
            // whose account went by any other path is exactly the ghost the unified list used to
            // draw unlabelled. Sweeps nothing while the store lists no account at all.
            storage.purgeOrphanedAccounts { store.accounts().map { it.id } }
            dav.purgeOrphanedAccounts { store.accounts().map { it.id } }
        }
        PushController.apply(app, userInitiated = true)
    }
}
