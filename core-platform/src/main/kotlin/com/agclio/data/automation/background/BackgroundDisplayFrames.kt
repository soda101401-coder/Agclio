package com.agclio.data.automation.background

/** ImageReader delivers events; do not start a timer or publish a frame that never arrived. */
internal class BackgroundDisplayFrames {
    private var sequence = 0L
    private var publishedAt: Long? = null
    private var closed = false

    @Synchronized fun wantsFrame(nowMs: Long, visible: Boolean = true): Boolean =
        !closed && (sequence == 0L || visible) && (publishedAt?.let { nowMs - it >= MIN_FRAME_INTERVAL_MS } ?: true)

    @Synchronized fun publish(nowMs: Long): Long? {
        if (!wantsFrame(nowMs)) return null
        publishedAt = nowMs
        return ++sequence
    }

    @Synchronized fun resetThrottle() {
        publishedAt = null
    }

    @Synchronized fun isClosed(): Boolean = closed

    @Synchronized fun close(): Boolean {
        if (closed) return false
        closed = true
        return true
    }

    private companion object {
        const val MIN_FRAME_INTERVAL_MS = 100L
    }
}
