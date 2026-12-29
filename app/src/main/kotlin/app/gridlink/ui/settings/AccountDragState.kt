package app.gridlink.ui.settings

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.DragIndicator
import androidx.compose.material.icons.outlined.ManageAccounts
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VerticalAlignBottom
import androidx.compose.material.icons.outlined.VerticalAlignTop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.gridlink.R
import app.gridlink.core.data.account.AccountMove
import app.gridlink.core.data.account.canMove
import app.gridlink.ui.gridlink.GridlinkCenterSheet
import app.gridlink.ui.gridlink.GridlinkSheetAction
import app.gridlink.ui.gridlink.GridlinkSheetDivider
import app.gridlink.ui.gridlink.GridlinkSheetFooterSpace
import app.gridlink.ui.gridlink.GridlinkSheetHeading
import app.gridlink.ui.theme.GridlinkDimens
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext

/**
 * Drag-to-reorder for Settings > Accounts (2.1.15): hold an account's grip and drag it, the others
 * slide out of its way, and letting go saves the order. There is no Save button.
 *
 * ## How the row follows the finger
 * While a drag is on, [working] is the order the list draws, and it is rewritten every time the
 * held row's middle crosses into a neighbour. The held row is drawn at where the finger has taken
 * it ([translationOf]), measured from its CURRENT slot in the layout, so the swap that moves its
 * slot never makes it jump. The neighbours' slide is the list's own placement animation.
 *
 * ⚠️ A swap waits for the layout to catch up with the previous one (the index check in [swap]).
 * Two pointer events can arrive inside one frame, and judging the second against the old layout
 * swaps the row straight back.
 *
 * On release [onDrop] gets the whole order; [working] is kept until the stored list reports the
 * same thing (see [shownChanged]), so the row does not flash back to its old place for the frame
 * the store's flow takes to arrive.
 */
@Stable
internal class AccountDragState(
    private val listState: LazyListState,
    /** The LazyColumn index of the first account row (a section can sit above the accounts). */
    private val firstIndex: () -> Int,
    private val onDrop: (List<String>) -> Unit,
) {
    var working by mutableStateOf<List<String>?>(null)
        private set
    var draggingId by mutableStateOf<String?>(null)
        private set
    private var startOffset = 0
    private var distance by mutableFloatStateOf(0f)

    /** The order to draw: the drag's, or the stored one. */
    fun order(shown: List<String>): List<String> = working ?: shown

    fun start(id: String, shown: List<String>) {
        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } ?: return
        working = order(shown)
        startOffset = item.offset
        distance = 0f
        draggingId = id
    }

    fun dragBy(dy: Float) {
        if (draggingId == null) return
        distance += dy
        swap()
    }

    fun end() {
        val dropped = working.takeIf { draggingId != null }
        draggingId = null
        distance = 0f
        if (dropped != null) onDrop(dropped)
    }

    /** The stored order changed; once nothing is held, it is the order to draw again. */
    fun shownChanged() {
        if (draggingId == null) working = null
    }

    /** How far the held row is drawn from its slot, in px; zero for every other row. */
    fun translationOf(id: String): Float {
        if (id != draggingId) return 0f
        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } ?: return 0f
        return startOffset + distance - item.offset
    }

    private fun swap() {
        val id = draggingId
        val order = working
        val info = listState.layoutInfo.visibleItemsInfo
        val held = info.firstOrNull { it.key == id }
        if (id == null || order == null || held == null) return
        val from = order.indexOf(id)
        val middle = startOffset + distance + held.size / 2f
        val target = info.firstOrNull {
            it.key != id && it.key in order && middle > it.offset && middle < it.offset + it.size
        }
        if (target == null || held.index != firstIndex() + from) return
        val to = order.indexOf(target.key)
        // The list keeps its first visible row by KEY, so moving that row would scroll the whole
        // list along with it. Pin the position by index for this one change instead.
        val first = listState.firstVisibleItemIndex
        if (held.index == first || target.index == first) {
            listState.requestScrollToItem(first, listState.firstVisibleItemScrollOffset)
        }
        working = order.toMutableList().apply { add(to, removeAt(from)) }
    }

    /**
     * While a row is held near the top or bottom edge, scroll the list under it, faster the closer
     * it gets. Fifteen accounts do not fit a phone screen, and a drag that can only reach the rows
     * already in view cannot put the last account first.
     */
    suspend fun autoScroll(edgePx: Float, maxStepPx: Float) {
        while (coroutineContext.isActive && draggingId != null) {
            val info = listState.layoutInfo
            val held = info.visibleItemsInfo.firstOrNull { it.key == draggingId }
            if (held != null) {
                val top = startOffset + distance
                val bottom = top + held.size
                val step = when {
                    top < info.viewportStartOffset + edgePx ->
                        -maxStepPx * ((info.viewportStartOffset + edgePx - top) / edgePx).coerceAtMost(1f)
                    bottom > info.viewportEndOffset - edgePx ->
                        maxStepPx * ((bottom - (info.viewportEndOffset - edgePx)) / edgePx).coerceAtMost(1f)
                    else -> 0f
                }
                if (step != 0f && listState.scrollBy(step) != 0f) swap()
            }
            withFrameNanos { }
        }
    }
}

