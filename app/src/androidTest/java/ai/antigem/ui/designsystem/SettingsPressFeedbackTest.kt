package ai.antigem.ui.designsystem

import ai.antigem.theme.LocalReducedMotion
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SettingsPressFeedbackTest {
    @get:Rule val compose = createComposeRule()

    // Sample empty space, not a glyph or a trailing action.
    private fun SemanticsNodeInteraction.tint(): Float {
        val pixels = captureToImage().toPixelMap()
        return pixels[pixels.width / 2, pixels.height / 4].red
    }

    @Test fun scrollableRowHighlightsBeforeReleaseAndDoesNotStealChildPress() {
        var rows = 0
        var children = 0
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(onSurface = Color.Black)) {
                Column(Modifier.background(Color.White).verticalScroll(rememberScrollState())) {
                    DsSettingsRow(
                        title = "Info",
                        modifier = Modifier.testTag("row"),
                        onClick = { rows++ },
                        trailing = {
                            Box(Modifier.size(40.dp).testTag("child").clickable { children++ })
                        },
                    )
                }
            }
        }
        val row = compose.onNodeWithTag("row")
        val original = row.tint()
        row.performTouchInput { down(center) }
        assertTrue(row.tint() < original)
        row.performTouchInput { up() }
        compose.waitForIdle()
        assertEquals(original, row.tint(), 0.005f)
        assertEquals(1, rows)

        val child = compose.onNodeWithTag("child", useUnmergedTree = true)
        child.performTouchInput { down(center) }
        assertEquals(original, row.tint(), 0.005f)
        child.performTouchInput { up() }
        compose.runOnIdle {
            assertEquals(1, children)
            assertEquals(1, rows)
        }
    }

    @Test fun reducedMotionKeepsHighlightButCancelsItOnDrag() {
        compose.setContent {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                MaterialTheme(colorScheme = lightColorScheme(onSurface = Color.Black)) {
                    DsSettingsRow(
                        title = "Info",
                        modifier = Modifier.background(Color.White).testTag("row"),
                        onClick = {},
                    )
                }
            }
        }
        val row = compose.onNodeWithTag("row")
        val original = row.tint()
        row.performTouchInput { down(center) }
        assertTrue(row.tint() < original)
        row.performTouchInput { moveTo(Offset(center.x, -height.toFloat())) }
        assertEquals(original, row.tint(), 0.005f)
        row.performTouchInput { up() }
    }

    @Test fun plainActionDimsAndDisabledRowStaysStill() {
        var clicks = 0
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(onSurface = Color.Black)) {
                Column(Modifier.background(Color.White)) {
                    Box(
                        Modifier.size(48.dp).testTag("action").dsOpacityPressFeedback()
                            .background(Color.Black).clickable(
                                interactionSource = null, indication = null, onClick = { clicks++ },
                            ),
                    )
                    DsSettingsRow(
                        title = "Info", modifier = Modifier.testTag("disabled"),
                        enabled = false, onClick = { clicks++ },
                    )
                }
            }
        }
        val action = compose.onNodeWithTag("action")
        val original = action.tint()
        action.performTouchInput { down(center) }
        assertTrue(action.tint() > original)
        action.performTouchInput { up() }
        compose.waitForIdle()
        assertEquals(original, action.tint(), 0.005f)
        val disabled = compose.onNodeWithTag("disabled")
        val resting = disabled.tint()
        disabled.performTouchInput { down(center) }
        assertEquals(resting, disabled.tint(), 0.005f)
        disabled.performTouchInput { up() }
        compose.runOnIdle { assertEquals(1, clicks) }
    }
}
