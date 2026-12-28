package com.agclio.data.automation.background

import org.junit.Assert.*
import org.junit.Test

class BackgroundDisplayFramesTest {
    @Test fun onlyStartupCopiesWithoutAViewerAndReopeningAllowsImmediateRefresh() {
        val frames = BackgroundDisplayFrames()
        assertTrue(frames.wantsFrame(0L, visible = false))
        assertEquals(1L, frames.publish(0L))
        assertFalse(frames.wantsFrame(1L, visible = true))
        frames.resetThrottle()
        assertFalse(frames.wantsFrame(1L, visible = false))
        assertTrue(frames.wantsFrame(1L, visible = true))
        assertEquals(2L, frames.publish(1L))
        assertFalse(frames.wantsFrame(500L, visible = false))
        frames.close()
        frames.resetThrottle()
        assertFalse(frames.wantsFrame(501L, visible = true))
    }

    @Test fun firstRealFrameIsImmediateAndSubsequentFramesAreEventThrottled() {
        val frames = BackgroundDisplayFrames()
        assertTrue(frames.wantsFrame(10L))
        assertEquals(1L, frames.publish(10L))
        assertFalse(frames.wantsFrame(109L))
        assertNull(frames.publish(109L))
        assertTrue(frames.wantsFrame(110L))
        assertEquals(2L, frames.publish(110L))
    }

    @Test fun closeIsIdempotentAndRejectsLateFrames() {
        val frames = BackgroundDisplayFrames()
        assertTrue(frames.close())
        assertFalse(frames.close())
        assertFalse(frames.wantsFrame(100L))
        assertNull(frames.publish(100L))
    }

    @Test fun failedCaptureDoesNotAdvanceSequenceOrStartThrottle() {
        val frames = BackgroundDisplayFrames()
        assertTrue(frames.wantsFrame(10L))
        // A real bitmap never arrived, so nothing was published.
        assertTrue(frames.wantsFrame(11L))
        assertEquals(1L, frames.publish(11L))
    }
}
