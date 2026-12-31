package app.gridlink.push

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.gridlink.container
import app.gridlink.core.data.account.AccountCredentials
import app.gridlink.core.data.account.MailProtocol
import app.gridlink.core.data.mail.SignInFailure
import app.gridlink.core.data.mail.classifySignInFailure
import app.gridlink.net.ConnectivityWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Foreground service holding JMAP EventSource (SSE) connections so new mail
 * arrives instantly — no Google/FCM. Watches the current account, or all accounts
 * when enabled. Reconnects when a connection drops and notifies for mail that
 * arrived during the gap. A `generation` counter retires stale connections when
 * the service is (re)started, e.g. on account switch.
 */
class PushService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Open connections, keyed by LOGIN id — one socket per login, not per account (issue #31). */
    private val connections = ConcurrentHashMap<String, Closeable>()

    /**
     * Which login's connection carries each account: account id → login id. Rebuilt on every arm,
     * alongside the grouping in [reconnectAll]. Without it [isConnected] can only be asked about
     * accounts that happen to BE their own login, since [connections] is keyed by login id.
     */
    private val carriedBy = ConcurrentHashMap<String, String>()

    /**
     * Logins whose server has no EventSource to open: login id → the generation that found out. Left
     * to the 30-minute poll until the next arm, rather than retried forever
     * (GitHub #51: a login and a session fetch every five seconds, all day, for nothing).
     */
    private val parked = ConcurrentHashMap<String, Int>()

    /** How often in a row each login's connection failed: what its next wait is worked out from. */
    private val failures = ConcurrentHashMap<String, Int>()

    /** Counts the time asleep too, which is most of what a push connection lives through. */
    private val clock: () -> Long = SystemClock::elapsedRealtime

    @Volatile
    private var generation = 0

    private val main = Handler(Looper.getMainLooper())

    private var connectivity: ConnectivityWatcher? = null

    private val stayAwakeFor = reconnectHoldOn(this, clock) { Log.i(TAG, it) }

    /** The alarm that finds a dead connection while the phone sleeps. See [WakeTick]. */
    private val wake = wakeTickOn(
        this,
        scope,
        generationNow = { generation },
        connections = { connections },
        isParked = { parked.containsKey(it) },
        log = { Log.i(TAG, it) },
    )

    override fun onCreate() {
        super.onCreate()
        instance = this
        isRunning = true
        Notifications.ensureChannels(this)
        // specialUse, not dataSync: Android 15+ budgets dataSync foreground services
        // (~6h/24h, then a forced stop with background restarts blocked), which silently
        // killed push on newer devices (Codeberg #11). A persistent email-push connection
        // is exactly what specialUse exists for (same choice as K-9/Thunderbird); the
        // subtype declaration lives on the <service> entry in the manifest.
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        // Android 15+ can refuse a foreground-service start outright (a system/OEM policy, a
        // background-start restriction), and the refusal lands HERE, in the service's own
        // startForeground — not at the caller's ContextCompat.startForegroundService, which only
        // schedules the start. Left to propagate it takes the whole process down, and because the
        // start is retried (BootReceiver at every boot, START_STICKY, transport callbacks) that is
        // a crash loop, not a one-off (#98). Swallow it and stop cleanly instead: [MailFetchWorker]
        // keeps mail flowing within ~30 minutes, and the account screen reports "Periodic" rather
        // than claiming a live connection. ForegroundServiceStartNotAllowedException (API 31+) and
        // MissingForegroundServiceTypeException are both IllegalStateException; a permission refusal
        // is a SecurityException — RuntimeException covers all of them without hiding real bugs.
        try {
            ServiceCompat.startForeground(this, Notifications.SERVICE_ID, Notifications.serviceNotification(this), type)
        } catch (e: RuntimeException) {
            Log.w(TAG, "startForeground refused; fallback poll carries delivery", e)
            stopSelf()
            return
        }
        connectivity = ConnectivityWatcher(this) { main.post { onNetworkBack() } }
        connectivity?.start()
    }

    /** The network is back: connect again now, not at the end of a wait that began without one. */
    private fun onNetworkBack() {
        // Posted from the watcher's thread: this service may have been destroyed since.
        if (instance !== this) return
        val arm = networkArm(generation)
        generation = arm.gen
        Log.i(TAG, PushReconnect.networkArmLine(arm.gen))
        scope.launch { reconnectAll(arm.gen, arm.userInitiated) }
    }

    /** Android 15+ FGS timeout (belt: specialUse should never receive one). Stop gracefully
     *  instead of taking the system's ANR/kill; [MailFetchWorker] keeps mail flowing. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service timed out (type $fgsType); stopping, fallback poll takes over")
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val gen = ++generation
        // A silent baseline reseed is allowed only on user-initiated arms (app open, settings
        // toggles), and even then only for the inbox the user is looking at — see
        // [shouldResetBaseline], applied per account in [watch]. Background re-arms (transport
        // callbacks, STICKY restarts: null intent) must DIFF instead — mail that arrived
        // during the gap still gets announced.
        val userInitiated = intent?.getBooleanExtra(EXTRA_USER_INITIATED, false) ?: false
        scope.launch { reconnectAll(gen, userInitiated) }
        return START_STICKY
    }

    private suspend fun reconnectAll(gen: Int, userInitiated: Boolean) {
        resetArmState(connections, carriedBy, parked, failures)
        val store = application.container.accountStore
        val up = application.container.unifiedPushManager
        // Only accounts set to Instant hold a connection; see [AccountStore.deliveryFor].
        val watched = store.instantCredentials()
        // Honour the per-account notification opt-out; UnifiedPush-active accounts are
        // served by their endpoint (issue #17) and hold no direct connection here.
        // 🔴 And never an account whose credential the server has already refused. This loop
        // reconnects on a fixed delay and never gives up, so a 401 here is not one failed login, it
        // is a failed login every few seconds for as long as the phone is on — the fastest possible
        // way to get banned by the very server we are trying to read mail from. See
        // [StoredAccount.authRejected]; a new password re-arms it.
        val accounts = watched.filter {
            store.notificationsEnabled(it.id) && !up.isActive(it.id) && !store.authRejected(it.id)
        }
        wake.arm(gen, imapLogins(accounts) { store.account(it)?.loginKey() })
        if (accounts.isEmpty()) {
            stopSelf()
            return
        }
        // One EventSource per login (issue #31): a login's session carries StateChanges for the
        // accounts it is a MEMBER of, so those ride a single socket; group by the login and fan a
        // change out to every account in the group. Caveat (verified against Stalwart): an
        // ACL-shared sub-account's changes are NEVER delivered on this socket — the server
        // subscribes the login's member accounts only — so [MailFetchWorker] polls linked
        // sub-accounts every cycle too, and the fan-out below is their instant catch-up whenever
        // the login's own mail wakes us.
        val groups = accounts.groupBy { store.account(it.id)?.loginKey() ?: it.id }
        // Record the grouping BEFORE opening anything, so the status line can resolve an account to
        // its connection from the first refresh on (it reads "no connection yet", never "unknown
        // account"). Cleared at the top of every arm, so a regrouped or dropped account leaves no
        // stale entry behind.
        groups.forEach { (loginId, group) -> group.forEach { carriedBy[it.id] = loginId } }
        groups.forEach { (loginId, group) -> watch(loginId, group, gen, userInitiated) }
        Log.i(TAG, "Watching ${accounts.size} account(s) over ${groups.size} connection(s) for new mail")
    }

    /** (Re)establish the single push connection for one login and fan changes out to its accounts. */
    private suspend fun watch(loginId: String, group: List<AccountCredentials>, gen: Int, userInitiated: Boolean) {
        if (gen != generation) return
        val repo = application.container.mailRepository
        // The handle this arm ends up holding. onClosed fires on the transport's own thread.
        val mine = AtomicReference<Closeable?>(null)
        val heldSince = AtomicReference<Long?>(null)
        val closed = AtomicBoolean(false)
        runCatching {
            seedBaselines(group, userInitiated)
            // Any credential in the group reaches the shared session; prefer the login's own.
            val owner = group.firstOrNull { it.id == loginId } ?: group.first()
            val watchedJmapIds = group.mapNotNull { it.jmapAccountId }.toSet()
            val handle = repo.openAccountPush(
                owner,
                onChanged = { if (gen == generation) scope.launch { group.forEach { onAccountChanged(it) } } },
                onClosed = {
                    closed.set(true)
                    val held = heldSince.get()?.let { clock() - it }
                    // Drop the dead connection now, not at the delayed retry: the status
                    // line reads isConnected and must say "connecting", not "direct".
                    mine.get()?.let { retractOwnConnection(connections, loginId, it) }
                    if (gen == generation) scheduleReconnect(loginId, group, gen, held)
                },
                watchedJmapAccountIds = watchedJmapIds,
            )
            heldSince.set(clock())
            mine.set(handle)
            // A newer arm has started since: this handle belongs to nobody.
            if (gen != generation) {
                runCatching { handle.close() }
                return
            }
            connections[loginId] = handle
            // onClosed may have run before [mine] was set and dropped nothing, and the next arm may
            // have cleared the map just before this one wrote to it.
            if (closed.get() || gen != generation) retractOwnConnection(connections, loginId, handle)
        }.onFailure {
            if (gen == generation && !PushController.isWatchFailureRetryable(it)) {
                park(loginId, gen)
                return
            }
            Log.e(TAG, "Push watch failed for login $loginId", it)
            // A refusal ends the arm instead of restarting it. Every account on this socket shares
            // the login's credential, so they are all refused together and all park together; the
            // next successful sign-in from the UI clears them.
            if (classifySignInFailure(it) == SignInFailure.REJECTED) {
                refuse(group)
                return
            }
            scheduleReconnect(loginId, group, gen, heldMillis = null)
        }
    }

    private suspend fun seedBaselines(group: List<AccountCredentials>, userInitiated: Boolean) {
        val currentId = application.container.accountStore.currentId()
        val merged = PushController.mergedInboxVisible
        // Seed/announce baselines for every account in the group. The silent reseed is decided
        // per ACCOUNT, not per arm: one arm covers every watched account, but only the inbox on
        // screen may be swallowed silently (see [shouldResetBaseline]). Everything else diffs —
        // on a reconnect, and for the accounts the user is not looking at, that is what
        // announces the mail that arrived during the gap.
        group.forEach { credentials ->
            val reset = resetsBaseline(credentials.id, userInitiated, currentId, merged)
            // Deliberately per account, so one account's failure does not cost the whole group
            // its connection — but never silently: a seed that fails leaves that account on a
            // stale baseline, and the NEXT pass then announces against it. Without this line
            // that shows up as an unexplained burst (or an unexplained silence) hours later,
            // with nothing in the log tying it to this arm.
            runCatching { FetchAndNotify.run(this, credentials, resetBaselines = reset) }
                .onFailure { Log.w(TAG, "Baseline pass failed for account ${credentials.id}", it) }
        }
    }

    /** The server refused this login's password: every account on it parks until a new one signs in. */
    private fun refuse(group: List<AccountCredentials>) {
        val store = application.container.accountStore
        val refused = group.count { account -> store.setAuthRejected(account.id, true) }
        // One notification for the login, not one per sub-account: the user has a single
        // password to re-enter, and the sub-accounts are shares they never signed into.
        // Only when something actually flipped, so a reconnect storm cannot repost it.
        if (refused > 0) {
            group.firstOrNull()?.let { first ->
                Notifications.notifyAuthRejected(application, first.id, first.username)
            }
        }
    }

    /**
     * Stop asking [loginId]'s server for a push connection it does not offer. No handle goes into
     * [connections], so [isConnected] stays false and [MailFetchWorker] keeps polling its inbox.
     */
    private fun park(loginId: String, gen: Int) {
        parked[loginId] = gen
        if (unparkIfRetired(parked, loginId, gen, generation)) return
        Log.w(TAG, "Push parked for login $loginId: no eventSourceUrl, left to the periodic poll")
        if (allLoginsParked(carriedBy, parked)) {
            Log.i(TAG, "Push stopping: every login is parked, the periodic poll carries delivery")
            stopSelf()
        }
    }

    private fun scheduleReconnect(loginId: String, group: List<AccountCredentials>, gen: Int, heldMillis: Long?) {
        // `onDestroy` drops the connections and cancels the arms without retiring their generation.
        if (instance !== this) return
        val failed = countFailureIfCurrent(failures, loginId, heldMillis, gen, generation) ?: return
        val wait = PushReconnect.reconnectDelayMillis(failed)
        Log.i(TAG, PushReconnect.reconnectScheduledLine(loginId, wait, failed))
        // Before the launch: a `delay` counts on a clock that stops when the phone sleeps.
        stayAwakeFor(loginId, wait)
        scope.launch {
            delay(wait)
            if (gen == generation) {
                Log.i(TAG, "Reconnecting push for login $loginId")
                runCatching { connections.remove(loginId)?.close() }
                // Never user-initiated: a reconnect must announce the gap's mail, not swallow it.
                watch(loginId, group, gen, userInitiated = false)
            }
        }
    }

    private suspend fun onAccountChanged(credentials: AccountCredentials) {
        runCatching {
            // JMAP's StateChange has no per-mailbox granularity → re-sync the whole watched
            // set (cheap per-folder deltas). IMAP IDLE only ever signals the INBOX, so the
            // watched extras stay with MailFetchWorker there.
            FetchAndNotify.run(
                this,
                credentials,
                includeExtras = credentials.protocol != MailProtocol.IMAP,
            )
        }.onFailure { Log.e(TAG, "onAccountChanged failed", it) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        instance = null
        isRunning = false
        connectivity?.stop()
        wake.end()
        resetArmState(connections, carriedBy, parked, failures)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PushService"
        private const val EXTRA_USER_INITIATED = "userInitiated"

        /**
         * Whether the service object exists. Says nothing about whether any connection is open:
         * the reconnect loop keeps the service alive through the failure of every one of them.
         * Only the status line may read it, and only after [isConnected] has already said no —
         * "up but not connected yet" is exactly [PushStatus.Connecting]. Anything deciding
         * whether mail still needs fetching must ask [isConnected] per account instead.
         */
        @Volatile
        var isRunning = false
            private set

        @Volatile
        private var instance: PushService? = null

        /**
         * Whether the connection carrying [accountId] is open right now (status line).
         *
         * Asked with an ACCOUNT id, answered from a map keyed by LOGIN id — the two are the same
         * string only for a standalone account. Resolving the account to its login first is what
         * makes the answer mean the same thing for every account (issue #61); see
         * [isCarriedByOpenConnection] for the rule and its test.
         *
         * "Carried by an open connection" is not the same claim as "instant": what a linked
         * sub-account's open socket buys it is the group catch-up, not its own StateChanges
         * (issue #31). Turning that into a user-facing transport stays [PushController.statusFor]'s
         * job, and it deliberately reports [PushStatus.Periodic] for a linked sub-account.
         */
        fun isConnected(accountId: String): Boolean {
            val service = instance ?: return false
            return isCarriedByOpenConnection(accountId, service.carriedBy, service.connections.keys)
        }

        /** Whether the login carrying [accountId] has no push connection to offer (see [park]). */
        fun isParked(accountId: String): Boolean {
            val service = instance ?: return false
            return isCarriedByParkedLogin(accountId, service.carriedBy, service.parked)
        }

        /** The alarm rang: check the connections of a running service. Never starts one. */
        fun wakeWatches() { instance?.wake?.ring() }

        /** [userInitiated] gates the silent baseline reseed; which accounts get it is
         *  [shouldResetBaseline]'s call, made per account as they are armed. */
        fun start(context: Context, userInitiated: Boolean) {
            val intent = Intent(context, PushService::class.java)
                .putExtra(EXTRA_USER_INITIATED, userInitiated)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, PushService::class.java))
        }
    }
}

