package ai.antigem.core.voice

import kotlinx.serialization.Serializable

@Serializable
enum class SttProviderKind {
    SYSTEM_OFFLINE,
    OPENAI_COMPATIBLE
}

@Serializable
enum class TtsProviderKind {
    SYSTEM_OFFLINE,
    OPENAI_COMPATIBLE
}

@Serializable
enum class VoiceModeEngine {
    AGENT_CASCADED,
    OPENAI_REALTIME,
    GEMINI_LIVE
}

enum class VoiceCredentialSlot {
    DICTATION_STT,
    VOICE_MODE_STT,
    VOICE_MODE_TTS,
    OPENAI_REALTIME,
    GEMINI_LIVE
}

enum class VoiceSessionPhase {
    IDLE,
    CONNECTING,
    LISTENING,
    THINKING,
    SPEAKING,
    INTERRUPTED,
    ERROR
}

@Serializable
data class VoiceSettings(
    val dictationEnabled: Boolean = true,
    val dictationProvider: SttProviderKind = SttProviderKind.SYSTEM_OFFLINE,
    val dictationBaseUrl: String = "https://api.openai.com/v1",
    val dictationModel: String = "gpt-transcribe",
    val dictationLanguage: String = "",
    val dictationPromptHint: String = "Kotlin, Rust, TypeScript, Jetpack Compose, Gradle, Git, CLI",
    val ttsProvider: TtsProviderKind = TtsProviderKind.SYSTEM_OFFLINE,
    val ttsBaseUrl: String = "https://api.openai.com/v1",
    val ttsModel: String = "gpt-4o-mini-tts",
    val ttsVoice: String = "marin",
    val ttsSpeed: Float = 1.0f,
    val speakableCodeFilterEnabled: Boolean = true,
    val voiceModeEngine: VoiceModeEngine = VoiceModeEngine.AGENT_CASCADED,
    val voiceModeSttProvider: SttProviderKind = SttProviderKind.SYSTEM_OFFLINE,
    val voiceModeSttBaseUrl: String = "https://api.openai.com/v1",
    val voiceModeSttModel: String = "gpt-transcribe",
    val realtimeBaseUrl: String = "wss://api.openai.com/v1/realtime",
    val realtimeModel: String = "gpt-realtime-2.1-mini",
    val realtimeVoice: String = "marin",
    val geminiLiveModel: String = "models/gemini-3.8-live",
    val geminiLiveVoice: String = "Puck",
    val hardwareAecEnabled: Boolean = true,
    val bargeInEnabled: Boolean = true,
    val autoSendOnSilence: Boolean = true,
    val systemPrompt: String = "You are a concise, natural voice assistant for an AI coding workspace."
) {
    fun endpointFor(slot: VoiceCredentialSlot): String = when (slot) {
        VoiceCredentialSlot.DICTATION_STT -> dictationBaseUrl
        VoiceCredentialSlot.VOICE_MODE_STT -> voiceModeSttBaseUrl
        VoiceCredentialSlot.VOICE_MODE_TTS -> ttsBaseUrl
        VoiceCredentialSlot.OPENAI_REALTIME -> realtimeBaseUrl
        VoiceCredentialSlot.GEMINI_LIVE -> "wss://generativelanguage.googleapis.com"
    }
}

data class DictationState(
    val isRecording: Boolean = false,
    val partialText: String = "",
    val amplitude: Float = 0f,
    val error: String? = null
)

data class ReadAloudState(
    val speakingMessageId: String? = null,
    val isSpeaking: Boolean = false,
    val error: String? = null
)

data class VoiceSessionState(
    val phase: VoiceSessionPhase = VoiceSessionPhase.IDLE,
    val engine: VoiceModeEngine = VoiceModeEngine.AGENT_CASCADED,
    val isMuted: Boolean = false,
    val manualSend: Boolean = false,
    val inputAmplitude: Float = 0f,
    val outputAmplitude: Float = 0f,
    val userTranscript: String = "",
    val assistantTranscript: String = "",
    val statusDetail: String? = null,
    val error: String? = null
)

data class LocalSpeechModelSpec(
    val id: String,
    val displayName: String,
    val role: String,
    val languages: String,
    val approxSizeMb: Int,
    val downloadUrl: String,
    val fileName: String
)

data class LocalSpeechModelStatus(
    val spec: LocalSpeechModelSpec,
    val isInstalled: Boolean,
    val installedBytes: Long = 0L,
    val isDownloading: Boolean = false,
    val progress: Float = 0f,
    val error: String? = null
)
