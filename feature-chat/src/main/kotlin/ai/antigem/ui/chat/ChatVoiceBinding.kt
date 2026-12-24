package ai.antigem.ui.chat

import ai.antigem.ui.team.TeamDotConfig
import ai.antigem.core.resources.R
import kotlinx.coroutines.CancellationException
import ai.antigem.core.voice.*
import ai.antigem.data.agent.VoiceLiveSessionBridge
import ai.antigem.data.session.RustAgentChatBackend
import ai.antigem.data.session.ProviderId
import androidx.lifecycle.viewModelScope
import ai.antigem.data.agent.codex.CodexRealtimeBridge
import ai.antigem.data.agent.codex.ensureThreadReadyForVoice
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalVoiceServerManager
import ai.antigem.data.local.LocalVoiceServerPhase
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyBridgeService
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.data.remote.services.withAgyHubAccount
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.pauseChatMediaForVoice
import ai.antigem.ui.components.toolActionLabelResource
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import exa.language_server_pb.GetTranscriptionRequest
import exa.language_server_pb.Metadata
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString.Companion.toByteString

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

@Composable
internal fun rememberChatVoiceBinding(
    viewModel: ChatViewModel,
    conversationId: String?,
    draft: ChatDraftState,
    visible: Boolean,
    readOnly: Boolean,
    messages: List<ChatMessage>,
    running: Boolean,
    onSubmitted: () -> Unit,
    onCascadedCallEnded: ((ai.antigem.core.voice.CascadedCallSummarySnapshot) -> Unit)? = null,
    dotVoiceBridge: DotVoiceBridge? = null,
): ChatVoiceBinding {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    remember(context) { VoicePreferences.init(context) }
    val settings by VoicePreferences.settings.collectAsStateWithLifecycle()
    val agyDictationAvailable by viewModel.agyDictationAvailable.collectAsStateWithLifecycle()
    val currentConv by viewModel.currentConversation.collectAsStateWithLifecycle()
    val newChatAgent by viewModel.newChatAgent.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val currentOnSubmitted by rememberUpdatedState(onSubmitted)
    val currentDotVoiceBridge by rememberUpdatedState(dotVoiceBridge)
    val foreground by rememberUpdatedState(visible)
    val currentConversationId by rememberUpdatedState(conversationId)
    val resolveClaudeToken: suspend () -> Result<ClaudeVoiceAccess> = remember(context) {
        { resolveClaudeVoiceAccess(context.applicationContext) }
    }

    suspend fun buildAgyVoiceTarget(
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

    val transcribeViaAgyHub: suspend (ByteArray, String) -> Result<String> = remember(viewModel) {
        { wavBytes, _ ->
            withContext(Dispatchers.IO) {
                val target = viewModel.ensureAgyHubReadyForDictation(currentConversationId.orEmpty())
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
                    modelsLoaded = modelsLoaded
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
                        withAgyHubAccount(target.hubUrl) { client ->
                            client.GetTranscription().execute(
                                GetTranscriptionRequest(
                                    metadata = Metadata(),
                                    audio_data = wavBytes.toByteString()
                                )
                            ).transcribed_text.trim()
                        }
                    }
                }
            }
        }
    }

    fun hasExternalSttConfigured(s: VoiceSettings): Boolean =
        s.dictationBaseUrl.isNotBlank() &&
            !OpenAiAudioClient.isLoopbackUrl(s.dictationBaseUrl) &&
            VoicePreferences.hasApiKey(context, VoiceCredentialSlot.DICTATION_STT)

    fun hasExternalTtsConfigured(s: VoiceSettings): Boolean =
        s.ttsBaseUrl.isNotBlank() &&
            !OpenAiAudioClient.isLoopbackUrl(s.ttsBaseUrl) &&
            VoicePreferences.hasApiKey(context, VoiceCredentialSlot.VOICE_MODE_TTS)

    fun resolveAutoTtsConfig(s: VoiceSettings): TtsRequestConfig {
        if (hasExternalTtsConfigured(s)) {
            return TtsRequestConfig(
                provider = TtsProviderKind.OPENAI_COMPATIBLE,
                baseUrl = s.ttsBaseUrl,
                model = s.ttsModel,
                voice = s.ttsVoice.ifBlank { "marin" },
                speed = s.ttsSpeed,
                allowSystemFallback = true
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
                allowSystemFallback = true
            )
        }
        return TtsRequestConfig(
            provider = TtsProviderKind.SYSTEM_OFFLINE,
            baseUrl = s.ttsBaseUrl,
            model = s.ttsModel,
            voice = s.ttsVoice,
            speed = s.ttsSpeed,
            allowSystemFallback = false
        )
    }

    fun resolveFallbackSttConfig(autoStopOnSilence: Boolean): DictationRequestConfig {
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
                allowAutoFallback = false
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
            allowAutoFallback = false
        )
    }

    var origin by remember { mutableStateOf<SendOriginSnapshot?>(null) }

    fun resolveAutoSttConfig(autoStopOnSilence: Boolean): DictationRequestConfig {
        val s = VoicePreferences.settings.value
        if (hasExternalSttConfigured(s)) {
            return DictationRequestConfig(
                provider = SttProviderKind.OPENAI_COMPATIBLE,
                baseUrl = s.dictationBaseUrl,
                model = s.dictationModel,
                apiKeySlot = VoiceCredentialSlot.DICTATION_STT,
                language = s.dictationLanguage,
                promptHint = s.dictationPromptHint,
                hardwareAecEnabled = s.hardwareAecEnabled,
                autoStopOnSilence = autoStopOnSilence,
                allowAutoFallback = false
            )
        }
        return resolveFallbackSttConfig(autoStopOnSilence)
    }

    val dictation = remember(context, viewModel) {
        VoiceDictationController(
            context = context,
            scope = scope,
            resolveClaudeAccessToken = resolveClaudeToken,
            transcribeViaAgyHub = transcribeViaAgyHub,
            resolveAutoConfig = ::resolveAutoSttConfig,
            resolveFallbackConfig = ::resolveFallbackSttConfig
        )
    }
    val reader = remember(context, viewModel) {
        VoiceReadAloudController(context, scope, ::resolveAutoTtsConfig) { code ->
            if (code == null) context.getString(R.string.voice_read_aloud_failed)
            else context.getString(R.string.voice_read_aloud_failed_with_code, code)
        }
    }
    val dictationState by dictation.state.collectAsStateWithLifecycle()
    val readState by reader.state.collectAsStateWithLifecycle()
    var dotCallConfig by remember { mutableStateOf<TeamDotConfig?>(null) }
    var dotVoiceCallActive by remember { mutableStateOf(false) }
    var codexVoiceThreadId by remember { mutableStateOf<String?>(null) }
    var beforeTurn by remember { mutableStateOf<Set<String>?>(null) }
    var voiceTransaction by remember { mutableStateOf<Pair<RustAgentChatBackend,String>?>(null) }
    var voiceBoundConversation by remember { mutableStateOf<String?>(null) }
    fun releaseVoiceReceipt(){
        val turn=voiceTransaction ?: return
        voiceTransaction=null;voiceBoundConversation=null
        viewModel.viewModelScope.launch { turn.first.finishVoiceTurn(turn.second,false) }
    }
    fun voiceBackend():RustAgentChatBackend? {
        val send=viewModel.currentSendOrigin()
        return if(send.paseo)viewModel.backendRegistry.rustBackend(ProviderId.PASEO)
        else if(send.acpProvider!=null)viewModel.backendRegistry.rustBackend(ProviderId.ACP)
        else viewModel.backendRegistry.backendOf(send.agent) as? RustAgentChatBackend
    }
    var dispatchedPrompt by remember { mutableStateOf<String?>(null) }
    var pendingTaskResult by remember { mutableStateOf<CompletableDeferred<String>?>(null) }
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingIsDot by remember { mutableStateOf(false) }
    var grantedBeforeResume by remember { mutableStateOf(false) }

    fun isOriginConversation(): Boolean =
        origin?.matchesDestination(viewModel.currentSendOrigin().snapshot()) == true

    fun atOrigin(): Boolean = foreground && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        isOriginConversation()

    fun canSendVoice() = isOriginConversation() && viewModel.currentConversation.value?.readOnly != true &&
        viewModel.attachments.value.isEmpty() && viewModel.pendingThreadContexts.value.isEmpty() &&
        !viewModel.isCurrentChatActivelyRunning.value

    fun resolveEffectiveVoiceEngine(configured: VoiceModeEngine): VoiceModeEngine =
        if (configured == VoiceModeEngine.AUTO) VoiceModeEngine.AGENT_CASCADED else configured

    val reasoning = remember(viewModel) { PhoneCallReasoning(viewModel) }
    val voiceModelSwap = remember(viewModel) { ai.antigem.ui.team.PhoneCallModelSwap(viewModel) }
    val controller = remember(viewModel, lifecycle) {
        var activeController: VoiceModeSessionController? = null
        activeController = VoiceModeSessionController(
            context.applicationContext, scope,
            onDispatchAgentPrompt = { prompt, directive ->
                val trimmed = prompt.trim()
                if (trimmed.isEmpty()) false
                else if (dotVoiceCallActive) {
                    val bridge = currentDotVoiceBridge
                    if (bridge == null || !bridge.canSend()) false
                    else bridge.dispatchTurn(
                        trimmed,
                        directive,
                        { text, isStreaming ->
                            scope.launch(Dispatchers.Default) {
                                if (dotVoiceCallActive) {
                                    activeController?.onAgentStreamingText(text, isStreaming)
                                }
                            }
                        },
                        {
                            scope.launch(Dispatchers.Main.immediate) {
                                if (dotVoiceCallActive) {
                                    activeController?.onAgentTurnEndedWithoutReply()
                                }
                            }
                        },
                    )
                } else if (!canSendVoice()) false else {
                    val backend=voiceBackend() ?: return@VoiceModeSessionController false
                    releaseVoiceReceipt()
                    val txn=backend.allocateVoiceTurn()
                    voiceTransaction=backend to txn
                    voiceBoundConversation=null
                    val accepted=viewModel.sendCascadedVoiceTurn(trimmed,directive,dotCallConfig,txn){id->
                        if(voiceTransaction?.second==txn)voiceBoundConversation=id
                    }
                    if(accepted)currentOnSubmitted() else releaseVoiceReceipt()
                    accepted
                }
            },
            onInterruptAgent = {
                if (dotVoiceCallActive) {
                    currentDotVoiceBridge?.interruptTurn()
                } else if (isOriginConversation()) {
                    val voice=voiceTransaction
                    if(voice!=null)viewModel.viewModelScope.launch { voice.first.finishVoiceTurn(voice.second,true) }
                    else if(beforeTurn!=null)viewModel.stopStreaming()
                }
            },
            resolveAutoEngine = { resolveEffectiveVoiceEngine(VoiceModeEngine.AUTO) },
            prepareAgyVoiceTarget = {
                if (!isOriginConversation()) {
                    return@VoiceModeSessionController Result.failure(
                        IllegalStateException("The original voice conversation is no longer active.")
                    )
                }
                val snap = origin ?: viewModel.currentSendOrigin().snapshot()
                val conv = viewModel.currentConversation.value
                val agent = conv?.agent ?: viewModel.newChatAgent.value
                if (snap.paseo || snap.acpProvider != null || agent != AgentKind.AGY) {
                    Result.failure(IllegalStateException("AGY native voice requires an active AGY Hub chat."))
                } else {
                    val cid = snap.conversationId?.takeIf { it.isNotBlank() } ?: conv?.id.orEmpty()
                    val started = viewModel.ensureAgyCascadeStartedForVoice(cid)
                        .getOrElse { return@VoiceModeSessionController Result.failure(it) }
                    if (!isOriginConversation() || !started.isCurrent()) {
                        return@VoiceModeSessionController Result.failure(
                            IllegalStateException("The original AGY voice connection is no longer active.")
                        )
                    }
                    val modelId = viewModel.agyModelOfChat(started.conversationId)
                    val target = buildAgyVoiceTarget(
                        started.conversationId, modelId, started.hubUrl, started.localBinding,
                        isCurrent = { isOriginConversation() && started.isCurrent() },
                    )
                    if (target.isCurrent()) Result.success(target)
                    else Result.failure(IllegalStateException("The original AGY voice connection is no longer active."))
                }
            },
            onAgyConversationBound = { cascadeId ->
                if (cascadeId.isNotBlank() && isOriginConversation()) {
                    viewModel.startAgyPersistentStream(cascadeId)
                }
            },
            prepareCodexTransport = {
                val snap = origin
                val id = snap?.conversationId
                if (id == null || !atOrigin() || !canSendVoice()) {
                    Result.failure(IllegalStateException("The original Codex conversation is not ready for voice."))
                } else {
                    viewModel.ensureCodexThreadReadyForVoice(id) { threadId ->
                        if (origin == snap) {
                            val input = draft.inputState
                            viewModel.setDraft(threadId, TextFieldValue(input.text.toString(), input.selection))
                            codexVoiceThreadId = threadId
                        }
                    }.map { target ->
                        CodexRealtimeBridge(target.client, target.threadId, scope, target.binding)
                    }
                }
            },
            onExecuteAgentTask = { instruction ->
                val deferred = withContext(Dispatchers.Main.immediate) {
                    if (instruction.isBlank() || !canSendVoice() || pendingTaskResult != null) return@withContext null
                    val trimmed = instruction.trim()
                    val previous = viewModel.messages.value.mapTo(hashSetOf()) { it.id }
                    if (viewModel.sendMessage(trimmed) != SendMessageResult.SUBMITTED) return@withContext null
                    val next = CompletableDeferred<String>()
                    beforeTurn = previous
                    dispatchedPrompt = trimmed
                    pendingTaskResult = next
                    currentOnSubmitted()
                    next
                } ?: return@VoiceModeSessionController "The current conversation is busy or not ready."
                withTimeoutOrNull(180_000L) { deferred.await() }
                    ?: run {
                        withContext(Dispatchers.Main.immediate) {
                            if (pendingTaskResult === deferred) {
                                pendingTaskResult = null
                                beforeTurn = null
                                dispatchedPrompt = null
                            }
                        }
                        "The background agent is still working on this task in the chat."
                    }
            },
            resolveClaudeAccessToken = resolveClaudeToken,
            transcribeViaAgyHub = transcribeViaAgyHub,
            resolveAutoSttConfig = ::resolveAutoSttConfig,
            resolveFallbackSttConfig = ::resolveFallbackSttConfig,
            resolveAutoTtsConfig = ::resolveAutoTtsConfig,
            canFallbackToCascaded = {
                if (dotVoiceCallActive) currentDotVoiceBridge?.canSend() == true else canSendVoice()
            },
            onCascadedCallEnded = { snap ->
                dotVoiceCallActive = false
                onCascadedCallEnded?.invoke(snap)
            },
        )
        checkNotNull(activeController)
    }
    val session by controller.state.collectAsStateWithLifecycle()
    LaunchedEffect(session.phase) {
        if (session.phase == VoiceSessionPhase.IDLE || session.phase == VoiceSessionPhase.ERROR) {
            dotVoiceCallActive = false
            releaseVoiceReceipt()
            reasoning.restore()
            voiceModelSwap.restore()
        }
    }

    fun stopAll() {
        dotVoiceCallActive = false
        releaseVoiceReceipt()
        reasoning.restore()
        voiceModelSwap.restore()
        origin = null
        codexVoiceThreadId = null
        beforeTurn = null
        dispatchedPrompt = null
        pendingTaskResult?.cancel()
        pendingTaskResult = null
        dictation.cancel()
        reader.stop()
        controller.stop()
    }
    fun startPending() {
        val action = pending
        val isDot = pendingIsDot
        pending = null
        pendingIsDot = false
        grantedBeforeResume = false
        val ready = if (isDot) foreground && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) else atOrigin()
        if (action != null && ready) action()
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            pending = null
            AppToastHelper.showToast(context.getString(R.string.voice_permission_required), ChatToastType.ERROR)
        } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            startPending()
        } else {
            grantedBeforeResume = pending != null
        }
    }
    fun withMicrophone(action: () -> Unit) {
        if (readOnly || !visible || pending != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val selected = viewModel.currentSendOrigin().snapshot()
        if (selected.conversationId != conversationId) return
        stopAll()
        origin = selected
        pendingIsDot = false
        pending = action
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startPending()
        } else {
            launcher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    fun withDotMicrophone(action: () -> Unit) {
        if (!visible || pending != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        stopAll()
        origin = null
        pendingIsDot = true
        pending = action
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startPending()
        } else {
            launcher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Stop active sessions on read-only or conversation switches; only cancel dictation/reader when hidden.
    var lastObservedConversationId by remember { mutableStateOf(conversationId) }
    LaunchedEffect(visible, readOnly, conversationId) {
        val conversationChanged = conversationId != lastObservedConversationId
        lastObservedConversationId = conversationId
        val handoff = viewModel.currentConversation.value?.firstPromptHandoff
        val voicePrompt = dispatchedPrompt
        val promotedVoiceTurn = (voiceTransaction != null && voiceBoundConversation == conversationId && conversationId != null) || (handoff != null && handoff.conversationId == conversationId &&
            handoff.draftId == origin?.conversationId.orEmpty() && voicePrompt != null &&
            viewModel.messages.value.any {
                it.role == MessageRole.USER && it.renderClientId == handoff.clientId &&
                    it.id !in beforeTurn.orEmpty() && PromptExpansion.collapse(it.content).trim() == voicePrompt
            })
        val promoted = conversationChanged && conversationId != null &&
            (conversationId == codexVoiceThreadId || promotedVoiceTurn) &&
            origin?.copy(conversationId = conversationId, draftSessionId = null)?.matchesDestination(viewModel.currentSendOrigin().snapshot()) == true
        if (promoted) origin = origin?.copy(conversationId = conversationId, draftSessionId = null)
        if (!dotVoiceCallActive && (readOnly || (conversationChanged && !promoted))) {
            pending = null
            pendingIsDot = false
            grantedBeforeResume = false
            stopAll()
        } else if (!visible) {
            pending = null
            grantedBeforeResume = false
            dictation.cancel()
            reader.stop()
        }
    }

    LaunchedEffect(settings.voiceEnabled) {
        if (!settings.voiceEnabled) {
            pending = null
            grantedBeforeResume = false
            stopAll()
        }
    }

    LaunchedEffect(settings.voiceEnabled, settings.voiceModeEngine, currentConversationId, currentConv?.agent, newChatAgent) {
        if (!settings.voiceEnabled || settings.voiceModeEngine != VoiceModeEngine.AGY_NATIVE) return@LaunchedEffect
        val conv = currentConv
        val agent = conv?.agent ?: newChatAgent
        val isNativeAgy = agent == AgentKind.AGY &&
            conv?.isCloud != true &&
            conv?.acpProvider == null &&
            conv?.paseo != true
        if (!isNativeAgy) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            runCatching {
                val cid = currentConversationId.orEmpty()
                val (hubUrl, localBinding) = viewModel.resolveReadyAgyHubForPrewarm(cid)
                    ?: return@runCatching
                val modelId = viewModel.agyModelOfChat(cid)
                val target = buildAgyVoiceTarget(
                    cid = cid,
                    modelId = modelId,
                    hubUrl = hubUrl,
                    localBinding = localBinding,
                    isCurrent = {
                        currentConversationId.orEmpty() == cid && VoicePreferences.settings.value.voiceEnabled
                    }
                )
                AgyVoiceClient().prewarmHealth(target)
            }
        }
    }

    // Bind VoiceLiveSessionBridge controls and high-frequency amplitude flows.
    DisposableEffect(controller) {
        VoiceAmplitudeBus.bind(controller)
        VoiceLiveSessionBridge.bindControls(
            onToggleMute = controller::toggleMute,
            onEnd = controller::stop
        )
        onDispose {
            VoiceAmplitudeBus.unbind(controller)
            VoiceLiveSessionBridge.unbindControls()
        }
    }

    // Sync active voice session state to VoiceLiveSessionBridge (default Live Island).
    LaunchedEffect(
        session.phase,
        session.engine,
        session.isMuted,
        session.isReconnecting,
        session.activeVoiceName,
        session.statusDetail,
        settings.liveIslandEnabled,
        conversationId
    ) {
        VoiceLiveSessionBridge.updateSession(
            context = context,
            active = session.phase != VoiceSessionPhase.IDLE && session.phase != VoiceSessionPhase.ERROR,
            phase = session.phase,
            engine = session.engine,
            isMuted = session.isMuted,
            isReconnecting = session.isReconnecting,
            voiceName = session.activeVoiceName,
            conversationId = conversationId,
            statusDetail = session.statusDetail,
            liveIslandEnabled = settings.liveIslandEnabled
        )
    }

    // Minimize / reopen overlay state driven by user and Live Island taps.
    var minimized by remember { mutableStateOf(false) }
    LaunchedEffect(session.phase) {
        if (session.phase == VoiceSessionPhase.IDLE) {
            minimized = false
        }
    }
    val reopenToken by VoiceLiveSessionBridge.reopenOverlayRequests.collectAsStateWithLifecycle()
    LaunchedEffect(reopenToken) {
        if (reopenToken > 0L && session.phase != VoiceSessionPhase.IDLE) {
            minimized = false
        }
    }

    // Release underlying audio/TTS/recognizer engines only when the binding itself leaves composition.
    // On PAUSE/STOP keep VoiceModeSessionController alive for background & lock-screen survival.
    DisposableEffect(lifecycle, controller, dictation, reader) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> if (pending == null) {
                    dictation.cancel()
                    reader.stop()
                }
                Lifecycle.Event.ON_STOP -> {
                    pending = null
                    grantedBeforeResume = false
                    dictation.cancel()
                    reader.stop()
                }
                Lifecycle.Event.ON_RESUME -> if (grantedBeforeResume) startPending()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            pending = null
            grantedBeforeResume = false
            stopAll()
            VoiceLiveSessionBridge.updateSession(
                context = context,
                active = false,
                phase = VoiceSessionPhase.IDLE,
                engine = controller.state.value.engine,
                isMuted = false,
                isReconnecting = false,
                voiceName = controller.state.value.activeVoiceName,
                conversationId = currentConversationId,
                statusDetail = null,
                liveIslandEnabled = VoicePreferences.settings.value.liveIslandEnabled
            )
            VoiceLiveSessionBridge.unbindControls()
            dictation.release()
            reader.release()
            controller.release()
        }
    }

    fun toggleDictation() {
        if (!settings.voiceEnabled) return
        if (dictation.state.value.isRecording) {
            dictation.stop()
            return
        }
        withMicrophone {
            pauseChatMediaForVoice()
            reader.stop()
            val input = draft.inputState
            var committedPrefix = input.text.toString()
            var lastDraft = committedPrefix
            fun applyPartial(text: String) {
                val trimmed = text.trim()
                if (trimmed.isEmpty()) return
                if (!atOrigin() || input.text.toString() != lastDraft) {
                    dictation.cancel()
                    return
                }
                lastDraft = joinDictationText(committedPrefix, trimmed)
                input.setTextAndPlaceCursorAtEnd(lastDraft)
            }
            fun applyFinal(text: String) {
                val trimmed = text.trim()
                if (trimmed.isEmpty()) return
                if (!atOrigin() || input.text.toString() != lastDraft) {
                    dictation.cancel()
                    return
                }
                committedPrefix = joinDictationText(committedPrefix, trimmed)
                lastDraft = committedPrefix
                input.setTextAndPlaceCursorAtEnd(lastDraft)
            }
            dictation.start(::applyPartial, ::applyFinal) {
                if (atOrigin() && !dictation.state.value.needsVoiceModelSetup) {
                    AppToastHelper.showToast(it, ChatToastType.ERROR)
                }
            }
        }
    }
    fun startSession() {
        if (!settings.voiceEnabled) return
        withMicrophone {
            if (resolveEffectiveVoiceEngine(settings.voiceModeEngine) == VoiceModeEngine.AGENT_CASCADED && !canSendVoice()) {
                AppToastHelper.showToast(context.getString(R.string.voice_mode_blocked), ChatToastType.ERROR)
            } else {
                pauseChatMediaForVoice()
                dictation.cancel()
                reader.stop()
                beforeTurn = null
                dotCallConfig = null
                controller.start()
            }
        }
    }
    fun startCascadedSession() {
        if (!settings.voiceEnabled) return
        withDotMicrophone {
            if (currentDotVoiceBridge?.canSend() != true) {
                AppToastHelper.showToast(context.getString(R.string.voice_mode_blocked), ChatToastType.ERROR)
            } else {
                pauseChatMediaForVoice()
                dictation.cancel()
                reader.stop()
                beforeTurn = null
                dotCallConfig = null
                dotVoiceCallActive = true
                controller.start(engineOverride = VoiceModeEngine.AGENT_CASCADED)
            }
        }
    }
    LaunchedEffect(readState.error) {
        readState.error?.let { AppToastHelper.showToast(it, ChatToastType.ERROR) }
    }
    // Ignore everything that existed before this voice turn, even when history is restored.
    // Cascaded calls consume a scoped Rust receipt. The separate realtime tool bridge below retains its own native path.
    LaunchedEffect(voiceTransaction) {
        val voice=voiceTransaction ?: return@LaunchedEffect
        var revision:Long?=null
        var missingAttempts=0
        var lastText=""
        while(voiceTransaction==voice){
            val observed=voice.first.readVoiceTurn(voice.second,revision).getOrElse{
                if(it is CancellationException)throw it
                if(voiceTransaction==voice){releaseVoiceReceipt();controller.onAgentTurnEndedWithoutReply()}
                return@LaunchedEffect
            }
            if(voiceTransaction!=voice)return@LaunchedEffect
            if(observed.phase=="missing"){
                if(++missingAttempts>80){releaseVoiceReceipt();controller.onAgentTurnEndedWithoutReply();return@LaunchedEffect}
                delay(250);continue
            }
            revision=observed.revision
            if(observed.conversationId!=null&&voiceBoundConversation!=null&&observed.conversationId!=voiceBoundConversation){releaseVoiceReceipt();controller.onAgentTurnEndedWithoutReply();return@LaunchedEffect}
            if(observed.terminal){
                if(observed.phase=="completed"&&observed.text.isNotBlank()){
                    repeat(40){
                        if(voiceTransaction!=voice||isOriginConversation())return@repeat
                        if(observed.conversationId==null||voiceBoundConversation?.let{it!=observed.conversationId}==true)return@repeat
                        delay(25)
                    }
                    if(voiceTransaction!=voice)return@LaunchedEffect
                    if(isOriginConversation())controller.onAgentStreamingText(observed.text,false) else controller.onAgentTurnEndedWithoutReply()
                } else controller.onAgentTurnEndedWithoutReply()
                releaseVoiceReceipt();return@LaunchedEffect
            }
            if(isOriginConversation()&&observed.text.isNotBlank()&&observed.text!=lastText){lastText=observed.text;controller.onAgentStreamingText(observed.text,true)}
            if(observed.phase=="pending"&&observed.conversationId==null)delay(200)
        }
    }
    val previous = beforeTurn
    val activeTask = pendingTaskResult
    val expectedPrompt = dispatchedPrompt ?: session.userTranscript.trim()
    val watchingTurn = previous != null && activeTask != null
    val reply = remember(watchingTurn, previous, messages, conversationId, expectedPrompt) {
        if (!watchingTurn || previous == null) null
        else {
            val user = messages.indexOfLast { it.role == MessageRole.USER && it.conversationId == conversationId }
            if (user < 0 || messages[user].id in previous || PromptExpansion.collapse(messages[user].content).trim() != expectedPrompt) null
            else messages.subList(user + 1, messages.size).lastOrNull {
                it.role == MessageRole.ASSISTANT && it.conversationId == conversationId && it.id !in previous
            }
        }
    }
    var sawRunningForTurn by remember(previous, dispatchedPrompt) { mutableStateOf(false) }
    LaunchedEffect(running, reply?.isStreaming, watchingTurn) {
        if (watchingTurn && (running || reply?.isStreaming == true)) {
            sawRunningForTurn = true
        }
    }
    LaunchedEffect(reply?.id, reply?.content, reply?.isStreaming, running, previous, activeTask, watchingTurn, sawRunningForTurn) {
        if (dotVoiceCallActive || !isOriginConversation()) return@LaunchedEffect
        if (reply != null) {
            val streaming = reply.isStreaming || running
            if (activeTask != null) {
                if (!streaming) {
                    val summary = withContext(Dispatchers.Default) {
                        SpeakableTextFilter.toSpeakableText(reply.content, skipCodeBlocks = true)
                    }
                    beforeTurn = null
                    dispatchedPrompt = null
                    pendingTaskResult = null
                    activeTask.complete(summary)
                }
            } else {
                controller.onAgentStreamingText(reply.content, streaming)
                if (!streaming) {
                    beforeTurn = null
                    dispatchedPrompt = null
                }
            }
        } else if (watchingTurn && !running) {
            if (!sawRunningForTurn) {
                // Allow a short grace window for the backend to transition into running after send.
                delay(2_500L)
            }
            if (isOriginConversation()) {
                beforeTurn = null
                dispatchedPrompt = null
                if (activeTask != null) {
                    pendingTaskResult = null
                    activeTask.complete("Task ended without a text reply.")
                } else {
                    controller.onAgentTurnEndedWithoutReply()
                }
            }
        }
    }
    val localVoiceState by LocalVoiceServerManager.state.collectAsStateWithLifecycle()
    val cascadedCallActive = session.engine == VoiceModeEngine.AGENT_CASCADED &&
        session.phase != VoiceSessionPhase.IDLE && session.phase != VoiceSessionPhase.ERROR &&
        isOriginConversation()
    PhoneCallReasoningEffect(viewModel, controller, reasoning, cascadedCallActive, settings, origin)
    PhoneCallTeamEffect(viewModel, controller, cascadedCallActive, origin)

    // Surface live tool-execution status during cascaded voice calls so the user never sees a frozen screen.
    LaunchedEffect(messages, session.phase, session.engine) {
        if (session.engine == VoiceModeEngine.AGENT_CASCADED && session.phase == VoiceSessionPhase.THINKING) {
            val activeAssistant = messages.lastOrNull { it.role == MessageRole.ASSISTANT }
            val activeTool = activeAssistant?.toolCalls?.lastOrNull { tc ->
                tc.status.equals("RUNNING", ignoreCase = true) ||
                    tc.status.equals("PENDING", ignoreCase = true)
            }
            val label = activeTool?.let { context.getString(toolActionLabelResource(it)) }
            controller.updateCascadedWorkingStatus(label)
        }
    }

    val availableVoices = remember(
        session.engine,
        localVoiceState.phase,
        localVoiceState.hasTtsModel,
        settings.ttsProvider,
        settings.ttsBaseUrl,
        settings.ttsVoice
    ) {
        when (session.engine) {
            VoiceModeEngine.AGY_NATIVE -> VoiceSettings.AGY_OFFICIAL_VOICES
            VoiceModeEngine.GEMINI_LIVE -> VoiceSettings.GEMINI_LIVE_VOICES
            VoiceModeEngine.OPENAI_REALTIME -> VoiceSettings.OPENAI_REALTIME_VOICES
            VoiceModeEngine.AGENT_CASCADED -> {
                when {
                    hasExternalTtsConfigured(settings) ->
                        (VoiceSettings.OPENAI_REALTIME_VOICES + settings.ttsVoice.trim())
                            .filter { it.isNotBlank() }
                            .distinct()
                    localVoiceState.phase == LocalVoiceServerPhase.RUNNING && localVoiceState.hasTtsModel ->
                        VoiceSettings.LOCAL_TTS_VOICES
                    else -> emptyList()
                }
            }
            else -> emptyList()
        }
    }
    val dictationSupported = settings.voiceEnabled && settings.dictationEnabled && !readOnly &&
        (settings.dictationProvider != SttProviderKind.AGY_NATIVE || agyDictationAvailable)
    return ChatVoiceBinding(
        dictating = dictationState.isRecording,
        speakingId = readState.speakingMessageId.takeIf { readState.isSpeaking },
        session = session,
        controller = controller,
        toggleSpeech = { msg, text ->
            if (!settings.voiceEnabled) return@ChatVoiceBinding
            if (visible && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                msg.conversationId == viewModel.currentConversation.value?.id) {
                pauseChatMediaForVoice()
                dictation.cancel()
                reader.toggle(msg.id, text)
            }
        },
        toggleDictation = if (dictationSupported) ::toggleDictation else null,
        startSession = if (settings.voiceEnabled && !readOnly) ::startSession else null,
        startCascadedSession = if (settings.voiceEnabled) ::startCascadedSession else null,
        minimized = minimized,
        setMinimized = { minimized = it },
        activeVoiceName = session.activeVoiceName,
        availableVoices = availableVoices,
        selectVoice = { controller.updateVoice(it) },
        captionsVisible = settings.captionsVisible,
        toggleCaptions = {
            VoicePreferences.update(context) { it.copy(captionsVisible = !it.captionsVisible) }
        },
        voiceEnabled = settings.voiceEnabled,
        needsVoiceModelSetup = settings.voiceEnabled && dictationState.needsVoiceModelSetup,
        dismissVoiceModelGuide = { dictation.clearNeedsModelSetup() },
        toggleDiscussOnly = controller::toggleDiscussOnly
    )
}

private fun joinDictationText(base: String, segment: String): String {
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
