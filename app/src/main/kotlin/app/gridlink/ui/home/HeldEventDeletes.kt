package app.gridlink.ui.home

import app.gridlink.core.data.calendar.Attendee
import app.gridlink.core.data.calendar.CalendarOccurrence
import app.gridlink.ui.gridlink.GRIDLINK_UNDO_WINDOW_MS
import app.gridlink.ui.gridlink.GridlinkUndoEventDelete
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate

/** One calendar delete: the file at [href], or only the occurrence of it that falls on [day]. */
data class HeldEventDelete(
    val accountId: String,
    val href: String,
    val day: LocalDate?,
    /** Who has to be told, when the event is ours and has guests. Empty tells nobody. */
    val guests: List<Attendee> = emptyList(),
) {

    /** Whether [occurrence], read from [account]'s calendar, is something this delete takes away. */
    fun covers(account: String?, occurrence: CalendarOccurrence): Boolean =
        account == accountId && occurrence.editHref == href && (day == null || occurrence.recurrenceDay == day)
}

/**
 * Calendar deletes that are off the screen but not yet off the server.
 *
 * A calendar has no Trash, so a delete that went out at once could not be taken back: the server
 * would be asked to create a new event that only looks like the old one, without its invitees'
 * answers or its files. So the delete is what waits. [hidden] takes the event off the grid straight
 * away, [offer] is the undo bar, and the server hears about it from [commit].
 *
 * An event comes back by itself if the server refuses. One delete is held at a time; a second sends
 * the first on its way.
 */
class HeldEventDeletes(
    private val scope: CoroutineScope,
    /** Do the delete, returning why it could not be done, or null when it was. */
    private val send: suspend (HeldEventDelete) -> String?,
    private val onRefused: suspend (String) -> Unit,
) {
    private val _hidden = MutableStateFlow<List<HeldEventDelete>>(emptyList())
    private val _offer = MutableStateFlow<GridlinkUndoEventDelete?>(null)
    private var held: HeldEventDelete? = null
    private var nonce = 0

    /** What to leave off the calendar: the held delete, and any on their way to the server. */
    val hidden: StateFlow<List<HeldEventDelete>> = _hidden

    val offer: StateFlow<GridlinkUndoEventDelete?> = _offer

    fun hold(delete: HeldEventDelete) {
        commit()
        val mine = synchronized(this) {
            nonce += 1
            held = delete
            _hidden.update { it + delete }
            _offer.value = GridlinkUndoEventDelete(nonce)
            nonce
        }
        // The bar says when its time is up. This is for a bar that never got to: covered by a send's,
        // or gone with the screen. Later than the bar, so it never cuts an offer short.
        scope.launch {
            delay(GRIDLINK_UNDO_WINDOW_MS + BAR_GRACE_MS)
            if (synchronized(this@HeldEventDeletes) { nonce == mine }) commit()
        }
    }

    fun undo() {
        val back = take() ?: return
        _hidden.update { it - back }
    }

    fun commit() {
        val going = take() ?: return
        scope.launch {
            val refused = try {
                send(going)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            if (refused == null) {
                // The cache has dropped the event, but the calendar hears that a moment later.
                delay(CACHE_SETTLE_MS)
            }
            _hidden.update { it - going }
            if (refused != null) onRefused(refused)
        }
    }

    /** The held delete, which is then nobody else's: undo and commit cannot both have it. */
    private fun take(): HeldEventDelete? = synchronized(this) {
        held.also {
            held = null
            _offer.value = null
        }
    }

    private companion object {
        const val BAR_GRACE_MS = 3_000L
        const val CACHE_SETTLE_MS = 2_000L
    }
}
