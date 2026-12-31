package com.agclio.ui.chat

import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatDockPaddingTest {
    @Test
    fun samePaddingTracksKeyboardFramesWithoutReadingHeightDuringComposition() {
        var height = 100
        var reads = 0
        val padding = ChatDockPadding(bottom = { reads++; height.dp })
        assertEquals(0, reads)
        assertEquals(100.dp, padding.calculateBottomPadding())
        for (frameHeight in listOf(160, 240, 320, 195, 100)) {
            height = frameHeight
            assertEquals(frameHeight.dp, padding.calculateBottomPadding())
        }
    }

    @Test
    fun collapsedDockSharesLiveInsetWithoutRetainingKeyboardHeight() {
        val content = 74
        val expanded = 112
        for (inset in listOf(24, 80, 300, 150, 24)) {
            assertEquals(content + inset, chatDockBottomPx(content, expanded, true, inset))
            assertEquals(expanded + inset, chatDockBottomPx(content, expanded, false, inset))
        }
        assertEquals(160 + 24, chatDockBottomPx(160, expanded, false, 24))
    }

    @Test
    fun timelineAndOverlayOffsetsTrackSameLiveDockGeometry() {
        var height = 90.dp
        val dock = ChatDockPadding(bottom = { height })
        val timeline = dock.withChatOffsets(top = 88.dp, bottom = 8.dp)
        val menu = dock.withChatOffsets(horizontal = 12.dp, top = 88.dp, bottom = 6.dp)
        for (frameHeight in listOf(90, 285, 90)) {
            height = frameHeight.dp
            assertEquals(height + 8.dp, timeline.calculateBottomPadding())
            assertEquals(height + 6.dp, menu.calculateBottomPadding())
        }
        assertEquals(88.dp, timeline.calculateTopPadding())
        assertEquals(12.dp, menu.calculateLeftPadding(LayoutDirection.Ltr))
        assertEquals(12.dp, menu.calculateRightPadding(LayoutDirection.Rtl))
    }
}
