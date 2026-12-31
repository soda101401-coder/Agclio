package com.agclio.core.video

import org.junit.Assert.*
import org.junit.Test

class VideoLivePreviewBridgeTest {
    @Test fun lateFrameNeverClaimsNewerOrUndoneActivePlan() {
        val id = "video-test-frame-version"
        VideoLivePreviewBridge.onPlanUpdated(id, 24, 1_000)
        VideoLivePreviewBridge.onFrameCaptured(id, 24, byteArrayOf(24), 1, 1)
        assertTrue(VideoLivePreviewBridge.current(id)!!.hasCurrentFrame)
        VideoLivePreviewBridge.onPlanUpdated(id, 25, 2_000)
        VideoLivePreviewBridge.onFrameCaptured(id, 24, byteArrayOf(42), 1, 1)
        val waiting = VideoLivePreviewBridge.current(id)!!
        assertEquals(25, waiting.version)
        assertFalse(waiting.hasCurrentFrame)
        assertArrayEquals(byteArrayOf(24), waiting.previewJpegBytes)
        VideoLivePreviewBridge.onFrameCaptured(id, 25, byteArrayOf(25), 1, 1)
        assertTrue(VideoLivePreviewBridge.current(id)!!.hasCurrentFrame)

        VideoLivePreviewBridge.onPlanUpdated(id, 23, 900) // actual Rust undo
        VideoLivePreviewBridge.onFrameCaptured(id, 25, byteArrayOf(99), 1, 1)
        assertEquals(23, VideoLivePreviewBridge.current(id)!!.version)
        assertFalse(VideoLivePreviewBridge.current(id)!!.hasCurrentFrame)
        VideoLivePreviewBridge.onFrameCaptured(id, 23, byteArrayOf(23), 1, 1)
        assertTrue(VideoLivePreviewBridge.current(id)!!.hasCurrentFrame)
        assertArrayEquals(byteArrayOf(23), VideoLivePreviewBridge.current(id)!!.previewJpegBytes)
    }

    @Test fun runtimeActivityTransitionsAreImmediateAndScopedToTheirPlan() {
        val a = "video-test-activity-a"
        val b = "video-test-activity-b"
        VideoLivePreviewBridge.onActivityUpdated(a, "planning", true)
        VideoLivePreviewBridge.onActivityUpdated(b, "exporting", true)
        VideoLivePreviewBridge.onActivityUpdated(a, "reviewing", true)
        assertEquals(VideoLivePhase.REVIEWING, VideoLivePreviewBridge.current(a)!!.phase)
        assertTrue(VideoLivePreviewBridge.current(a)!!.running)
        VideoLivePreviewBridge.onActivityUpdated(a, "ready", false, version = 5)
        assertFalse(VideoLivePreviewBridge.current(a)!!.running)
        assertEquals(5, VideoLivePreviewBridge.current(a)!!.version)
        assertFalse(VideoLivePreviewBridge.current(a)!!.hasCurrentFrame)
        assertTrue(VideoLivePreviewBridge.current(b)!!.running)
    }

    @Test fun failedCaptureIsNotAReadyFrameAndOldErrorCannotReplaceNewReceipt() {
        val id = "video-test-frame-failure"
        VideoLivePreviewBridge.onPlanUpdated(id, 3, 100)
        VideoLivePreviewBridge.onFrameFailed(id, 3, "decoder error")
        assertFalse(VideoLivePreviewBridge.current(id)!!.hasCurrentFrame)
        assertEquals("decoder error", VideoLivePreviewBridge.current(id)!!.previewError)
        VideoLivePreviewBridge.onPlanUpdated(id, 4, 200)
        VideoLivePreviewBridge.onFrameFailed(id, 3, "old")
        assertNull(VideoLivePreviewBridge.current(id)!!.previewError)
        VideoLivePreviewBridge.onFrameCaptured(id, 4, byteArrayOf(4), 1, 1)
        assertTrue(VideoLivePreviewBridge.current(id)!!.hasCurrentFrame)
        VideoLivePreviewBridge.onFrameFailed(id, 4, "late")
        assertNull(VideoLivePreviewBridge.current(id)!!.previewError)
    }
}
