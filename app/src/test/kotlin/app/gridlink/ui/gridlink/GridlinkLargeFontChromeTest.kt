package app.gridlink.ui.gridlink

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.outlined.Add
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gridlink.ui.theme.GridlinkMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * GitHub #46: verifies that bottom pill labels and the 64dp circular accent button keep a physical
 * 8dp shrink floor even at 2.0x system font scale and clamp safely when `fontScale < 1f`.
 */
@RunWith(RobolectricTestRunner::class)
class GridlinkLargeFontChromeTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun pillLabelMinSp_keepsPhysical8dpAtDoubleFontScale_andClampsAtHalfScale() {
        var minAtNormal = 0f
        var minAtDouble = 0f
        var minAtHalf = 0f
        val maxSize = 11.sp

        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(density = 2f, fontScale = 1f)) {
                minAtNormal = gridlinkPillLabelMinSp(maxSize).value
            }
            CompositionLocalProvider(LocalDensity provides Density(density = 2f, fontScale = 2f)) {
                minAtDouble = gridlinkPillLabelMinSp(maxSize).value
            }
            CompositionLocalProvider(LocalDensity provides Density(density = 2f, fontScale = 0.5f)) {
                minAtHalf = gridlinkPillLabelMinSp(maxSize).value
            }
        }

        assertEquals(8f, minAtNormal, 0.01f)
        // At 2.0x fontScale, 4.sp * 2.0 = 8dp physical floor instead of inflating to 16dp.
        assertEquals(4f, minAtDouble, 0.01f)
        // At 0.5x fontScale, 8.dp.toSp() is 16.sp, which is clamped to maxSize (11.sp).
        assertEquals(11f, minAtHalf, 0.01f)
        assertTrue(minAtHalf <= maxSize.value)
    }

    @Test
    fun navPillAndCircularAccentButtons_renderLongItalianLabelsAtDoubleFontScale() {
        rule.setContent {
            GridlinkApp(initialModeOverride = GridlinkMode.NIGHT) {
                CompositionLocalProvider(LocalDensity provides Density(density = 2.5f, fontScale = 2.0f)) {
                    Column {
                        GridlinkNavPill(
                            selected = GridlinkDestination.INBOX,
                            onSelect = {},
                            modifier = Modifier.width(240.dp),
                        )
                        GridlinkDetailAccentButton(
                            icon = Icons.AutoMirrored.Outlined.Reply,
                            label = "Rispondi",
                            onClick = {},
                        )
                        GridlinkDetailAccentButton(
                            icon = Icons.Outlined.Add,
                            label = "Nuovo",
                            onClick = {},
                        )
                    }
                }
            }
        }

        rule.onNodeWithText("Rispondi").assertIsDisplayed()
        rule.onNodeWithText("Nuovo").assertIsDisplayed()
        rule.onNodeWithText("Calendar").assertIsDisplayed()
    }
}
