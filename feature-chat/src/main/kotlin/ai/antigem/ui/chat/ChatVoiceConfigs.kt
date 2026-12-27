package ai.antigem.ui.chat

import ai.antigem.core.voice.AgyVoiceClient
import ai.antigem.core.voice.AgyVoiceFailureReason
import ai.antigem.core.voice.AgyVoiceTarget
import ai.antigem.core.voice.DictationRequestConfig
import ai.antigem.core.voice.OpenAiAudioClient
import ai.antigem.core.voice.SttProviderKind
import ai.antigem.core.voice.TtsProviderKind
import ai.antigem.core.voice.TtsRequestConfig
import ai.antigem.core.voice.VoiceCredentialSlot
import ai.antigem.core.voice.VoiceModeEngine
import ai.antigem.core.voice.VoiceModeSessionController
import ai.antigem.core.voice.VoicePreferences
import ai.antigem.core.voice.VoiceSessionState
import ai.antigem.core.voice.VoiceSettings
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalVoiceServerManager
import ai.antigem.data.local.LocalVoiceServerPhase
import ai.antigem.data.local.LocalVoiceServerState
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyBridgeService
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.services.transcribeAgyHubAudio
import ai.antigem.domain.model.ChatMessage
import android.content.Context
import kotlinx.coroutines.Dispatchers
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
    val canSend: () -> Boolean,
    val dispatchTurn: (
        prompt: String,
        directive: String?,
        onStreamingText: (String, Boolean) -> Unit,
        onEndedWithoutReply: () -> Unit,
    ) -> Boolean,
    val interruptTurn: () -> Unit,
)

internal class ChatVoiceBinding(
    val dictating: Boolean,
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
    val toggleDiscussOnly: () -> Unit = {}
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

internal suspend fun transcribeChatAudioViaAgyHub(
    viewModel: ChatViewModel,
    conversationId: String,
    wavBytes: ByteArray,
): Result<String> = withContext(Dispatchers.IO) {
    val target = viewModel.ensureAgyHubReadyForDictation(conversationId)
        .getOrElse { return@withContext Result.failure(it) }
    val auth = viewModel.agyAuthInfo.value
    val enabled = viewModel.agyEnabledModels.value
    val available = viewModel.agyAvailableModels.value
    val modelsLoaded = available.isNotEmpty() || enabled.isNotEmpty()
    val modelIds = (enabled.ifEmpty { available }).map { it.id }
    val ready = AgyVoiceClient.isAgyDictationAvailable(
        isLoggedIn = auth.isLoggedIn || auth.status == AgyHubClient.AgyAuthStatus.AUTHENTICATED,
        isOffline = auth.status == AgyHubClient.AgyAuthStatus.OFFLINE,
        teamsTier = auth.teamsTier,
        userTier = auth.userTier,
        planName = auth.planName,
        enabledModelIds = modelIds,
        modelsLoaded = modelsLoaded,
    )
    if (!ready) {
        val reason = when {
            auth.status == AgyHubClient.AgyAuthStatus.OFFLINE -> AgyVoiceFailureReason.NETWORK_OR_PROXY
            !auth.isLoggedIn && auth.status != AgyHubClient.AgyAuthStatus.AUTHENTICATED -> AgyVoiceFailureReason.ACCESS_DENIED
            else -> AgyVoiceFailureReason.MODEL_UNAVAILABLE
        }
        Result.failure(IllegalStateException(AgyVoiceClient.formatFailureMessage(reason)))
    } else {
        withContext(Dispatchers.IO + target.pinned) {
            transcribeAgyHubAudio(target.hubUrl, wavBytes)
        }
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
    val localVoice = LocalVoiceServerManager.state.value
    if (localVoice.phase == LocalVoiceServerPhase.RUNNING && localVoice.hasTtsModel) {
        return TtsRequestConfig(
            provider = TtsProviderKind.OPENAI_COMPATIBLE,
            baseUrl = localVoice.endpoint,
            model = localVoice.ttsModelId,
            voice = s.ttsVoice.ifBlank { "zf_xiaobei" },
            speed = s.ttsSpeed,
            allowSystemFallback = true,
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
    val localVoice = LocalVoiceServerManager.state.value
    if (localVoice.phase == LocalVoiceServerPhase.RUNNING && localVoice.hasModel) {
        return DictationRequestConfig(
            provider = SttProviderKind.OPENAI_COMPATIBLE,
            baseUrl = localVoice.endpoint,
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

internal fun resolveAutoSttConfig(context: Context, autoStopOnSilence: Boolean): DictationRequestConfig {
    val s = VoicePreferences.settings.value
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

internal fun resolveEffectiveVoiceEngine(configured: VoiceModeEngine): VoiceModeEngine =
    if (configured == VoiceModeEngine.AUTO) VoiceModeEngine.AGENT_CASCADED else configured

internal fun resolveAvailableVoices(
    context: Context,
    engine: VoiceModeEngine,
    localVoiceState: LocalVoiceServerState,
    settings: VoiceSettings,
): List<String> = when (engine) {
    VoiceModeEngine.AGY_NATIVE -> VoiceSettings.AGY_OFFICIAL_VOICES
    VoiceModeEngine.GEMINI_LIVE -> VoiceSettings.GEMINI_LIVE_VOICES
    VoiceModeEngine.OPENAI_REALTIME -> VoiceSettings.OPENAI_REALTIME_VOICES
    VoiceModeEngine.AGENT_CASCADED -> when {
        hasExternalTtsConfigured(context, settings) ->
            (VoiceSettings.OPENAI_REALTIME_VOICES + settings.ttsVoice.trim())
                .filter { it.isNotBlank() }
                .distinct()
        localVoiceState.phase == LocalVoiceServerPhase.RUNNING && localVoiceState.hasTtsModel ->
            VoiceSettings.LOCAL_TTS_VOICES
        else -> emptyList()
    }
    else -> emptyList()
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
