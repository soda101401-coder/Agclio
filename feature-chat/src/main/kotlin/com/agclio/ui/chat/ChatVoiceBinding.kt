package com.agclio.ui.chat

import com.agclio.ui.team.TeamDotConfig
import com.agclio.core.resources.R
import kotlinx.coroutines.CancellationException
import com.agclio.core.voice.*
import com.agclio.data.agent.VoiceLiveSessionBridge
import com.agclio.data.session.RustAgentChatBackend
import com.agclio.data.session.ProviderId
import androidx.lifecycle.viewModelScope
import com.agclio.data.agent.codex.CodexRealtimeBridge
import com.agclio.data.agent.codex.voiceWorkerTarget
import com.agclio.data.local.LocalVoiceWorkerHost
import com.agclio.data.local.AppVoiceModels
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.PromptExpansion
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.components.pauseChatMediaForVoice
import com.agclio.ui.components.toolActionLabelResource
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
    dotVoiceBridge: DotVoiceBridge? = null,
    developmentInputActive: Boolean = true,
): ChatVoiceBinding {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    remember(context) { VoicePreferences.init(context) }
    val settings by VoicePreferences.settings.collectAsStateWithLifecycle()
    val currentConv by viewModel.currentConversation.collectAsStateWithLifecycle()
    val newChatAgent by viewModel.newChatAgent.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val currentOnSubmitted by rememberUpdatedState(onSubmitted)
    val currentDotVoiceBridge by rememberUpdatedState(dotVoiceBridge)
    val foreground by rememberUpdatedState(visible)
    val developmentForeground by rememberUpdatedState(developmentInputActive)
    val currentConversationId by rememberUpdatedState(conversationId)
    val resolveClaudeToken: suspend () -> Result<ClaudeVoiceAccess> = remember(context) {
        { resolveClaudeVoiceAccess(context.applicationContext) }
    }

    var origin by remember { mutableStateOf<SendOriginSnapshot?>(null) }
    val dictationAttemptState = remember { mutableStateOf<DraftDictationAttempt?>(null) }
    var activeDictation by dictationAttemptState
    var activeDotVoiceCall by remember { mutableStateOf<ActiveDotVoiceCall?>(null) }
    fun closeDotVoiceCall() {
        val call = activeDotVoiceCall ?: return
        activeDotVoiceCall = null
        call.bridge.closeCall(call.id)
    }

    val streamViaAgyHub: () -> com.agclio.core.voice.AgyDictationStream = remember(viewModel) {
        {
            val snap = origin
            val dot = activeDotVoiceCall
            val dotDraft = activeDictation?.takeIf { it.dot != null }
            val boundStream: com.agclio.core.voice.AgyDictationStream = { audio, onReady, onPartial ->
                // Speech service owner is independent of the chat recipient. The
                // recipient must still own every partial/final transcript.
                suspend fun destinationCurrent(): Boolean = withContext(Dispatchers.Main.immediate) {
                    if (dot != null) activeDotVoiceCall === dot
                    else if (dotDraft != null) activeDictation === dotDraft && dotDraft.ownsDraft()
                    else snap != null && origin === snap && snap.matchesDestination(viewModel.currentSendOrigin().snapshot())
                }
                if (!destinationCurrent()) {
                    Result.failure(IllegalStateException("The original dictation destination changed."))
                } else {
                    val nativeId = withContext(Dispatchers.Main.immediate) {
                        if (!destinationCurrent()) throw CancellationException("The original dictation destination changed.")
                        if (dot != null || dotDraft != null) null else nativeAgyDictationCascade(
                            viewModel.currentConversation.value, snap?.conversationId
                        )
                    }
                    streamChatAudioViaAgyHub(viewModel, nativeId, audio, mayDispatch = ::destinationCurrent, onReady = {
                        withContext(Dispatchers.Main.immediate) {
                            if (!destinationCurrent()) throw CancellationException("The original dictation destination changed.")
                            onReady()
                        }
                    }, onPartial = { text ->
                        withContext(Dispatchers.Main.immediate) {
                            if (destinationCurrent()) onPartial(text)
                            else throw CancellationException("The original dictation destination changed.")
                        }
                    })
                }
            }
            boundStream
        }
    }

    val dictation = remember(context, viewModel) {
        VoiceDictationController(
            context = context,
            scope = scope,
            resolveClaudeAccessToken = resolveClaudeToken,
            streamViaAgyHub = streamViaAgyHub,
            resolveAutoConfig = {
                val conv = viewModel.currentConversation.value
                val dot = activeDictation?.dot
                val nativeAgy = dot?.mayUseNativeAgy?.invoke() ?: (
                    conv?.agent == AgentKind.AGY && conv.acpProvider == null &&
                        !conv.isCloud && conv.cloudProjectId.isNullOrBlank()
                    )
                resolveAutoSttConfig(context, it, useNativeAgy =
                    nativeAgy && com.agclio.data.local.LocalServerManager.ownsAgyHub())
            },
            resolveFallbackConfig = ::resolveFallbackSttConfig
        )
    }
    val reader = remember(context, viewModel) {
        VoiceReadAloudController(context, scope, { resolveAutoTtsConfig(context, it) }) { code ->
            if (code == null) context.getString(R.string.voice_read_aloud_failed)
            else context.getString(R.string.voice_read_aloud_failed_with_code, code)
        }
    }
    val dictationState by dictation.state.collectAsStateWithLifecycle()
    val draftDictation = remember(dictation) {
        DraftDictationSession(dictation, dictationAttemptState, onBeforeStart = {
            pauseChatMediaForVoice()
            reader.stop()
        }, onError = { AppToastHelper.showToast(it, ChatToastType.ERROR) })
    }
    val readState by reader.state.collectAsStateWithLifecycle()
    var dotCallConfig by remember { mutableStateOf<TeamDotConfig?>(null) }
    var nativeVoiceConversationId by remember { mutableStateOf<String?>(null) }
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
        return if(send.acpProvider!=null)viewModel.backendRegistry.rustBackend(ProviderId.ACP)
        else viewModel.backendRegistry.backendOf(send.agent) as? RustAgentChatBackend
    }
    var dispatchedPrompt by remember { mutableStateOf<String?>(null) }
    var pendingTaskResult by remember { mutableStateOf<CompletableDeferred<String>?>(null) }
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingDotDictation by remember { mutableStateOf<DotDictationDestination?>(null) }
    var pendingIsDot by remember { mutableStateOf(false) }
    var grantedBeforeResume by remember { mutableStateOf(false) }

    var workerRequest by remember { mutableStateOf<ChatVoiceWorker.Request?>(null) }
    val worker = remember(viewModel, scope) { ChatVoiceWorker(context.applicationContext, scope, viewModel.viewModelScope) }

    fun isOriginConversation(): Boolean {
        val current = viewModel.currentSendOrigin().snapshot()
        val source = origin ?: return false
        // An independent worker neither consumes nor locks the normal composer attachments.
        return if (workerRequest == null) source.matchesDestination(current)
        else source.copy(attachmentIds = emptySet()).matchesDestination(current.copy(attachmentIds = emptySet()))
    }

    fun atOrigin(): Boolean = foreground && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        isOriginConversation()

    fun canSendVoice() = isOriginConversation() && viewModel.currentConversation.value?.readOnly != true &&
        viewModel.attachments.value.isEmpty() && viewModel.pendingThreadContexts.value.isEmpty() &&
        !viewModel.isCurrentChatActivelyRunning.value

    fun selectedCallEngine(configured: VoiceModeEngine): VoiceModeEngine {
        val conv = viewModel.currentConversation.value
        val agent = conv?.agent ?: viewModel.newChatAgent.value
        return resolveCallVoiceEngine(
            configured = configured,
            isAgyConversation = agent == AgentKind.AGY,
            isCloud = conv?.isCloud == true || !conv?.cloudProjectId.isNullOrBlank(),
            isAcp = conv?.acpProvider != null,
            isLocalHub = com.agclio.data.local.LocalServerManager.ownsAgyHub(),
            isCodexConversation = agent == AgentKind.CODEX,
            isLocalCodex = !AuthPreferences.isRemoteEndpoint(),
        )
    }

    val reasoning = remember(viewModel) { PhoneCallReasoning(viewModel) }
    val controller = remember(viewModel, lifecycle) {
        var activeController: VoiceModeSessionController? = null
        activeController = VoiceModeSessionController(
            context.applicationContext, scope,
            onDispatchAgentPrompt = { prompt, directive ->
                val trimmed = prompt.trim()
                if (trimmed.isEmpty()) false
                else if (activeDotVoiceCall != null) {
                    val call = activeDotVoiceCall
                    if (call == null || !call.bridge.canSend(call.id)) false
                    else call.bridge.dispatchTurn(
                        call.id,
                        trimmed,
                        directive,
                        { text, isStreaming ->
                            scope.launch(Dispatchers.Default) {
                                if (activeDotVoiceCall === call) {
                                    activeController?.onAgentStreamingText(text, isStreaming)
                                }
                            }
                        },
                        {
                            scope.launch(Dispatchers.Main.immediate) {
                                if (activeDotVoiceCall === call) {
                                    activeController?.onAgentTurnEndedWithoutReply()
                                }
                            }
                        },
                    )
                } else if (workerRequest != null) {
                    val request = checkNotNull(workerRequest)
                    val purpose = if (activeController?.state?.value?.discussOnly == true)
                        LocalVoiceWorkerHost.Purpose.VOICE_TALK else LocalVoiceWorkerHost.Purpose.OPERATION
                    worker.dispatch(request, purpose, trimmed, directive, ::isOriginConversation,
                        { text, streaming -> activeController?.onAgentStreamingText(text, streaming) },
                        { message ->
                            if (!message.isNullOrBlank()) AppToastHelper.showToast(message.take(256), ChatToastType.ERROR)
                            activeController?.onAgentTurnEndedWithoutReply()
                        },
                        { activeController?.updatePhoneCallThinkingTier(it) },
                        { activeController?.updateCascadedWorkingStatus(formatVoiceWorkerToolLabel(it)) })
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
                if (activeDotVoiceCall != null) {
                    activeDotVoiceCall?.let { it.bridge.interruptTurn(it.id) }
                } else if (workerRequest != null) {
                    worker.revokeAdmission()
                    scope.launch(Dispatchers.Main.immediate) { worker.stopTurn() }
                } else if (isOriginConversation()) {
                    val voice=voiceTransaction
                    if(voice!=null)viewModel.viewModelScope.launch { voice.first.finishVoiceTurn(voice.second,true) }
                    else if(beforeTurn!=null)viewModel.stopStreaming()
                }
            },
            resolveAutoEngine = { selectedCallEngine(VoiceModeEngine.AUTO) },
            prepareAgyVoiceTarget = {
                if (!isOriginConversation()) {
                    return@VoiceModeSessionController Result.failure(
                        IllegalStateException("The original voice conversation is no longer active.")
                    )
                }
                val snap = origin ?: viewModel.currentSendOrigin().snapshot()
                val conv = viewModel.currentConversation.value
                val agent = conv?.agent ?: viewModel.newChatAgent.value
                if (snap.acpProvider != null || agent != AgentKind.AGY) {
                    Result.failure(IllegalStateException("AGY native voice requires an active AGY Hub chat."))
                } else {
                    val cid = snap.conversationId?.takeIf { it.isNotBlank() } ?: conv?.id.orEmpty()
                    val started = viewModel.ensureAgyCascadeStartedForVoice(cid) { nativeId ->
                        if (origin == snap) {
                            val input = draft.inputState
                            viewModel.setDraft(nativeId, TextFieldValue(input.text.toString(), input.selection))
                            nativeVoiceConversationId = nativeId
                            origin = snap.copy(conversationId = nativeId, draftSessionId = null)
                        }
                    }.getOrElse { return@VoiceModeSessionController Result.failure(it) }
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
            onAgyConversationBound = { previousId, cascadeId, mayBind ->
                val snap = origin
                if (snap == null || !mayBind() || !isOriginConversation()) false
                else if (cascadeId == previousId) {
                    viewModel.startAgyPersistentStream(cascadeId)
                    true
                } else viewModel.agyBackend.followVoiceConversation(previousId, cascadeId, mayBind) { nativeId ->
                    if (origin == snap) {
                        nativeVoiceConversationId = nativeId
                        origin = snap.copy(conversationId = nativeId, draftSessionId = null)
                    }
                }
            },
            prepareCodexTransport = {
                workerRequest?.let { request ->
                    return@VoiceModeSessionController runCatching {
                        val prepared = withContext(Dispatchers.Main.immediate) { worker.nativeTalk(request) }
                        val target = viewModel.codexBackend.voiceWorkerTarget(prepared.focus) {
                            isOriginConversation() && worker.ownsNativeTalk(prepared)
                        }
                        CodexRealtimeBridge.bind(context.applicationContext, target, scope,
                            VoicePreferences.settings.value.hardwareAecEnabled)
                    }.onFailure { if (it is CancellationException) throw it }
                }
                val snap = origin
                val id = snap?.conversationId
                if (snap == null || id == null || !atOrigin() || !canSendVoice()) {
                    Result.failure(IllegalStateException("The original Codex conversation is not ready for voice."))
                } else {
                    var boundOrigin: SendOriginSnapshot = snap
                    viewModel.ensureCodexThreadReadyForVoice(id, mayBind = { threadId ->
                        origin === boundOrigin && boundOrigin.conversationId == threadId && isOriginConversation()
                    }) { threadId ->
                        if (origin === boundOrigin) {
                            val input = draft.inputState
                            viewModel.setDraft(threadId, TextFieldValue(input.text.toString(), input.selection))
                            nativeVoiceConversationId = threadId
                            boundOrigin = snap.copy(conversationId = threadId, draftSessionId = null)
                            origin = boundOrigin
                        }
                    }.mapCatching { target ->
                        CodexRealtimeBridge.bind(
                            context.applicationContext, target, scope,
                            VoicePreferences.settings.value.hardwareAecEnabled,
                        )
                    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                }
            },
            onExecuteAgentTask = { instruction ->
                workerRequest?.let { request ->
                    return@VoiceModeSessionController withContext(Dispatchers.Main.immediate) {
                        worker.execute(request, instruction, ::isOriginConversation) {
                            activeController?.updateCascadedWorkingStatus(formatVoiceWorkerToolLabel(it))
                        }
                    }
                }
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
            streamViaAgyHub = streamViaAgyHub,
            resolveAutoSttConfig = { resolveAutoSttConfig(context, it) },
            resolveFallbackSttConfig = ::resolveFallbackSttConfig,
            resolveAutoTtsConfig = { resolveAutoTtsConfig(context, it) },
            canFallbackToCascaded = {
                activeDotVoiceCall?.let { it.bridge.canSend(it.id) } ?: (workerRequest?.let { isOriginConversation() } ?: canSendVoice())
            },
            onCascadedCallEnded = { snap ->
                val call = activeDotVoiceCall
                activeDotVoiceCall = null
                if (call != null) call.bridge.finishCall(call.id, snap)
            },
        )
        checkNotNull(activeController)
    }
    val session by controller.state.collectAsStateWithLifecycle()
    LaunchedEffect(session.phase) {
        if (session.phase == VoiceSessionPhase.IDLE || session.phase == VoiceSessionPhase.ERROR) {
            closeDotVoiceCall()
            releaseVoiceReceipt()
            reasoning.restore()
            worker.close()
            workerRequest = null
        }
    }

    fun stopAll() {
        releaseVoiceReceipt()
        reasoning.restore()
        worker.close()
        workerRequest = null
        origin = null
        nativeVoiceConversationId = null
        beforeTurn = null
        dispatchedPrompt = null
        pendingTaskResult?.cancel()
        pendingTaskResult = null
        activeDictation = null
        pendingDotDictation = null
        dictation.cancel()
        reader.stop()
        controller.stop()
        closeDotVoiceCall()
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
            pendingDotDictation = null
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
    fun withDotMicrophone(destination: DotDictationDestination? = null, action: () -> Unit) {
        if (!visible || pending != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        stopAll()
        origin = null
        pendingIsDot = true
        pendingDotDictation = destination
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
            (conversationId == nativeVoiceConversationId || promotedVoiceTurn) &&
            origin?.copy(conversationId = conversationId, draftSessionId = null)?.matchesDestination(viewModel.currentSendOrigin().snapshot()) == true
        if (promoted && origin?.conversationId != conversationId) {
            origin = origin?.copy(conversationId = conversationId, draftSessionId = null)
        }
        if (activeDotVoiceCall == null && (readOnly || (conversationChanged && !promoted))) {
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

    ObserveVoiceWorkerOwner(viewModel, context, workerRequest, ::isOriginConversation,
        onPermission = { enabled -> workerRequest?.let { if (it.phone != enabled) workerRequest = it.copy(phone = enabled) } },
        onLost = { worker.invalidate(); stopAll() })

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
            conv?.acpProvider == null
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

    // Some native paths terminate before any transcript (permission/setup/cancel).
    LaunchedEffect(dictationState.isRecording, dictationState.isTranscribing, activeDictation) {
        val attempt = activeDictation ?: return@LaunchedEffect
        if (!dictation.state.value.isRecording && !dictation.state.value.isTranscribing) {
            draftDictation.finish(attempt, success = false)
        }
    }
    LaunchedEffect(developmentInputActive) {
        if (!developmentInputActive) {
            activeDictation?.takeIf { it.dot == null }?.let { draftDictation.cancel(it, restore = false) }
        }
    }
    fun toggleDictation() {
        if (!settings.voiceEnabled || !developmentForeground) return
        if (activeDictation?.dot == null && dictation.state.value.isRecording) {
            dictation.stop()
            return
        }
        withMicrophone {
            if (!developmentForeground) return@withMicrophone
            val input = draft.inputState
            draftDictation.begin(DraftDictationAttempt(
                isCurrent = { developmentForeground && atOrigin() },
                readDraft = { input.text.toString() },
                writeDraft = { input.setTextAndPlaceCursorAtEnd(it) },
            ))
        }
    }
    fun startDotDictation(destination: DotDictationDestination) {
        if (!settings.voiceEnabled || !settings.dictationEnabled || !destination.isCurrent()) return
        withDotMicrophone(destination) {
            val ownsPermission = pendingDotDictation === destination
            pendingDotDictation = null
            if (ownsPermission && destination.isCurrent()) {
                draftDictation.begin(DraftDictationAttempt(
                    isCurrent = { foreground && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && destination.isCurrent() },
                    readDraft = destination.readDraft,
                    writeDraft = destination.writeDraft,
                    dot = destination,
                ))
            }
        }
    }
    fun startSession() {
        if (!settings.voiceEnabled) return
        withMicrophone {
            val config = VoicePreferences.settings.value
            val request = viewModel.captureVoiceWorker(context, config)
            // Explicit operation mode on Auto uses the configured STT/TTS; an explicitly
            // selected native voice engine retains its real audio transport.
            val engine = if (request != null && config.voiceModeEngine == VoiceModeEngine.AUTO && !config.voiceCallDiscussOnly)
                VoiceModeEngine.AGENT_CASCADED else selectedCallEngine(config.voiceModeEngine)
            if ((viewModel.isLocalCodexVoiceSource() && request == null) ||
                (request == null && engine == VoiceModeEngine.AGENT_CASCADED && !canSendVoice())) {
                AppToastHelper.showToast(context.getString(R.string.voice_mode_blocked), ChatToastType.ERROR)
            } else {
                pauseChatMediaForVoice()
                dictation.cancel()
                reader.stop()
                beforeTurn = null
                dotCallConfig = null
                workerRequest = request
                // Reuse the same native preparation while the selected audio transport starts.
                request?.let { workerRequest ->
                    val purpose = when (engine) {
                        VoiceModeEngine.CODEX_NATIVE -> LocalVoiceWorkerHost.Purpose.VOICE_TALK
                        VoiceModeEngine.AGENT_CASCADED -> if (config.voiceCallDiscussOnly) LocalVoiceWorkerHost.Purpose.VOICE_TALK else LocalVoiceWorkerHost.Purpose.OPERATION
                        VoiceModeEngine.OPENAI_REALTIME, VoiceModeEngine.GEMINI_LIVE -> LocalVoiceWorkerHost.Purpose.OPERATION.takeIf { config.liveAgentBridgeEnabled }
                        else -> null
                    }
                    purpose?.let { worker.prewarm(workerRequest, it) }
                }
                controller.start(engineOverride = engine)
            }
        }
    }
    fun startCascadedSession() {
        if (!settings.voiceEnabled) return
        withDotMicrophone {
            val bridge = currentDotVoiceBridge
            val callId = bridge?.prepareCall()
            if (bridge == null || callId == null || !bridge.canSend(callId)) {
                if (bridge != null && callId != null) bridge.closeCall(callId)
                AppToastHelper.showToast(context.getString(R.string.voice_mode_blocked), ChatToastType.ERROR)
            } else {
                pauseChatMediaForVoice()
                dictation.cancel()
                reader.stop()
                beforeTurn = null
                dotCallConfig = null
                activeDotVoiceCall = ActiveDotVoiceCall(bridge, callId)
                controller.start(engineOverride = VoiceModeEngine.AGENT_CASCADED)
            }
        }
    }
    LaunchedEffect(readState.error) {
        readState.error?.let { AppToastHelper.showToast(it, ChatToastType.ERROR) }
    }
    ObserveBoundVoiceReceipt(voiceTransaction, { voiceTransaction }, { voiceBoundConversation },
        ::isOriginConversation, ::releaseVoiceReceipt, controller)
    ObserveLegacyVoiceTask(beforeTurn, pendingTaskResult, dispatchedPrompt, session.userTranscript, messages,
        conversationId, running, activeDotVoiceCall != null, ::isOriginConversation, controller) { clearTask ->
        beforeTurn = null
        dispatchedPrompt = null
        if (clearTask) pendingTaskResult = null
    }
    val localVoiceState by AppVoiceModels.state.collectAsStateWithLifecycle()
    val cascadedCallActive = session.engine == VoiceModeEngine.AGENT_CASCADED &&
        session.phase != VoiceSessionPhase.IDLE && session.phase != VoiceSessionPhase.ERROR &&
        isOriginConversation()
    if (workerRequest == null) {
        PhoneCallReasoningEffect(viewModel, controller, reasoning, cascadedCallActive, settings, origin)
        PhoneCallTeamEffect(viewModel, controller, cascadedCallActive, origin)
    }
    LaunchedEffect(settings.voiceCallThinkingTier, settings.voiceCallAutoLowThinking, cascadedCallActive) {
        if (cascadedCallActive) workerRequest?.let { request ->
            val effort = viewModel.workerVoiceEffort(request.model, settings)
            if (effort != request.effort) workerRequest = request.copy(effort = effort)
        }
    }
    LaunchedEffect(workerRequest, session.engine, session.discussOnly, cascadedCallActive) {
        if (cascadedCallActive) workerRequest?.let {
            worker.prewarm(it, if (session.discussOnly) LocalVoiceWorkerHost.Purpose.VOICE_TALK else LocalVoiceWorkerHost.Purpose.OPERATION)
        }
    }

    // Surface live tool-execution status during cascaded voice calls so the user never sees a frozen screen.
    LaunchedEffect(messages, session.phase, session.engine) {
        if (workerRequest == null && session.engine == VoiceModeEngine.AGENT_CASCADED && session.phase == VoiceSessionPhase.THINKING) {
            val activeAssistant = messages.lastOrNull { it.role == MessageRole.ASSISTANT }
            val activeTool = activeAssistant?.toolCalls?.lastOrNull { tc ->
                tc.status.equals("RUNNING", ignoreCase = true) ||
                    tc.status.equals("PENDING", ignoreCase = true)
            }
            val label = activeTool?.let { context.getString(toolActionLabelResource(it)) }
            controller.updateCascadedWorkingStatus(label)
        }
    }

    val availableVoices = remember(session.engine, localVoiceState.phase, localVoiceState.hasTtsModel,
        localVoiceState.hasTtsV10, localVoiceState.hasTtsV11, settings.ttsProvider, settings.ttsBaseUrl,
        settings.ttsVoice, settings.localTtsVoice) {
        resolveAvailableVoices(context, session.engine, localVoiceState, settings)
    }
    val dictationSupported = settings.voiceEnabled && settings.dictationEnabled && !readOnly
    return ChatVoiceBinding(
        dictating = activeDictation?.dot == null && (dictationState.isRecording || dictationState.isTranscribing),
        recording = draftDictation.controls(activeDictation?.takeIf { it.dot == null }, dictationState.isTranscribing),
        dotDictation = if (settings.voiceEnabled && settings.dictationEnabled) DotDictationBinding(
            owner = activeDictation?.dot,
            recording = draftDictation.controls(activeDictation?.takeIf { it.dot != null }, dictationState.isTranscribing),
            start = ::startDotDictation,
            cancel = { destination ->
                if (pendingDotDictation === destination) {
                    pending = null
                    pendingIsDot = false
                    pendingDotDictation = null
                    grantedBeforeResume = false
                }
                activeDictation?.takeIf { it.dot === destination }?.let { draftDictation.cancel(it) }
            },
        ) else null,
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
        voiceModelSetupReason = dictationState.error,
        dismissVoiceModelGuide = { dictation.clearNeedsModelSetup() },
        toggleDiscussOnly = controller::toggleDiscussOnly
    )
}
