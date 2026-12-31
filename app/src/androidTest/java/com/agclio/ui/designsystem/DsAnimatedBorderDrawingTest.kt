package com.agclio.ui.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DsAnimatedBorderDrawingTest {
    @get:Rule val compose = createComposeRule()

    @Test fun updatedOutlineIsDrawnWithoutRecomposingFieldContent() {
        val width = mutableStateOf(1.dp)
        val color = mutableStateOf(Color.Red)
        val compositions = AtomicInteger()
        compose.setContent {
            SideEffect { compositions.incrementAndGet() }
            Box(
                Modifier.size(96.dp).background(Color.Black)
                    .dsBorder(width, color, RectangleShape).testTag("animated-border")
            )
        }
        val node = compose.onNodeWithTag("animated-border")
        val first = node.captureToImage().toPixelMap()
        val before = compositions.get()
        assertTrue(first[first.width / 2, 0].red > first[first.width / 2, 0].blue)
        compose.runOnIdle {
            width.value = 1.5.dp
            color.value = Color.Blue
        }
        compose.waitForIdle()
        val second = node.captureToImage().toPixelMap()
        assertTrue(second[second.width / 2, 0].blue > second[second.width / 2, 0].red)
        assertEquals(before, compositions.get())
    }
}
