package com.agclio.core.video

import android.graphics.Bitmap

/**
 * Signal returned by an optional on-device hand/pose tracker (e.g., MediaPipe Hand Landmarker)
 * for a single sampled video frame.
 */
data class HandMotionSignal(
    val handPresent: Boolean,
    /** Normalized instantaneous hand/wrist speed in `0f..1f`. */
    val velocity: Float,
    val centroidX: Float = 0.5f,
    val centroidY: Float = 0.5f,
)

/**
 * Pluggable interface allowing an optional on-demand hand/pose tracking module to supply
 * fine-grained hand velocity signals to [VideoShotIndexer] without bloating the base APK.
 */
interface HandMotionTracker {
    fun detectHandMotion(bitmap: Bitmap, timeMs: Long): HandMotionSignal?
    fun reset() {}
}

/**
 * Global optional registry for [HandMotionTracker].
 * When `provider == null`, [VideoShotIndexer] runs purely on zero-dependency pixel motion + pHash.
 */
object HandMotionTrackerRegistry {
    @Volatile
    var provider: HandMotionTracker? = null
}
