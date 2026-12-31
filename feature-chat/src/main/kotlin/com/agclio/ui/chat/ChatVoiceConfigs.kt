package com.agclio.ui.chat

import com.agclio.core.voice.AgyVoiceClient
import com.agclio.core.voice.AgyVoiceTarget
import com.agclio.core.voice.CascadedCallSummarySnapshot
import com.agclio.domain.model.AgentKind
import com.agclio.core.voice.DictationRequestConfig
import com.agclio.core.voice.OpenAiAudioClient
import com.agclio.core.voice.SttProviderKind
import com.agclio.core.voice.TtsProviderKind
import com.agclio.core.voice.TtsRequestConfig
import com.agclio.core.voice.VoiceCredentialSlot
import com.agclio.core.voice.VoiceModeEngine
import com.agclio.core.voice.VoiceModeSessionController
import com.agclio.core.voice.VoicePreferences
import com.agclio.core.voice.VoiceSessionState
import com.agclio.core.voice.VoiceSettings
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.AppVoiceModels
import com.agclio.data.local.LocalVoiceModelState
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AgyBridgeService
import com.agclio.data.remote.AgyHubClient
import com.agclio.data.remote.services.streamAgyHubAudio
import com.agclio.domain.model.ChatMessage
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Lightweight internal holder exposing the active [VoiceModeSessionController]'s high-frequency
 * amplitude flows to [ChatVoiceOverlayHost] without changing [ChatScreen]'s call signature.
 */
internal object VoiceAmplitudeBus {
    private val zeroFlow: StateFlow<Float> = MutableStateFlow(0f).asStateFlow()

    @Volatile
    private var owner: VoiceModeSessionController? = null

    private val _inputFlow = MutableStateFlow(zeroFlow)
    val inputFlow: StateFlow<StateFlow<Float>> = _inputFlow.asStateFlow()

    private val _outputFlow = MutableStateFlow(zeroFlow)
    val outputFlow: StateFlow<StateFlow<Float>> = _outputFlow.asStateFlow()

    fun bind(controller: VoiceModeSessionController) {
        owner = controller
        _inputFlow.value = controller.inputAmplitudeFlow
        _outputFlow.value = controller.outputAmplitudeFlow
    }

    fun unbind(controller: VoiceModeSessionController) {
        if (owner === controller) {
            owner = null
            _inputFlow.value = zeroFlow
            _outputFlow.value = zeroFlow
        }
    }
}

internal class DotVoiceBridge(
    val prepareCall: () -> String?,
    val canSend: (String) -> Boolean,
    val dispatchTurn: (
        callId: String,
        prompt: String,
        directive: String?,
        onStreamingText: (String, Boolean) -> Unit,
        onEndedWithoutReply: () -> Unit,
    ) -> Boolean,
    val interruptTurn: (String) -> Unit,
    val finishCall: (String, CascadedCallSummarySnapshot) -> Unit,
    val closeCall: (String) -> Unit,
)

/** Every call has its own callback identity even if it reuses the same bridge object. */
internal class ActiveDotVoiceCall(val bridge: DotVoiceBridge, val id: String)

internal class ChatVoiceBinding(
    val dictating: Boolean,
    val recording: com.agclio.ui.components.VoiceRecordingControls? = null,
    val dotDictation: DotDictationBinding? = null,
    val speakingId: String?,
    val session: VoiceSessionState,
    val controller: VoiceModeSessionController,
    val toggleSpeech: (ChatMessage, String) -> Unit,
    val toggleDictation: (() -> Unit)?,
    val startSession: (() -> Unit)?,
    val startCascadedSession: (() -> Unit)? = null,
    val minimized: Boolean,
    val setMinimized: (Boolean) -> Unit,
    val activeVoiceName: String,
    val availableVoices: List<String>,
    val selectVoice: (String) -> Unit,
    val captionsVisible: Boolean,
    val toggleCaptions: () -> Unit,
    val voiceEnabled: Boolean = true,
    val needsVoiceModelSetup: Boolean = false,
    val dismissVoiceModelGuide: () -> Unit = {},
    val toggleDiscussOnly: () -> Unit = {},
    val voiceModelSetupReason: String? = null
)

internal suspend fun buildAgyVoiceTarget(
    cid: String,
    modelId: String,
    hubUrl: String,
    localBinding: LocalServerManager.AgyHubRpcBinding?,
    isCurrent: () -> Boolean,
): AgyVoiceTarget {
    val headers = linkedMapOf<String, String>()
    if (localBinding != null) {
        val framed = localBinding.framedHeader.ifBlank { AuthPreferences.currentFramedHeader }
        headers[framed] = localBinding.csrf
    } else {
        val framed = AuthPreferences.currentFramedHeader
        val csrf = AgyHubClient.cachedCsrfToken().takeIf { it.isNotBlank() } ?: runCatching {
            AgyBridgeService.instance.fetchServerStatus(AuthPreferences.currentBridgeHttpUrl)?.csrfToken
        }.getOrNull()?.takeIf { it.isNotBlank() }
        if (csrf != null) headers[framed] = csrf
        AuthPreferences.edgeHeader()?.let { (name, value) -> headers[name] = value }
    }
    val currentSettings = VoicePreferences.settings.value
    val acceptLang = AgyVoiceClient.buildAcceptLanguage(currentSettings.dictationLanguage)
    if (acceptLang.isNotBlank()) headers["Accept-Language"] = acceptLang
    return AgyVoiceTarget(
        hubUrl = hubUrl,
        conversationId = cid,
        planModelNumber = AgyHubClient.resolveModelNumber(modelId),
        voiceName = AgyVoiceClient.sanitizeVoiceName(currentSettings.agyVoiceName),
        headers = headers,
        isCurrent = isCurrent,
    )
}

