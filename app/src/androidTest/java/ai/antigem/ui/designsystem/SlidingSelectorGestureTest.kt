package ai.antigem.ui.designsystem

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SlidingSelectorGestureTest {
    @get:Rule val compose = createComposeRule()

    @Test fun heldFingerTracksBothDirectionsAndNextGestureCanReverse() {
        val selected = mutableStateOf("left")
        var preview: String? = null
        val releases = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                DsSlidingSelector(
                    options = listOf("left", "middle", "right").map { DsSegmentOption(it, it) },
                    selected = selected.value,
                    onSelect = { releases.add(it); selected.value = it },
                    onPreviewChange = { preview = it },
                    modifier = Modifier.fillMaxWidth().testTag("selector"),
                    equalWidth = true,
                )
            }
        }
        val selector = compose.onNodeWithTag("selector")
        selector.performTouchInput {
            down(Offset(width / 6f, height / 2f))
            moveTo(Offset(width * 5f / 6f, height / 2f))
        }
        compose.runOnIdle {
            assertEquals("right", preview)
            assertEquals(emptyList<String>(), releases)
        }
        selector.performTouchInput { moveTo(Offset(width / 6f, height / 2f)) }
        compose.runOnIdle { assertEquals("left", preview) }
        selector.performTouchInput {
            moveTo(Offset(width * 5f / 6f, height / 2f))
            up()
        }
        compose.runOnIdle { assertEquals(listOf("right"), releases) }
        selector.performTouchInput {
            down(Offset(width * 5f / 6f, height / 2f))
            moveTo(Offset(width / 6f, height / 2f))
            up()
        }
        compose.runOnIdle { assertEquals(listOf("right", "left"), releases) }
    }
}
