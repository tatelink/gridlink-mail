package app.gridlink.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput

/**
 * A right-click (secondary mouse button, or a stylus button) on this element calls [onClick].
 *
 * For the rows whose long-press opens a menu: a mouse user on a tablet or DeX expects the same menu
 * from a right-click, and a long hold with a mouse is not something anyone does. The press is
 * consumed, so a `clickable` OUTSIDE this modifier in the chain does not also treat it as a tap.
 */
fun Modifier.onSecondaryClick(onClick: () -> Unit): Modifier = composed {
    val current by rememberUpdatedState(onClick)
    pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                    event.changes.forEach { it.consume() }
                    current()
                }
            }
        }
    }
}
