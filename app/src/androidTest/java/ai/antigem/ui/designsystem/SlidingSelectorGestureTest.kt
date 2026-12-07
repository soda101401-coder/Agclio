package ai.antigem.ui.designsystem

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    @Test fun selectedPillClaimsHorizontalDragWhileParentIsScrolling() {
        val selected = mutableStateOf("left")
        val scroll = ScrollState(0)
        var touchSlop = 0f
        var preview: String? = null
        val releases = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                touchSlop = LocalViewConfiguration.current.touchSlop
                // Simulate the competing scroll gesture that starts immediately on down.
                LaunchedEffect(scroll) { scroll.scroll { awaitCancellation() } }
                Column(Modifier.height(120.dp).verticalScroll(scroll)) {
                    DsSlidingSelector(
                        options = listOf("left", "middle", "right").map { DsSegmentOption(it, it) },
                        selected = selected.value,
                        onSelect = { releases.add(it); selected.value = it },
                        onPreviewChange = { preview = it },
                        modifier = Modifier.fillMaxWidth().testTag("nestedSelector"),
                        equalWidth = true,
                    )
                    Spacer(Modifier.height(300.dp))
                }
            }
        }
        compose.runOnIdle { assertTrue(scroll.isScrollInProgress) }
        val selector = compose.onNodeWithTag("nestedSelector")
        selector.performTouchInput {
            val start = Offset(width / 6f, height / 2f)
            down(start)
            moveTo(start + Offset(touchSlop * 0.75f, touchSlop * 0.25f))
        }
        compose.runOnIdle {
            assertEquals("left", preview)
            assertEquals(emptyList<String>(), releases)
        }
        selector.performTouchInput { moveTo(Offset(width * 5f / 6f, height / 2f + touchSlop * 2f)) }
        compose.runOnIdle { assertEquals("right", preview) }
        selector.performTouchInput { moveTo(Offset(width / 6f, height / 2f)) }
        compose.runOnIdle { assertEquals("left", preview) }
        selector.performTouchInput {
            moveTo(Offset(width * 5f / 6f, height / 2f))
            up()
        }
        compose.runOnIdle {
            assertEquals(listOf("right"), releases)
            assertEquals(0, scroll.value)
        }
    }

    @Test fun verticalDragOnPillScrollsParentAndTapStillSelects() {
        val selected = mutableStateOf("left")
        val scroll = ScrollState(0)
        var touchSlop = 0f
        val releases = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                touchSlop = LocalViewConfiguration.current.touchSlop
                Column(Modifier.height(120.dp).verticalScroll(scroll)) {
                    DsSlidingSelector(
                        options = listOf("left", "middle", "right").map { DsSegmentOption(it, it) },
                        selected = selected.value,
                        onSelect = { releases.add(it); selected.value = it },
                        modifier = Modifier.fillMaxWidth().testTag("nestedSelector"),
                        equalWidth = true,
                    )
                    Spacer(Modifier.height(300.dp))
                }
            }
        }
        val selector = compose.onNodeWithTag("nestedSelector")
        selector.performTouchInput {
            down(Offset(width * 5f / 6f, height / 2f))
            up()
        }
        compose.runOnIdle { assertEquals(listOf("right"), releases) }
        selector.performTouchInput {
            val start = Offset(width * 5f / 6f, height / 2f)
            down(start)
            moveTo(start - Offset(0f, touchSlop * 3f))
            up()
        }
        compose.runOnIdle {
            assertTrue(scroll.value > 0)
            assertEquals(listOf("right"), releases)
        }
    }

}
