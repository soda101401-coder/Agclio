package com.agclio.ui.webpreview

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.agclio.data.webpreview.WebPreviewBridge
import com.agclio.ui.components.AgentBrowserHostBridge
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class BackgroundBrowserTouchTest {
    @get:Rule val compose = createComposeRule()

    @Test fun backgroundBrowserLeavesHomeTapAndSwipeAvailable() {
        var taps = 0
        val scroll = ScrollState(0)
        compose.setContent {
            Box(Modifier.fillMaxSize()) {
                Column {
                    Box(Modifier.fillMaxWidth().height(64.dp).testTag("homeButton").clickable { taps++ })
                    Box(Modifier.fillMaxWidth().height(160.dp).testTag("homeList").verticalScroll(scroll)) {
                        Box(Modifier.fillMaxWidth().height(2_000.dp))
                    }
                }
                AgentBrowserHostBridge()
            }
        }

        fun assertHomeResponds(expectedTaps: Int) {
            val previousScroll = compose.runOnIdle { scroll.value }
            compose.onNodeWithTag("homeButton").performTouchInput { click() }
            compose.onNodeWithTag("homeList").performTouchInput { swipeUp(durationMillis = 600) }
            compose.runOnIdle {
                assertEquals(expectedTaps, taps)
                assertTrue(scroll.value > previousScroll)
            }
        }

        assertHomeResponds(expectedTaps = 1)
        val opened = runBlocking { WebPreviewBridge.manageTabs("new") }
        assertTrue(opened.toString(), opened.optBoolean("ok"))
        try {
            assertHomeResponds(expectedTaps = 2)
        } finally {
            val closed = runBlocking { WebPreviewBridge.manageTabs("close", tabId = opened.getString("tabId")) }
            WebPreviewBridge.dismissLivePreview()
            assertTrue(closed.toString(), closed.optBoolean("ok"))
        }
        assertHomeResponds(expectedTaps = 3)
    }
}
