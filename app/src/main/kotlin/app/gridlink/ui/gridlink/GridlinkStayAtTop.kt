package app.gridlink.ui.gridlink

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember

/**
 * Keeps a mail list that is resting at its top AT its top when [rows] changes.
 *
 * A lazy list holds on to the item it was showing first, by key. Here that item is a section
 * heading, so the first mail of the day put TODAY and itself ABOVE the EARLIER heading and out of
 * sight: the count went up and the list looked unchanged (support 12-29-2026, "opens on the old
 * position"). A list the user has scrolled is left exactly where it is.
 *
 * [rows] is compared by identity, so hand over the lists as held and not a copy made on the way in.
 */
@Composable
internal fun GridlinkStayAtTop(state: LazyListState, rows: Any?) {
    val shown = remember(state) { arrayOf(rows) }
    // After composition and before the layout that would do the holding on.
    SideEffect {
        if (shown[0] !== rows) {
            shown[0] = rows
            val resting = state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0
            if (resting && !state.isScrollInProgress) state.requestScrollToItem(0)
        }
    }
}