/**
 * Is [accountId] carried by one of the [openConnections] right now?
 *
 * The service holds ONE connection per login and fans its changes out to the accounts grouped under
 * that login (issue #31), so [openConnections] holds LOGIN ids while every caller of the status line
 * holds an ACCOUNT id. [carriedBy] is the grouping the service just built (account id → login id);
 * an account missing from it is its own login, which is why looking an account id up directly in the
 * connection map appeared to work — it does, but only for standalone accounts, and never for one
 * grouped under another (issue #61).
 *
 * Pure so the resolution is unit-tested without a service: the whole defect was the one hop that was
 * missing here, and nothing else about it is observable from the outside.
 */
internal fun isCarriedByOpenConnection(
    accountId: String,
    carriedBy: Map<String, String>,
    openConnections: Set<String>,
): Boolean = (carriedBy[accountId] ?: accountId) in openConnections

/** [isCarriedByOpenConnection]'s account-to-login hop, asked of the parked logins. */
internal fun isCarriedByParkedLogin(
    accountId: String,
    carriedBy: Map<String, String>,
    parked: Map<String, Int>,
): Boolean = (carriedBy[accountId] ?: accountId) in parked

/**
 * Whether [gen] is retired by [current]. A retired one takes back the login's entry only while it is
 * still the one [gen] wrote: the current generation may have parked the same login since.
 */
