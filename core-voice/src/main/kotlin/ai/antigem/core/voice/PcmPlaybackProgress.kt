package ai.antigem.core.voice

/**
 * AudioTrack.write reports accepted bytes, not audible completion. PCM16 mono
 * frames are two bytes. Track playback-head rollover without considering queued
 * audio as already played; flush / track recreation starts a new generation.
 */
internal class PcmPlaybackProgress {
    private var submittedBytes = 0L
    private var playedFrames = 0L
    private var previousHead = 0L

    fun reset(head: Int) {
        submittedBytes = 0
        playedFrames = 0
        previousHead = head.toLong() and 0xffffffffL
    }

    fun submitted(bytes: Int) {
        require(bytes > 0)
        submittedBytes += bytes
    }

    fun pendingFrames(head: Int): Long {
        val current = head.toLong() and 0xffffffffL
        playedFrames += (current - previousHead) and 0xffffffffL
        previousHead = current
        return ((submittedBytes + 1) / 2 - playedFrames).coerceAtLeast(0)
    }
}