/** The held row lifts a little (scale and shadow on a raised surface) and follows the finger. */
@Composable
internal fun Modifier.accountLift(lifted: Boolean, motion: Boolean, translation: () -> Float): Modifier {
    val fraction by animateFloatAsState(
        targetValue = if (lifted) 1f else 0f,
        animationSpec = if (motion) tween(LIFT_MS) else snap(),
        label = "accountLift",
    )
    val raised = MaterialTheme.colorScheme.surfaceContainerHigh
    return this
        .zIndex(if (lifted) 1f else 0f)
        .graphicsLayer {
            translationY = translation()
            val scale = 1f + (LIFT_SCALE - 1f) * fraction
            scaleX = scale
            scaleY = scale
            shadowElevation = GridlinkDimens.dragElevation.toPx() * fraction
        }
        .background(if (fraction > 0f) raised else Color.Transparent)
}

/**
 * The ⋮⋮ grip at the far right of an account row.
 *
 * Takes the press the moment it lands and consumes it, so holding the grip lifts the row at once
 * and neither the row's tap nor its long-press menu fires underneath (both skip a consumed press),
 * and the list does not scroll under the drag.
 */
@Composable
internal fun AccountGrip(onStart: () -> Unit, onDrag: (Float) -> Unit, onEnd: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val start by rememberUpdatedState(onStart)
    val drag by rememberUpdatedState(onDrag)
    val end by rememberUpdatedState(onEnd)
    Box(
        modifier = Modifier
            .size(GRIP_TOUCH)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    start()
                    try {
                        var held = true
                        while (held) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                            held = change?.pressed == true
                            val dy = change?.positionChange()?.y ?: 0f
                            change?.consume()
                            if (held && dy != 0f) drag(dy)
                        }
                    } finally {
                        end()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Outlined.DragIndicator,
            contentDescription = stringResource(R.string.settings_account_reorder),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * The long-press / right-click menu of one account row: the moves that row can make, then its
 * settings. A move that cannot happen from where the row sits (Move up on the top row) is shown
 * but inert, so the menu has the same shape on every row. With a single account there is nothing
 * to move and only the settings line is offered.
 */
@Composable
internal fun AccountActionsSheet(
    label: String,
    id: String,
    shownIds: List<String>,
    onMove: (AccountMove) -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    GridlinkCenterSheet(onDismiss = onDismiss) {
        GridlinkSheetHeading(title = label, icon = Icons.Outlined.ManageAccounts)
        GridlinkSheetDivider()
        if (shownIds.size > 1) {
            AccountMove.entries.forEach { move ->
                GridlinkSheetAction(
                    label = stringResource(move.label()),
                    icon = move.icon(),
                    onClick = if (shownIds.canMove(id, move)) ({ onMove(move) }) else null,
                )
            }
        }
        GridlinkSheetAction(
            label = stringResource(R.string.settings_account_open_settings),
            icon = Icons.Outlined.Settings,
            onClick = onOpenSettings,
        )
        GridlinkSheetFooterSpace()
    }
}

private fun AccountMove.label(): Int = when (this) {
    AccountMove.UP -> R.string.settings_account_move_up
    AccountMove.DOWN -> R.string.settings_account_move_down
    AccountMove.TOP -> R.string.settings_account_move_top
    AccountMove.BOTTOM -> R.string.settings_account_move_bottom
}

private fun AccountMove.icon() = when (this) {
    AccountMove.UP -> Icons.Outlined.ArrowUpward
    AccountMove.DOWN -> Icons.Outlined.ArrowDownward
    AccountMove.TOP -> Icons.Outlined.VerticalAlignTop
    AccountMove.BOTTOM -> Icons.Outlined.VerticalAlignBottom
}

/** "Lifts slightly", from the approved mockup. */
private const val LIFT_SCALE = 1.03f
private const val LIFT_MS = 150
private val GRIP_TOUCH = 48.dp

/** How close to the list's edge a held row starts scrolling it, and the fastest step per frame. */
internal val AUTO_SCROLL_EDGE = 56.dp
internal val AUTO_SCROLL_STEP = 12.dp

/** The neighbours' slide while a row is dragged, under DESIGN.md's 250 ms cap. */
internal const val ACCOUNT_SLIDE_MS = 200
