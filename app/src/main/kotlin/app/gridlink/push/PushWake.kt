package app.gridlink.push

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import app.gridlink.net.hasUsableNetwork
import kotlinx.coroutines.CoroutineScope
import java.io.Closeable

/**
 * Where the alarm of [WakeTick] lands. It reaches the service only if one is running, and never brings one up:
 * every intent the service receives closes and reopens all its connections.
 */
class PushWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        PushService.wakeWatches()
    }
}

/** [context] is a service being constructed, with no base context yet: nothing here may read it before use. */
internal fun wakeTickOn(
    context: Context,
    scope: CoroutineScope,
    generationNow: () -> Int,
    connections: () -> Map<String, Closeable>,
    isParked: (String) -> Boolean,
    log: (String) -> Unit,
): WakeTick {
    val alarm = PushWakeAlarm(context)
    val awake = PushWakeLock(context)
    return WakeTick(
        scope,
        generationNow = generationNow,
        setAlarm = alarm::set,
        cancelAlarm = alarm::cancel,
        stayAwake = awake::acquire,
        letSleep = awake::release,
        networkUp = { hasUsableNetwork(context) },
        connections = connections,
        isParked = isParked,
        log = log,
    )
}

private const val LONGEST_WAIT_HELD_MILLIS = 20_000L
private const val REDIAL_MILLIS = 30_000L

/**
 * How long to keep the phone awake for a reconnect due in [waitMillis], the wait and the redial after it; null to
 * leave it alone. Past the first attempts it may sleep, or a server down all night would keep it up all night.
 * [ReconnectHolds] still decides whether the connection may have it.
 */
internal fun reconnectHoldMillis(waitMillis: Long): Long? =
    if (waitMillis <= LONGEST_WAIT_HELD_MILLIS) waitMillis + REDIAL_MILLIS else null

private const val MAX_HOLDS_PER_WINDOW = 3
private const val HOLDS_WINDOW_MILLIS = 10 * 60_000L

/**
 * Keeps the phone awake for a reconnect, a few times per connection over any [HOLDS_WINDOW_MILLIS]: a link that
 * lives long enough to reset the backoff, then drops, over and over, never reaches the waits that let it sleep.
 * [clock] must count the time asleep, or the window would last as long as the phone sleeps.
 */
internal class ReconnectHolds(
    private val clock: () -> Long,
    private val acquire: (Long) -> Unit,
    private val log: (String) -> Unit,
) {
    private val takes = HashMap<String, List<Long>>()

    /** To be called before the wait is launched: a `delay` counts on a clock that stops with the processor. */
    fun hold(connection: String, waitMillis: Long) {
        val hold = reconnectHoldMillis(waitMillis) ?: return
        if (!granted(connection)) return
        acquire(hold)
        log(PushReconnect.reconnectHoldLine(hold))
    }

    /** Forgets the expired takes of every connection, not only this one's: some never come back. */
    private fun granted(connection: String): Boolean = synchronized(takes) {
        val now = clock()
        takes.entries.forEach { entry -> entry.setValue(entry.value.filter { now - it < HOLDS_WINDOW_MILLIS }) }
        takes.values.removeAll { it.isEmpty() }
        val recent = takes[connection].orEmpty()
        (recent.size < MAX_HOLDS_PER_WINDOW).also { if (it) takes[connection] = recent + now }
    }
}

/** Given the connection and the wait before its reconnect. [context] is the service [wakeTickOn] gets, not yet built. */
internal fun reconnectHoldOn(context: Context, clock: () -> Long, log: (String) -> Unit): (String, Long) -> Unit {
    val awake = PushReconnectLock(context)
    return ReconnectHolds(clock, awake::acquire, log)::hold
}

private const val WAKE_INTERVAL_MILLIS = 10 * 60_000L

/** Rings once. The intent is the same every time, so setting it again replaces the one pending. */
private class PushWakeAlarm(private val context: Context) {
    private val alarms by lazy { context.getSystemService(AlarmManager::class.java) }

    fun set() {
        alarms.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + WAKE_INTERVAL_MILLIS,
            landing(),
        )
    }

    fun cancel() {
        alarms.cancel(landing())
    }

    private fun landing(): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, PushWakeReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

private const val WAKE_LOCK_MILLIS = 60_000L

/** Always taken with its timeout, which is what ends it when the ring leaves a watch to redial. */
private class PushWakeLock(private val context: Context) {
    private val held by lazy {
        context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gridlink:push-wake")
            .apply { setReferenceCounted(false) }
    }

    fun acquire() {
        held.acquire(WAKE_LOCK_MILLIS)
    }

    fun release() {
        held.release()
    }
}

/** Nobody releases it: each take ends at its own timeout. */
private class PushReconnectLock(private val context: Context) {
    // Counted: uncounted, a new take replaces the timeout of the one under way, and a short one cuts a longer one.
    private val takes by lazy {
        context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gridlink:push-reconnect")
            .apply { setReferenceCounted(true) }
    }

    fun acquire(millis: Long) {
        takes.acquire(millis)
    }
}
