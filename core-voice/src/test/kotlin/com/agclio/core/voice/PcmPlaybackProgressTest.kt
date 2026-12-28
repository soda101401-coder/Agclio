package com.agclio.core.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class PcmPlaybackProgressTest {
    @Test fun writeIsNotAudibleCompletion() {
        val progress = PcmPlaybackProgress()
        progress.reset(0)
        progress.submitted(48_000) // one second of 24 kHz mono PCM16
        assertEquals(24_000L, progress.pendingFrames(0))
        assertEquals(12_000L, progress.pendingFrames(12_000))
        assertEquals(0L, progress.pendingFrames(24_000))
        progress.submitted(4_800)
        assertEquals(2_400L, progress.pendingFrames(24_000))
    }

    @Test fun flushAndUnsignedHeadRollover() {
        val progress = PcmPlaybackProgress()
        progress.reset(-4)
        progress.submitted(16)
        assertEquals(2L, progress.pendingFrames(2))
        assertEquals(0L, progress.pendingFrames(4))
        progress.reset(0)
        progress.submitted(100)
        assertEquals(50L, progress.pendingFrames(0))
    }
}