/** Only a genuine AGY chat supplies context to the independent STT service. */
internal fun nativeAgyDictationCascade(
    conversation: com.agclio.domain.model.Conversation?,
    capturedConversationId: String?,
): String? = conversation?.takeIf {
    it.id == capturedConversationId && it.agent == AgentKind.AGY &&
        it.acpProvider == null && !it.isCloud && !it.id.isBlank()
}?.id

internal data class AgyDictationServiceRoute(val runtimeId: String?, val cascadeId: String?)

internal fun agyDictationServiceRoute(
    nativeCascadeId: String?,
    isDraft: Boolean,
    local: Boolean,
    selectedRuntimeId: String?,
    nativeRuntimeId: String?,
): AgyDictationServiceRoute {
    val cascade = nativeCascadeId?.takeIf { it.isNotBlank() && !isDraft && (!local || nativeRuntimeId != null) }
    // Other providers deliberately use the selected AGY service, never
    // their own native session ID or their thread's runtime.
    return AgyDictationServiceRoute(
        if (local) (if (cascade == null) selectedRuntimeId else nativeRuntimeId) else null,
        cascade,
    )
}

internal suspend fun streamChatAudioViaAgyHub(
    viewModel: ChatViewModel,
    conversationId: String?,
    audio: Flow<ByteArray>,
    mayDispatch: suspend () -> Boolean,
    onReady: suspend () -> Unit,
    onPartial: suspend (String) -> Unit,
): Result<String> = withContext(Dispatchers.IO) {
    val target = viewModel.ensureAgyHubReadyForDictation(conversationId)
        .getOrElse { return@withContext Result.failure(it) }
    if (!mayDispatch()) throw kotlinx.coroutines.CancellationException("The original dictation destination changed.")
    withContext(Dispatchers.IO + target.pinned) {
        streamAgyHubAudio(target.hubUrl, target.cascadeId, audio, onReady, onPartial)
    }
}

internal fun hasExternalSttConfigured(context: Context, s: VoiceSettings): Boolean =
    s.dictationBaseUrl.isNotBlank() &&
        !OpenAiAudioClient.isLoopbackUrl(s.dictationBaseUrl) &&
        VoicePreferences.hasApiKey(context, VoiceCredentialSlot.DICTATION_STT)

internal fun hasExternalTtsConfigured(context: Context, s: VoiceSettings): Boolean =
    s.ttsBaseUrl.isNotBlank() &&
        !OpenAiAudioClient.isLoopbackUrl(s.ttsBaseUrl) &&
        VoicePreferences.hasApiKey(context, VoiceCredentialSlot.VOICE_MODE_TTS)

internal fun resolveAutoTtsConfig(context: Context, s: VoiceSettings): TtsRequestConfig {
    if (hasExternalTtsConfigured(context, s)) {
        return TtsRequestConfig(
            provider = TtsProviderKind.OPENAI_COMPATIBLE,
            baseUrl = s.ttsBaseUrl,
            model = s.ttsModel,
            voice = s.ttsVoice.ifBlank { "marin" },
            speed = s.ttsSpeed,
            allowSystemFallback = true,
        )
    }
    val localVoice = AppVoiceModels.state.value
    if (localVoice.hasTtsModel) {
        return TtsRequestConfig(
            provider = TtsProviderKind.APP_LOCAL,
            baseUrl = "",
            model = localVoice.ttsModelId,
            voice = s.localTtsVoice,
            speed = s.ttsSpeed,
            allowSystemFallback = false,
        )
    }
    return TtsRequestConfig(
        provider = TtsProviderKind.SYSTEM_OFFLINE,
        baseUrl = s.ttsBaseUrl,
        model = s.ttsModel,
        voice = s.ttsVoice,
        speed = s.ttsSpeed,
        allowSystemFallback = false,
    )
}

