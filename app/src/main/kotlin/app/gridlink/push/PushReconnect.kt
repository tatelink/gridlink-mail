package app.gridlink.push

import app.gridlink.core.imap.CycleEnd

/** When a lost push connection is dialled again, and what the log says about it. From upstream Sterna. */
object PushReconnect {
    /** How long to wait before a login's next attempt: 5 s, doubling with every failure in a row, 5 min at most. */
    fun reconnectDelayMillis(failures: Int): Long {
        if (failures <= 1) return RECONNECT_BASE_MS
        var wait = RECONNECT_BASE_MS
        repeat(minOf(failures - 1, MAX_DOUBLINGS)) { wait *= 2 }
        return minOf(wait, RECONNECT_CAP_MS)
    }

    /** A connection that had held for 45 s starts the count over. */
    fun nextFailureCount(previous: Int, heldMillis: Long?): Int = when {
        heldMillis != null && heldMillis >= HELD_LONG_ENOUGH_MS -> 1
        previous < 0 -> 1
        previous == Int.MAX_VALUE -> previous
        else -> previous + 1
    }

    fun reconnectScheduledLine(loginId: String, delayMillis: Long, failures: Int): String =
        "Push for login $loginId failed $failures time(s) in a row, " +
            "next attempt in ${delayMillis / MILLIS_PER_SECOND} s"

    private const val MILLIS_PER_SECOND = 1_000L
    private const val RECONNECT_BASE_MS = 5_000L
    private const val RECONNECT_CAP_MS = 300_000L
    private const val MAX_DOUBLINGS = 7
    private const val HELD_LONG_ENOUGH_MS = 45_000L

    fun networkArmLine(gen: Int): String =
        "Push re-armed for every login by the network coming back (generation $gen)"

    internal fun wakeLine(ends: List<CycleEnd>, reconnecting: Int): String {
        fun count(end: CycleEnd) = ends.count { it == end }
        return "Push wake: asked ${ends.size} IMAP watch(es) to end their cycle, " +
            "${count(CycleEnd.ANSWERED)} answered, ${count(CycleEnd.BUSY)} busy, " +
            "${count(CycleEnd.OPENING)} opening, ${count(CycleEnd.DROPPED)} dropped, $reconnecting reconnecting"
    }

    fun reconnectHoldLine(holdMillis: Long): String =
        "Push wake: holding the phone awake ${holdMillis / MILLIS_PER_SECOND} s for a reconnect"
}
