package app.gridlink.ui.gridlink

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import app.gridlink.ui.theme.GridlinkDimens
import app.gridlink.ui.theme.GridlinkTheme

/** The knob: the size of the switch's, so the two controls read as one family. */
private val SLIDER_KNOB = 22.dp

/** The track: a line, not a bar. */
private val SLIDER_TRACK = 4.dp

/**
 * The app's own slider rather than Material's: a thin rounded track and a round accent knob, the
 * shapes the rest of Gridlink uses. The stock one is a thick bar with a tall stick for a handle and
 * a row of step dots.
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun GridlinkSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    modifier: Modifier = Modifier,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val colors = GridlinkTheme.colors
    Slider(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        onValueChangeFinished = onValueChangeFinished,
        valueRange = valueRange,
        steps = steps,
        thumb = {
            Box(
                Modifier
                    .size(SLIDER_KNOB)
                    .background(colors.accent, CircleShape)
                    .border(GridlinkDimens.hairline, colors.surfaceBorder, CircleShape),
            )
        },
        track = { state ->
            val fraction = (state.value - state.valueRange.start) /
                (state.valueRange.endInclusive - state.valueRange.start)
            Canvas(Modifier.fillMaxWidth().height(SLIDER_TRACK)) {
                val radius = CornerRadius(size.height / 2)
                drawRoundRect(color = colors.surfaceBorder, cornerRadius = radius)
                drawRoundRect(
                    color = colors.accent,
                    size = Size(size.width * fraction.coerceIn(0f, 1f), size.height),
                    cornerRadius = radius,
                )
            }
        },
    )
}
