package app.gridlink.core.imap

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * What [ImapIdleConnection.requestCycleEnd] found, asked to end the IDLE cycle now instead of at its window.
 * The request blocks until the answer or `doneReadMs`, a bound that does not advance while the processor sleeps:
 * its caller keeps the phone awake, off the main thread, where a refused write would read as a dead link.
 */
enum class CycleEnd {
    /**
     * The server answered the `DONE`: the link is alive, and the watch goes back into IDLE on it. A change announced
     * on the way out may reach `onChanged` only after this answer.
     */
    ANSWERED,

    /** Held, but not waiting in IDLE: a callback runs, a cycle is ending, or its `+` is not read yet. Nothing written. */
    BUSY,

    /** Still connecting, logging in or selecting. Nothing written. */
    OPENING,

    /**
     * The link is gone and `onClosed` follows. Also the answer, at once and with nothing written, of a watch that
     * has ended or that its owner has closed: the request then causes no callback.
     */
    DROPPED,
}

/**
 * One IDLE command, shared by the thread that reads it and one that asks for its end. [claimDone] is the only
 * licence to write its `DONE`: given once, never before the `+`. No lock, so that closing the watch never waits.
 */
internal class IdleCycle {
    private enum class Phase { ASKED, GRANTED, ENDING }

    private val phase = AtomicReference(Phase.ASKED)
    private val finished = CountDownLatch(1)

    @Volatile private var answered = false

    val isGranted: Boolean get() = phase.get() != Phase.ASKED

    /**
     * The `+` was read. When it does not come in time [ImapSession.idle] drops the socket itself: a LOGOUT that a
     * silent link never answers would hold back the owner's `onClosed`.
     */
    fun grant() {
        phase.compareAndSet(Phase.ASKED, Phase.GRANTED)
    }

    fun claimDone(): Boolean = phase.compareAndSet(Phase.GRANTED, Phase.ENDING)

    /** The server completed the command: true when nobody had claimed its `DONE`, which nobody can from here on. */
    fun completeUnasked(): Boolean = phase.getAndSet(Phase.ENDING) != Phase.ENDING

    /** Called by [ImapSession.abort] too, so that a waiting request does not depend on how fast the socket falls. */
    fun finish(answered: Boolean) {
        if (answered) this.answered = true
        finished.countDown()
    }

    /** The bound is this wait: a `soTimeout` set by the asking thread would not reach a read already under way. */
    fun awaitAnswer(millis: Int): Boolean = finished.await(millis.toLong(), TimeUnit.MILLISECONDS) && answered
}
