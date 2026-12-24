package app.gridlink.push

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.gridlink.container
import app.gridlink.core.data.account.AccountCredentials
import app.gridlink.core.data.account.AccountDelivery
import app.gridlink.core.data.account.AccountStore
import app.gridlink.core.data.account.MailProtocol
import app.gridlink.core.data.mail.SignInFailure
import app.gridlink.core.data.mail.classifySignInFailure
import java.util.concurrent.TimeUnit

/**
 * Fallback new-mail poll for when live push is down (Codeberg #11). Android 15+ budgets
 * long-running foreground services, and OEM battery managers kill them freely, so a device
 * can silently lose the push connection with nothing to revive it; before this worker
 * existed, new mail then simply never arrived until the app was opened. Every ~30 min it
 * checks each watched account's folders and notifies through the same persisted baselines
 * as [PushService] ([NewMailNotifier]), turning "push is dead" into "mail is up to 30 min
 * late" instead of "mail never comes". A healthy push makes the worker a cheap no-op,
 * except for IMAP accounts' watched non-inbox folders (issue #16), which IDLE cannot see
 * and which are polled here. Periodic WorkManager jobs persist across reboots, so this
 * also covers the boot-until-first-app-open gap.
 *
 * "Healthy" is judged per account, through [shouldPollInbox]: the service existing says nothing
 * about whether any connection is open, so asking it instead would disarm the net exactly when it
 * is needed.
 */
class MailFetchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as Application).container
        val store = container.accountStore
        val watched = store.watchedCredentials()
        // 🔴 A refused credential is skipped entirely, not polled and logged. This worker runs every
        // 30 minutes forever, so an account whose password has changed server-side would otherwise
        // spend the rest of the install failing to log in on a timer — which is what gets a device
        // banned by fail2ban or Stalwart's rate limiter, and it would be this app's own safety net
        // doing it. Cleared by [AccountStore.updatePassword]; see [StoredAccount.authRejected].
        val accounts = watched.filter { store.notificationsEnabled(it.id) && !store.authRejected(it.id) }
        // Coverage matrix (issues #16/#17): a JMAP EventSource that is OPEN FOR THIS ACCOUNT
        // covers its whole watched set; IMAP IDLE only ever watches the INBOX — its watched
        // extras are polled here even while push runs. A UnifiedPush-active account is normally
        // covered by its endpoint, but the endpoint can die silently (distributor's
        // server down, JMAP server failing to POST) with the status still ACTIVE —
        // so it gets the same ≤30-min safety poll as everything else (issue #11);
        // per-folder baselines dedupe against push-driven fetches, cost is one delta.
        val up = container.unifiedPushManager
        up.reconcileDistributorPresence()
        // Moved off Instant: a UnifiedPush teardown that failed in [PushController.apply] (offline at
        // the time) is retried here for EVERY such account — Periodic, On-open, and Manual alike,
        // including accounts this worker never polls — so the server stops waking the phone for them.
        store.allCredentials()
            .filter { store.deliveryFor(it.id) != AccountDelivery.INSTANT }
            .filter { up.isActive(it.id) || up.isPending(it.id) }
            .forEach { c ->
                runCatching { up.teardown(c) }
                    .onFailure { Log.w(TAG, "UnifiedPush teardown failed for ${c.id}", it) }
            }
        for (credentials in accounts) {
            // FAILED registrations retry on this cadence (cooldown inside the manager).
            if (store.deliveryFor(credentials.id) == AccountDelivery.INSTANT) {
                runCatching { up.ensureRegistered(credentials) }
                    .onFailure { Log.w(TAG, "UnifiedPush register check failed for ${credentials.id}", it) }
                runCatching { up.renewIfNeeded(credentials) }
                    .onFailure { Log.w(TAG, "UnifiedPush renew check failed for ${credentials.id}", it) }
            }
            if (up.isActive(credentials.id)) {
                runCatching { FetchAndNotify.run(applicationContext, credentials) }
                    .onFailure {
                        Log.w(TAG, "Safety poll failed for account ${credentials.id}", it)
                        noteAuthOutcome(store, credentials, it)
                    }
                continue
            }
            // A linked sub-account gets no live push of its own (issue #31): Stalwart only
            // delivers StateChanges for the login's member accounts (member_of), never for
            // ACL-shared accounts (access_to) — the kind sub-account discovery surfaces. A
            // live EventSource on the login therefore does NOT cover it: poll it here every
            // cycle like a push-less account (per-folder baselines dedupe this against the
            // catch-up fan-out that runs whenever the login's own push wakes).
            val linked = store.account(credentials.id)?.isLinked == true
            // Asked per ACCOUNT, never "is the service up": the service outlives the failure of
            // every connection it holds — nothing in the retry loop ever stops it, so a
            // process-wide flag reads "push is fine" while nothing is connected, and this
            // account's inbox would never be polled by the one thing meant to rescue it (see
            // [PushService.isConnected], the same account-vs-connection hop as issue #61).
            // False when the service is down or the account is unknown to it, so the default is
            // to poll: a wasted delta costs a request, a wrong skip costs mail.
            val connected = PushService.isConnected(credentials.id)
            val pollInbox = shouldPollInbox(connected, linked)
            val pollExtras = hasExtrasToPoll(
                isImap = credentials.protocol == MailProtocol.IMAP,
                watchedFolders = store.watchedFolders(credentials.id),
            )
            if (!pollInbox && !pollExtras) continue
            runCatching {
                FetchAndNotify.run(applicationContext, credentials, includeInbox = pollInbox)
            }.onFailure {
                Log.w(TAG, "Fallback fetch failed for account ${credentials.id}", it)
                noteAuthOutcome(store, credentials, it)
            }
        }
        return Result.success()
    }

    /**
     * Park the account when the server refused its credential; leave every other failure alone.
     *
     * ⚠️ Only a refusal counts. A timeout, a dead network or a 500 says nothing about the password,
     * and parking on one of those would stop mail for a server that is merely having a bad
     * afternoon — the opposite failure, and a worse one, because nothing on screen would explain it.
     */
    private fun noteAuthOutcome(store: AccountStore, credentials: AccountCredentials, failure: Throwable) {
        if (classifySignInFailure(failure) != SignInFailure.REJECTED) return
        // Only on the FLIP: this worker runs every 30 minutes, and a notification that reposts on
        // that cadence is the thing users turn off, taking the one message that mattered with it.
        if (store.setAuthRejected(credentials.id, true)) {
            Notifications.notifyAuthRejected(applicationContext, credentials.id, credentials.username)
        }
    }

    companion object {
        private const val TAG = "MailFetchWorker"
        private const val WORK_NAME = "mail-fetch-fallback"

        private const val NOW_WORK_NAME = "mail-fetch-now"

        /** Idempotent: keeps the existing schedule if one is already enqueued. */
        fun ensureScheduled(context: Context) {
            val request = PeriodicWorkRequestBuilder<MailFetchWorker>(30, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        /**
         * Run one cycle as soon as the network allows, for a user who explicitly asked — currently
         * the home-screen widget's refresh button.
         *
         * The same worker as the periodic poll, which is the point: it already knows which accounts
         * are watched, which folders IDLE cannot see, and how to diff baselines so a manual refresh
         * does not re-announce mail the user has already been told about.
         *
         * KEEP, not REPLACE: rapid taps then join the run that is already going instead of each
         * cancelling the last, which is the one way a refresh button can end up never finishing.
         * Its own unique name, so an impatient user cannot displace the periodic schedule that is
         * the app's safety net when push is dead.
         */
        fun requestNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<MailFetchWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(NOW_WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}

/**
 * Does the fallback cycle owe this account's INBOX a poll?
 *
 * [pushConnected] is deliberately per-account — "is the connection carrying THIS account open right
 * now" ([PushService.isConnected]) — and not "is the service running". The service is not evidence
 * of a connection: a connection that fails goes into a 5-second retry loop that never gives up and
 * never stops the service. (The service does stop itself in three places — a refused
 * `startForeground`, an Android 15+ FGS timeout, an empty watched set — but all three go through
 * `onDestroy`, which clears the flag. None of them is a connection failure.) So with every socket
 * dead the service still exists, its process-wide flag still reads true, and the inbox of a
 * single-account install goes unpolled forever — the exact case the worker was written for
 * (issue #11). One live connection is not needed for the bug either: none is.
 *
 * A linked sub-account (issue #31) is polled even while its login's connection is open, because the
 * server never puts an ACL-shared account's changes on that socket.
 *
 * **This can only add polls, never remove one.** `isConnected` returns false whenever the service
 * instance is null, and the instance and the process-wide flag are set together in `onCreate` and
 * cleared together in `onDestroy`; so `isConnected(x)` implies the flag, and every account this
 * skips was already skipped before. Whatever else is wrong with the fallback poll, this change
 * cannot be what stops a fetch that used to happen.
 *
 * Pure so the decision is unit-tested without a service or WorkManager. NB what it can prove is
 * narrow: "connected" means we hold a Closeable we believe is open, so a socket that died without
 * telling us still answers true. This is the dead-and-known case, not the dead-and-silent one.
 */
internal fun shouldPollInbox(pushConnected: Boolean, linked: Boolean): Boolean = !pushConnected || linked

/**
 * With the inbox covered, is there anything left worth a cycle? Only IMAP's watched extras: IDLE
 * signals the INBOX alone, so a Sieve-filed message in another folder is invisible to it (issue
 * #16), whereas a JMAP EventSource covers the whole watched set.
 */
internal fun hasExtrasToPoll(isImap: Boolean, watchedFolders: Set<String>): Boolean =
    isImap && watchedFolders.isNotEmpty()
