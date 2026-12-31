package com.agclio.core.voice

import kotlinx.serialization.Serializable
import com.agclio.data.local.AppVoiceModels

@Serializable
enum class SttProviderKind {
    AUTO,
    SYSTEM_OFFLINE,
    APP_LOCAL,
    AGY_NATIVE,
    CLAUDE_NATIVE,
    OPENAI_COMPATIBLE
}

@Serializable
enum class TtsProviderKind {
    AUTO,
    SYSTEM_OFFLINE,
    APP_LOCAL,
    OPENAI_COMPATIBLE
}

@Serializable
enum class VoiceModeEngine(val realtimeCredentialSlot: VoiceCredentialSlot? = null) {
    AUTO,
    AGENT_CASCADED,
    AGY_NATIVE,
    CODEX_NATIVE,
    OPENAI_REALTIME(VoiceCredentialSlot.OPENAI_REALTIME),
    GEMINI_LIVE(VoiceCredentialSlot.GEMINI_LIVE)
}

enum class VoiceCredentialSlot {
    DICTATION_STT,
    VOICE_MODE_STT,
    VOICE_MODE_TTS,
    OPENAI_REALTIME,
    GEMINI_LIVE,
    VIDEO_ASR
}

@Serializable
enum class VoiceCallThinkingTier { OFF, LOW, MEDIUM }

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
    val voiceEnabled: Boolean = true,
    val dictationEnabled: Boolean = true,
    val dictationProvider: SttProviderKind = SttProviderKind.AUTO,
    val dictationBaseUrl: String = "https://api.openai.com/v1",
    val dictationModel: String = "gpt-4o-mini-transcribe",
    val dictationLanguage: String = "",
    val dictationPromptHint: String = "",
    val ttsProvider: TtsProviderKind = TtsProviderKind.AUTO,
    val ttsBaseUrl: String = "https://api.openai.com/v1",
    val ttsModel: String = "gpt-4o-mini-tts",
    val ttsVoice: String = "marin",
    val localTtsVoice: String = AppVoiceModels.DEFAULT_TTS_VOICE,
    val ttsSpeed: Float = 1.0f,
    val speakableCodeFilterEnabled: Boolean = true,
    val voiceModeEngine: VoiceModeEngine = VoiceModeEngine.AUTO,
    val voiceModeSttProvider: SttProviderKind = SttProviderKind.AUTO,
    val voiceModeSttBaseUrl: String = "https://api.openai.com/v1",
    val voiceModeSttModel: String = "gpt-4o-mini-transcribe",
    val videoAsrBaseUrl: String = "https://api.openai.com/v1/audio/transcriptions",
    val videoAsrModel: String = "whisper-1",
    val realtimeBaseUrl: String = "wss://api.openai.com/v1/realtime",
    val realtimeModel: String = "gpt-4o-mini-realtime-preview",
    val realtimeVoice: String = "marin",
    val geminiLiveModel: String = "models/gemini-2.5-flash-native-audio-preview-12-2025",
    val geminiLiveVoice: String = "Puck",
    val agyVoiceName: String = DEFAULT_AGY_VOICE,
    val hardwareAecEnabled: Boolean = true,
    val bargeInEnabled: Boolean = true,
    val autoSendOnSilence: Boolean = true,
    val liveAgentBridgeEnabled: Boolean = true,
    val voiceConcisePromptEnabled: Boolean = true,
    val voiceCallDiscussOnly: Boolean = true,
    val voiceCallAutoLowThinking: Boolean = true,
    val voiceCallThinkingTier: VoiceCallThinkingTier = VoiceCallThinkingTier.LOW,
    val captionsVisible: Boolean = true,
    val liveIslandEnabled: Boolean = true,
    val systemPrompt: String = "You are a warm, attentive voice assistant on a phone call. Listen closely and respond in brief, natural spoken sentences."
) {
    fun endpointFor(slot: VoiceCredentialSlot): String = when (slot) {
        VoiceCredentialSlot.DICTATION_STT -> dictationBaseUrl
        VoiceCredentialSlot.VOICE_MODE_STT -> voiceModeSttBaseUrl
        VoiceCredentialSlot.VOICE_MODE_TTS -> ttsBaseUrl
        VoiceCredentialSlot.OPENAI_REALTIME -> realtimeBaseUrl
        VoiceCredentialSlot.GEMINI_LIVE -> "wss://generativelanguage.googleapis.com"
        VoiceCredentialSlot.VIDEO_ASR -> videoAsrBaseUrl
    }

    companion object {
        const val DEFAULT_AGY_VOICE = "Fola"
        val AGY_OFFICIAL_VOICES = listOf(
            "Fola",
            "Arlo",
            "Cleo",
            "Finn",
            "Gero",
            "Lora",
            "Neno",
            "Olin",
            "Tari"
        )
        val GEMINI_LIVE_VOICES = listOf(
            "Puck",
            "Charon",
            "Kore",
            "Fenrir",
            "Aoede",
            "Leda",
            "Orus",
            "Zephyr"
        )
        val OPENAI_REALTIME_VOICES = listOf(
            "marin",
            "cedar",
            "alloy",
            "ash",
            "ballad",
            "coral",
            "echo",
            "sage",
            "shimmer",
            "verse"
        )
        val LOCAL_TTS_VOICES: List<String> get() = AppVoiceModels.availableTtsVoices()
    }
}

data class DictationState(
    val isRecording: Boolean = false,
    val partialText: String = "",
    val amplitude: Float = 0f,
    val error: String? = null,
    val needsVoiceModelSetup: Boolean = false,
    val isTranscribing: Boolean = false,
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
    val error: String? = null,
    val isReconnecting: Boolean = false,
    val activeVoiceName: String = "",
    val needsVoiceModelSetup: Boolean = false,
    val discussOnly: Boolean = false,
    val activeThinkingTier: VoiceCallThinkingTier? = null,
    val activeTeamTasks: Int = 0,
    val teamUpdate: String? = null
)