internal fun resolveFallbackSttConfig(autoStopOnSilence: Boolean): DictationRequestConfig {
    val s = VoicePreferences.settings.value
    val localVoice = AppVoiceModels.state.value
    if (localVoice.hasModel) {
        return DictationRequestConfig(
            provider = SttProviderKind.APP_LOCAL,
            baseUrl = "",
            model = localVoice.modelId,
            apiKeySlot = VoiceCredentialSlot.DICTATION_STT,
            language = s.dictationLanguage,
            promptHint = s.dictationPromptHint,
            hardwareAecEnabled = s.hardwareAecEnabled,
            autoStopOnSilence = autoStopOnSilence,
            allowAutoFallback = false,
        )
    }
    return DictationRequestConfig(
        provider = SttProviderKind.SYSTEM_OFFLINE,
        baseUrl = s.dictationBaseUrl,
        model = s.dictationModel,
        apiKeySlot = VoiceCredentialSlot.DICTATION_STT,
        language = s.dictationLanguage,
        promptHint = s.dictationPromptHint,
        hardwareAecEnabled = s.hardwareAecEnabled,
        autoStopOnSilence = autoStopOnSilence,
        allowAutoFallback = false,
    )
}

internal fun resolveAutoSttConfig(
    context: Context, autoStopOnSilence: Boolean, useNativeAgy: Boolean = false
): DictationRequestConfig {
    val s = VoicePreferences.settings.value
    if (useNativeAgy) {
        return DictationRequestConfig(
            provider = SttProviderKind.AGY_NATIVE,
            baseUrl = s.dictationBaseUrl,
            model = s.dictationModel,
            apiKeySlot = VoiceCredentialSlot.DICTATION_STT,
            language = s.dictationLanguage,
            promptHint = s.dictationPromptHint,
            hardwareAecEnabled = s.hardwareAecEnabled,
            autoStopOnSilence = autoStopOnSilence,
            allowAutoFallback = false,
        )
    }
    if (hasExternalSttConfigured(context, s)) {
        return DictationRequestConfig(
            provider = SttProviderKind.OPENAI_COMPATIBLE,
            baseUrl = s.dictationBaseUrl,
            model = s.dictationModel,
            apiKeySlot = VoiceCredentialSlot.DICTATION_STT,
            language = s.dictationLanguage,
            promptHint = s.dictationPromptHint,
            hardwareAecEnabled = s.hardwareAecEnabled,
            autoStopOnSilence = autoStopOnSilence,
            allowAutoFallback = false,
        )
    }
    return resolveFallbackSttConfig(autoStopOnSilence)
}

internal fun resolveAvailableVoices(
    context: Context,
    engine: VoiceModeEngine,
    localVoiceState: LocalVoiceModelState,
    settings: VoiceSettings,
): List<String> = when (engine) {
    VoiceModeEngine.AGY_NATIVE -> VoiceSettings.AGY_OFFICIAL_VOICES
    VoiceModeEngine.GEMINI_LIVE -> VoiceSettings.GEMINI_LIVE_VOICES
    VoiceModeEngine.OPENAI_REALTIME -> VoiceSettings.OPENAI_REALTIME_VOICES
    VoiceModeEngine.AGENT_CASCADED -> when {
        settings.ttsProvider == TtsProviderKind.APP_LOCAL ->
            if (localVoiceState.hasTtsModel) AppVoiceModels.availableTtsVoices(localVoiceState) else emptyList()
        settings.ttsProvider == TtsProviderKind.SYSTEM_OFFLINE -> emptyList()
        settings.ttsProvider == TtsProviderKind.OPENAI_COMPATIBLE ||
            hasExternalTtsConfigured(context, settings) ->
            (VoiceSettings.OPENAI_REALTIME_VOICES + settings.ttsVoice.trim())
                .filter { it.isNotBlank() }
                .distinct()
        localVoiceState.hasTtsModel -> AppVoiceModels.availableTtsVoices(localVoiceState)
        else -> emptyList()
    }
    else -> emptyList()
}

internal fun formatVoiceWorkerToolLabel(toolName: String?): String? {
    val clean = toolName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    val zh = java.util.Locale.getDefault().language == "zh"
    return when (clean) {
        "android_launch_app", "android_open_intent" -> if (zh) "打开应用" else "Opening app"
        "android_get_ui_tree", "android_get_status", "android_list_apps" -> if (zh) "读取屏幕" else "Reading screen"
        "android_screenshot" -> if (zh) "截屏查看" else "Capturing screen"
        "android_batch", "android_tap", "android_long_press", "android_swipe", "android_scroll",
        "android_input_text", "android_global_action", "android_press_key" -> if (zh) "操作屏幕" else "Controlling screen"
        "android_app_note" -> if (zh) "读写应用记忆" else "Updating app memory"
        else -> when {
            clean.startsWith("web_preview_") -> if (zh) "操作内置浏览器" else "Controlling browser"
            else -> toolName.trim()
        }
    }
}

internal fun joinDictationText(base: String, segment: String): String {
    if (base.isEmpty()) return segment
    val last = base.last()
    val first = segment.first()
    val noSpaceNeeded = last.isWhitespace() ||
        first in ",.!?;:，。！？；：、)" ||
        (isCjk(last) && isCjk(first))
    return if (noSpaceNeeded) base + segment else "$base $segment"
}

private fun isCjk(ch: Char): Boolean {
    val block = Character.UnicodeBlock.of(ch)
    return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
        block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
        block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
        block == Character.UnicodeBlock.HIRAGANA ||
        block == Character.UnicodeBlock.KATAKANA
}