internal fun unparkIfRetired(parked: MutableMap<String, Int>, loginId: String, gen: Int, current: Int): Boolean {
    if (gen == current) return false
    if (parked[loginId] == gen) parked.remove(loginId)
    return true
}

/** Forget everything the previous arm learned, so a re-arm asks every server afresh. */
internal fun <T : Closeable> resetArmState(
    connections: MutableMap<String, T>,
    carriedBy: MutableMap<String, String>,
    parked: MutableMap<String, Int>,
    failures: MutableMap<String, Int>,
) {
    connections.values.forEach { runCatching { it.close() } }
    connections.clear()
    carriedBy.clear()
    parked.clear()
    failures.clear()
}

/** Close [handle] and take it out of [connections], unless the login has a newer one by now. */
internal fun <T : Closeable> retractOwnConnection(connections: MutableMap<String, T>, loginId: String, handle: T) {
    runCatching { handle.close() }
    connections.remove(loginId, handle)
}

/** [loginId]'s failures in a row, this one counted, or null when [gen] is no longer the arm in charge. */
internal fun countFailureIfCurrent(
    failures: MutableMap<String, Int>,
    loginId: String,
    heldMillis: Long?,
    gen: Int,
    current: Int,
): Int? {
    if (gen != current) return null
    return failures.compute(loginId) { _, previous -> PushReconnect.nextFailureCount(previous ?: 0, heldMillis) } ?: 1
}

internal data class Arm(val gen: Int, val userInitiated: Boolean)

/** The arm the returning network starts: never user-initiated, so the gap's mail is announced. */
internal fun networkArm(generation: Int): Arm = Arm(gen = generation + 1, userInitiated = false)

internal fun allLoginsParked(carriedBy: Map<String, String>, parked: Map<String, Int>): Boolean =
    carriedBy.isNotEmpty() && carriedBy.values.all { it in parked }
