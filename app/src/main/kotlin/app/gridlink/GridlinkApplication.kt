package app.gridlink

import android.app.Application
import android.content.Context
import app.gridlink.core.data.DataFactory
import app.gridlink.core.data.account.AccountStore
import app.gridlink.core.data.dav.DavRepository
import app.gridlink.core.data.mail.MailRepository
import app.gridlink.core.data.mail.OutboxScheduler
import app.gridlink.core.data.calendar.WidgetAgendaReader
import app.gridlink.core.data.mail.WidgetInboxReader
import app.gridlink.core.data.settings.SettingsRepository
import app.gridlink.core.data.storage.StorageRepository
import app.gridlink.core.jmap.JmapClient
import app.gridlink.pgp.OpenKeychainPgpEngine
import app.gridlink.push.UnifiedPushManager
import app.gridlink.push.UnifiedPushStateStore
import app.gridlink.security.AppLock
import app.gridlink.send.Outbox
import app.gridlink.send.SendOutbox
import app.gridlink.ui.connect.OutlookSignIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Simple manual DI container — holds app-wide singletons. */
class AppContainer(context: Context) {
    /** Content Uris shared into the app (ACTION_SEND), awaiting attachment by the next compose
     *  screen (Codeberg #45). A transient one-shot handoff between MainActivity and ComposeScreen;
     *  the compose screen reads and clears it. */
    var pendingShareUris: List<android.net.Uri> = emptyList()

    val accountStore: AccountStore = AccountStore(context.applicationContext)
    val settingsRepository: SettingsRepository = SettingsRepository(context.applicationContext)
    private val jmapClient: JmapClient = JmapClient()

    /** OpenPGP via the OpenKeychain provider (binds lazily; harmless when not installed). */
    val pgpEngine: OpenKeychainPgpEngine =
        OpenKeychainPgpEngine(context.applicationContext, settingsRepository)
    private val dataLayer =
        DataFactory.create(context.applicationContext, jmapClient, accountStore, pgpEngine, settingsRepository)
    val mailRepository: MailRepository = dataLayer.mailRepository
    val storageRepository: StorageRepository = dataLayer.storageRepository

    /** CalDAV and CardDAV for the Calendar and Contacts tabs. Read-only; see [DavRepository]. */
    val davRepository: DavRepository = dataLayer.davRepository

    /** Cache-only inbox read for the home-screen widgets. Never syncs; see [WidgetInboxReader]. */
    val widgetInboxReader: WidgetInboxReader = dataLayer.widgetInboxReader

    /** Cache-only agenda read for the calendar widget. Never syncs; see [WidgetAgendaReader]. */
    val widgetAgendaReader: WidgetAgendaReader = dataLayer.widgetAgendaReader
    val appLock: AppLock = AppLock(accountStore)

    /** UnifiedPush transport state machine (issue #17); inert without a distributor. */
    val unifiedPushManager: UnifiedPushManager = UnifiedPushManager(
        context.applicationContext,
        accountStore,
        mailRepository,
        UnifiedPushStateStore(context.applicationContext),
    )

    /**
     * App-lifetime scope for work that must outlive a screen (e.g. Undo-send hold-back, or putting
     * a queued message back in the outbox as the composer that held it is being popped — #70).
     */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val sendOutbox: SendOutbox = SendOutbox(appScope)

    /** Drives the Outlook OAuth device flow app-scoped, so it survives the browser round-trip. */
    val outlookSignIn: OutlookSignIn = OutlookSignIn(mailRepository, appScope, context.applicationContext)

