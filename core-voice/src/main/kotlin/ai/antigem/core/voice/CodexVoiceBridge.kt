package ai.antigem.core.voice

/**
 * Transport-agnostic contract for Codex CLI experimental Thread Realtime (`thread/realtime` RPCs),
 * keeping `:core-voice` decoupled from `:agent-providers`.
 */
sealed interface CodexRealtimeEvent {
    data object Started : CodexRealtimeEvent
    data object PeerListening : CodexRealtimeEvent
    data object PeerThinking : CodexRealtimeEvent
    data object PeerSpeaking : CodexRealtimeEvent
    data class OutputAudioDelta(val pcm24k: ByteArray) : CodexRealtimeEvent
    data class TranscriptDelta(val role: String, val delta: String) : CodexRealtimeEvent
    data class TranscriptDone(val role: String, val text: String) : CodexRealtimeEvent
    data class Error(val message: String) : CodexRealtimeEvent
    data class Closed(val reason: String?) : CodexRealtimeEvent
}

interface CodexRealtimeTransport {
    val usesPeerAudio: Boolean
    fun setMuted(value: Boolean)
    fun interruptOutput()
    suspend fun start(onEvent: (CodexRealtimeEvent) -> Unit): Result<Unit>
    suspend fun appendAudio(pcm24k: ByteArray)
    suspend fun stop()
}
