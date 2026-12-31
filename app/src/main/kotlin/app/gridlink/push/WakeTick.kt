package app.gridlink.push

import app.gridlink.core.data.account.AccountCredentials
import app.gridlink.core.data.account.MailProtocol
import app.gridlink.core.imap.CycleEnd
import app.gridlink.core.imap.ImapIdleConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.Closeable

/** The request that ends [handle]'s IDLE cycle, null for a connection that is not an IMAP watch. */
internal fun cycleEndOf(handle: Closeable): (() -> CycleEnd)? =
    (handle as? ImapIdleConnection)?.let { it::requestCycleEnd }

/** The logins, as `connections` keys them, that carry at least one IMAP account of [accounts]. */
internal fun imapLogins(accounts: List<AccountCredentials>, loginOf: (String) -> String?): Set<String> =
    accounts.filter { it.protocol == MailProtocol.IMAP }.mapTo(HashSet()) { loginOf(it.id) ?: it.id }

/**
 * The alarm that wakes the phone for the IMAP watches, and what one ring of it does: ask every watch held to end
 * its IDLE cycle, so that a dead link is found while the processor is awake to redial it. It opens and closes
 * nothing itself: a watch that drops follows its own `onClosed`.
 *
 * The alarm is set and cancelled under one lock, with the reason for it: a ring under way cannot bring back an
 * alarm that [arm] or [end] has just withdrawn, nor a retired arm undo the current one's decision.
 */
@Suppress("LongParameterList") // The phone, one function per thing asked of it, so a test can script it.
internal class WakeTick(
    private val scope: CoroutineScope,
    private val generationNow: () -> Int,
    private val setAlarm: () -> Unit,
    private val cancelAlarm: () -> Unit,
    private val stayAwake: () -> Unit,
    private val letSleep: () -> Unit,
    private val networkUp: () -> Boolean,
    private val connections: () -> Map<String, Closeable>,
    private val isParked: (String) -> Boolean,
    private val log: (String) -> Unit,
    private val endOf: (Closeable) -> (() -> CycleEnd)? = ::cycleEndOf,
) {
    private val lock = Any()

    /** Kept from one arm to the next one's decision: a login being armed again counts as reconnecting meanwhile. */
    private var logins: Set<String> = emptySet()

    /** Apart from the generation, which `onDestroy` does not move while an arm may still be in flight. */
    private var ended = false

    /** [imapLogins] are the logins generation [gen] watches over IMAP; none withdraws the alarm. */
    fun arm(gen: Int, imapLogins: Set<String>) {
        synchronized(lock) {
            if (ended || gen != generationNow()) return
            logins = imapLogins
            if (imapLogins.isEmpty()) cancelAlarm() else setAlarm()
        }
    }

    fun end() {
        synchronized(lock) {
            ended = true
            logins = emptySet()
            cancelAlarm()
        }
    }

    /** The system keeps the phone awake only until the receiver returns, so ours is taken before that. */
    fun ring() {
        stayAwake()
        scope.launch { askEveryWatch() }
    }

    private suspend fun askEveryWatch() {
        val watched = synchronized(lock) {
            if (logins.isNotEmpty()) setAlarm()
            logins
        }
        val online = networkUp()
        // One copy for both readings: read apart, a login dropping in between would show in neither. And not
        // `toMap`, which throws when a concurrent map of one entry empties under it.
        val held = HashMap(connections())
        val asks = held.values.mapNotNull(endOf)
        val reconnecting = watched.count { it !in held && !isParked(it) }
        val ends = coroutineScope {
            asks.map { ask -> async { runCatching { ask() }.getOrDefault(CycleEnd.DROPPED) } }.awaitAll()
        }
        log(PushReconnect.wakeLine(ends, reconnecting))
        // Without a network nothing can be redialled, and its return arms everything again. Not before the
        // requests, whose bound stops with the processor.
        if (!online || (reconnecting == 0 && ends.all { it == CycleEnd.ANSWERED })) letSleep()
    }
}