    init {
        val appContext = context.applicationContext
        // Fallback new-mail poll: keeps notifications flowing when live push is killed
        // (Android 15+ FGS policies, OEM battery managers — Codeberg #11). Periodic work
        // persists across reboots; a healthy push makes each run a no-op.
        app.gridlink.push.MailFetchWorker.ensureScheduled(appContext)
        // A UnifiedPush transport change (verified, failed, unregistered) re-evaluates
        // which accounts still need a direct connection.
        unifiedPushManager.onTransportStateChanged = {
            // Background trigger: diff, never reseed (gap mail must still notify).
            app.gridlink.push.PushController.apply(appContext, userInitiated = false)
        }
        // Let the data layer arm the delivery worker from any send call site (compose, RSVP, …).
        mailRepository.outboxScheduler = OutboxScheduler { id, delay -> Outbox.enqueue(appContext, id, delay) }
        // A linked sub-account pruned on reconcile (access revoked, Codeberg #31) drops its
        // notification baselines too, exactly like a sign-out — the data layer cannot reach them.
        mailRepository.onAccountPruned = { app.gridlink.push.NewMailNotifier.clear(appContext, it) }
        // A folder the server renumbered (Codeberg #99): every id in it is new, so its baseline
        // describes messages that no longer exist under those numbers. Cleared here, the next
        // pass seeds the folder silently instead of announcing its whole content as new mail.
        mailRepository.onMailboxRenumbered = { accountId, mailboxId ->
            app.gridlink.push.NewMailNotifier.clear(appContext, accountId, mailboxId)
        }
        // Catch-up sweep of cached mail belonging to accounts that no longer exist (Codeberg
        // #121) — rows a removed account left behind, which nothing syncs, nothing prunes and no
        // action can reach. The account list is handed over as a READER, not as a list: the sweep
        // calls it after it has taken its inventory, so an account created while the database was
        // opening (a shared mailbox discovered by the first refresh, #31) is already in it and
        // cannot be mistaken for an orphan. An empty list sweeps nothing (OrphanedAccountCache):
        // purging before the accounts are known would wipe a healthy install's whole cache.
        appScope.launch {
            runCatching { storageRepository.purgeOrphanedAccounts { accountStore.accounts().map { it.id } } }
                .onFailure { android.util.Log.w("Gridlink", "orphaned-cache sweep failed; retried next start", it) }
            // The same for calendars and contacts, which sign-out used to leave behind entirely.
            runCatching { davRepository.purgeOrphanedAccounts { accountStore.accounts().map { it.id } } }
                .onFailure { android.util.Log.w("Gridlink", "orphaned DAV sweep failed; retried next start", it) }
        }
        // Re-arm any send left mid-flight (WorkManager persists jobs, but re-checking is a safety net).
        appScope.launch {
            // First rescue any row stranded in EDITING by a process death mid-edit (#70): its
            // composer is gone, so it becomes a normal QUEUED send again rather than sitting
            // off-worker forever. The re-arm below then schedules it like any other queued item.
            mailRepository.revertEditingOutbox()
            mailRepository.unfinishedOutbox().forEach { item ->
                val delay = (item.notBeforeMillis - System.currentTimeMillis()).coerceAtLeast(0)
                Outbox.enqueue(appContext, item.id, delay)
            }
        }
        // Keep the system contacts/calendar mirror's Android accounts in step with the app's own
        // account list, now and on every change. An account added or removed inside Gridlink never
        // goes near the Settings switch, a new one belongs in the system Calendar and Contacts apps
        // straight away, and a stale Android account is not inert: it keeps a removed mailbox's
        // contacts sitting in the dialler. Cheap and a no-op when the mirror is off, the default.
        app.gridlink.sync.SystemMirror.watch(appScope, appContext, accountStore, settingsRepository)
    }
}

/**
 * Open so the screen tests can subclass it: `TestGridlinkApplication` (src/test) stands up a
 * synchronous WorkManager before [onCreate] builds the container, which under Robolectric the
 * library's startup provider does not do. Nothing in production extends it.
 */
open class GridlinkApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // First, so a crash while the container is being built is caught too (GitHub #49).
        app.gridlink.diag.CrashNote.install(this)
        container = AppContainer(this)
    }
}

/** Convenience accessor for ViewModels (which receive the Application). */
val Application.container: AppContainer
    get() = (this as GridlinkApplication).container
