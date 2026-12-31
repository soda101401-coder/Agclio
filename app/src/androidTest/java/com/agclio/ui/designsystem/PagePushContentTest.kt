package com.agclio.ui.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.agclio.theme.AppMotion
import com.agclio.theme.LocalReducedMotion
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class PagePushContentTest {
    @get:Rule val compose = createComposeRule()

    private fun assertPageCenterColor(tag: String, expected: Color) {
        val viewport = compose.onNodeWithTag("viewport")
        val base = viewport.fetchSemanticsNode().boundsInRoot
        val visible = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        val pixels = viewport.captureToImage().toPixelMap()
        val x = (visible.center.x - base.left).roundToInt().coerceIn(0, pixels.width - 1)
        val y = (visible.center.y - base.top).roundToInt().coerceIn(0, pixels.height - 1)
        val color = pixels[x, y]
        assertEquals(expected.red, color.red, 0.02f)
        assertEquals(expected.green, color.green, 0.02f)
        assertEquals(expected.blue, color.blue, 0.02f)
    }

    @Test fun movingPagesAreOpaqueAndOutgoingPageIsDisposedAfterPushAndPop() {
        val route = mutableStateOf(0)
        compose.setContent {
            CompositionLocalProvider(LocalReducedMotion provides false) {
                MaterialTheme(colorScheme = lightColorScheme(surfaceContainerLow = Color.White)) {
                    Box(Modifier.fillMaxSize().testTag("viewport")) {
                        DsPagePushContent(
                            targetState = route.value,
                            forward = { initial, target -> target > initial },
                        ) { page ->
                            // A strong visible old-page marker underneath an otherwise empty
                            // destination isolates the moving frame's canvas from its content.
                            Box(
                                Modifier.fillMaxSize().testTag("page-$page")
                                    .then(if (page == 0) Modifier.background(Color.Red) else Modifier),
                            )
                        }
                    }
                }
            }
        }

        compose.mainClock.autoAdvance = false
        try {
            assertPageCenterColor("page-0", Color.Red)
            compose.runOnIdle { route.value = 1 }
            compose.mainClock.advanceTimeBy(AppMotion.Durations.EMPHASIZED.toLong() / 2)
            compose.onNodeWithTag("page-0").assertExists()
            // At a partial push, the new pane must cover the old red content.
            assertPageCenterColor("page-1", Color.White)
            compose.mainClock.advanceTimeBy(AppMotion.Durations.EMPHASIZED.toLong() * 2)
            compose.onNodeWithTag("page-0").assertDoesNotExist()
            assertPageCenterColor("page-1", Color.White)

            compose.runOnIdle { route.value = 0 }
            compose.mainClock.advanceTimeBy(AppMotion.Durations.EMPHASIZED.toLong() / 2)
            compose.onNodeWithTag("page-0").assertExists()
            // The outgoing pane is in front during a pop; its blank canvas
            // must remain opaque while it slides off the restored red pane.
            assertPageCenterColor("page-1", Color.White)
            compose.mainClock.advanceTimeBy(AppMotion.Durations.EMPHASIZED.toLong() * 2)
            compose.onNodeWithTag("page-1").assertDoesNotExist()
            assertPageCenterColor("page-0", Color.Red)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }
}
