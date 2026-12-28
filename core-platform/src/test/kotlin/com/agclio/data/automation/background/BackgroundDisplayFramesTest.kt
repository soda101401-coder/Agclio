package com.agclio.data.automation.background

import org.junit.Assert.*
import org.junit.Test

class BackgroundDisplayFramesTest {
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
