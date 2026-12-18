package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.core.voice.*
import ai.antigem.data.agent.claude.readClaudeOAuthAccessToken
import ai.antigem.data.agent.codex.CodexRealtimeBridge
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.pauseChatMediaForVoice
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class ChatVoiceBinding(
    val dictating: Boolean,
    val speakingId: String?,
    val session: VoiceSessionState,
    val controller: VoiceModeSessionController,
    val toggleSpeech: (ChatMessage, String) -> Unit,
    val toggleDictation: (() -> Unit)?,
    val startSession: (() -> Unit)?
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
    onSubmitted: () -> Unit
): ChatVoiceBinding {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    remember(context) { VoicePreferences.init(context) }
    val settings by VoicePreferences.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val currentOnSubmitted by rememberUpdatedState(onSubmitted)
    val foreground by rememberUpdatedState(visible)
    val resolveClaudeToken: suspend () -> Result<String> = remember(context) {
        { readClaudeOAuthAccessToken(context.applicationContext) }
    }
    val dictation = remember(context) { VoiceDictationController(context, scope, resolveClaudeToken) }
    val reader = remember(context) { VoiceReadAloudController(context, scope) }
    val dictationState by dictation.state.collectAsStateWithLifecycle()
    val readState by reader.state.collectAsStateWithLifecycle()
    var origin by remember { mutableStateOf<SendOriginSnapshot?>(null) }
    var beforeTurn by remember { mutableStateOf<Set<String>?>(null) }
    var dispatchedPrompt by remember { mutableStateOf<String?>(null) }
    var pendingTaskResult by remember { mutableStateOf<CompletableDeferred<String>?>(null) }
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    var grantedBeforeResume by remember { mutableStateOf(false) }

    fun atOrigin(): Boolean = foreground && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        origin?.matchesDestination(viewModel.currentSendOrigin().snapshot()) == true

    fun canSendVoice() = atOrigin() && viewModel.currentConversation.value?.readOnly != true &&
        viewModel.attachments.value.isEmpty() && viewModel.pendingThreadContexts.value.isEmpty() &&
        !viewModel.isCurrentChatActivelyRunning.value

    fun resolveEffectiveVoiceEngine(configured: VoiceModeEngine): VoiceModeEngine {
        if (configured != VoiceModeEngine.AUTO) return configured
        val snap = origin ?: viewModel.currentSendOrigin().snapshot()
        if (snap.paseo || snap.acpProvider != null) return VoiceModeEngine.AGENT_CASCADED
        val conv = viewModel.currentConversation.value
        val agent = conv?.agent ?: viewModel.newChatAgent.value
        val tid = snap.conversationId?.takeIf { it.isNotBlank() } ?: conv?.id.orEmpty()
        return when (agent) {
            AgentKind.AGY -> VoiceModeEngine.AGY_NATIVE
            AgentKind.CODEX -> if (tid.isNotBlank()) VoiceModeEngine.CODEX_NATIVE else VoiceModeEngine.AGENT_CASCADED
            else -> VoiceModeEngine.AGENT_CASCADED
        }
    }

    val controller = remember(viewModel, lifecycle) {
        VoiceModeSessionController(
            context.applicationContext, scope,
            onDispatchAgentPrompt = { prompt ->
                if (prompt.isBlank() || !canSendVoice()) false else {
                    val trimmed = prompt.trim()
                    val previous = viewModel.messages.value.mapTo(hashSetOf()) { it.id }
                    val accepted = viewModel.sendMessage(trimmed) == SendMessageResult.SUBMITTED
                    if (accepted) {
                        beforeTurn = previous
                        dispatchedPrompt = trimmed
                        currentOnSubmitted()
                    }
                    accepted
                }
            },
            onInterruptAgent = { if (atOrigin() && beforeTurn != null) viewModel.stopStreaming() },
            resolveAutoEngine = { resolveEffectiveVoiceEngine(VoiceModeEngine.AUTO) },
            resolveAgyVoiceTarget = {
                val snap = origin ?: viewModel.currentSendOrigin().snapshot()
                val conv = viewModel.currentConversation.value
                val agent = conv?.agent ?: viewModel.newChatAgent.value
                if (snap.paseo || snap.acpProvider != null || agent != AgentKind.AGY) null
                else {
                    val cid = snap.conversationId?.takeIf { it.isNotBlank() } ?: conv?.id.orEmpty()
                    val modelId = if (cid.isNotBlank()) viewModel.agyBackend.modelOfChat(cid)
                    else viewModel.agyBackend.selectedModelId.value
                    AgyVoiceTarget(
                        hubUrl = viewModel.agyBackend.activeHubUrl(cid),
                        conversationId = cid,
                        planModelNumber = AgyHubClient.resolveModelNumber(modelId),
                        voiceName = VoicePreferences.settings.value.agyVoiceName
                    )
                }
            },
            prepareAgyVoiceTarget = {
                val snap = origin ?: viewModel.currentSendOrigin().snapshot()
                val conv = viewModel.currentConversation.value
                val agent = conv?.agent ?: viewModel.newChatAgent.value
                if (snap.paseo || snap.acpProvider != null || agent != AgentKind.AGY) {
                    Result.failure(IllegalStateException("AGY native voice requires an active AGY Hub chat."))
                } else {
                    val cid = snap.conversationId?.takeIf { it.isNotBlank() } ?: conv?.id.orEmpty()
                    val startedCid = viewModel.agyBackend.ensureCascadeStartedForVoice(cid)
                        .getOrElse { return@VoiceModeSessionController Result.failure(it) }
                    val modelId = viewModel.agyBackend.modelOfChat(startedCid)
                    Result.success(
                        AgyVoiceTarget(
                            hubUrl = viewModel.agyBackend.activeHubUrl(startedCid),
                            conversationId = startedCid,
                            planModelNumber = AgyHubClient.resolveModelNumber(modelId),
                            voiceName = VoicePreferences.settings.value.agyVoiceName
                        )
                    )
                }
            },
            onAgyConversationBound = { cascadeId ->
                if (cascadeId.isNotBlank() && atOrigin()) {
                    viewModel.agyBackend.startPersistentStream(cascadeId)
                }
            },
            resolveCodexTransport = {
                val snap = origin ?: viewModel.currentSendOrigin().snapshot()
                val conv = viewModel.currentConversation.value
                val agent = conv?.agent ?: viewModel.newChatAgent.value
                val tid = snap.conversationId?.takeIf { it.isNotBlank() } ?: conv?.id.orEmpty()
                if (snap.paseo || snap.acpProvider != null || agent != AgentKind.CODEX || tid.isBlank()) null
                else CodexRealtimeBridge(viewModel.codexBackend.client, tid, scope)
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
            resolveClaudeAccessToken = resolveClaudeToken
        )
    }
    val session by controller.state.collectAsStateWithLifecycle()

    fun stopAll() {
        origin = null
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
        pending = null
        grantedBeforeResume = false
        if (action != null && atOrigin()) action()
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
        pending = action
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startPending()
        } else {
            launcher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    DisposableEffect(lifecycle, controller, visible, conversationId, readOnly, settings) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> if (pending == null) stopAll()
                Lifecycle.Event.ON_STOP -> {
                    pending = null
                    grantedBeforeResume = false
                    stopAll()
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
            dictation.release()
            reader.release()
            controller.release()
        }
    }

    fun toggleDictation() {
        if (dictation.state.value.isRecording) {
            dictation.stop()
            return
        }
        withMicrophone {
            pauseChatMediaForVoice()
            reader.stop()
            val input = draft.inputState
            val prefix = input.text.toString()
            var lastDraft = prefix
            fun applyTranscript(text: String) {
                if (text.isBlank()) return
                if (!atOrigin() || input.text.toString() != lastDraft) {
                    dictation.cancel()
                    return
                }
                lastDraft = if (prefix.isEmpty() || prefix.last().isWhitespace()) prefix + text else "$prefix $text"
                input.setTextAndPlaceCursorAtEnd(lastDraft)
            }
            dictation.start(::applyTranscript, ::applyTranscript) {
                if (atOrigin()) AppToastHelper.showToast(it, ChatToastType.ERROR)
            }
        }
    }
    fun startSession() {
        withMicrophone {
            if (resolveEffectiveVoiceEngine(settings.voiceModeEngine) == VoiceModeEngine.AGENT_CASCADED && !canSendVoice()) {
                AppToastHelper.showToast(context.getString(R.string.voice_mode_blocked), ChatToastType.ERROR)
            } else {
                pauseChatMediaForVoice()
                dictation.cancel()
                reader.stop()
                beforeTurn = null
                controller.start()
            }
        }
    }
    LaunchedEffect(readState.error) {
        readState.error?.let { AppToastHelper.showToast(it, ChatToastType.ERROR) }
    }
    // Ignore everything that existed before this voice turn, even when history is restored.
    val previous = beforeTurn
    val activeTask = pendingTaskResult
    val expectedPrompt = dispatchedPrompt ?: session.userTranscript.trim()
    val watchingTurn = previous != null && (
        (session.engine == VoiceModeEngine.AGENT_CASCADED &&
            session.phase in setOf(VoiceSessionPhase.THINKING, VoiceSessionPhase.SPEAKING)) ||
            activeTask != null
        )
    val reply = if (!watchingTurn || previous == null) null
    else {
        val user = messages.indexOfLast { it.role == MessageRole.USER && it.conversationId == conversationId }
        if (user < 0 || messages[user].id in previous || messages[user].content.trim() != expectedPrompt) null
        else messages.subList(user + 1, messages.size).lastOrNull {
            it.role == MessageRole.ASSISTANT && it.conversationId == conversationId && it.id !in previous
        }
    }
    LaunchedEffect(reply?.id, reply?.content, reply?.isStreaming, running, previous, activeTask) {
        if (reply != null && atOrigin()) {
            val streaming = reply.isStreaming || running
            if (activeTask != null) {
                if (!streaming) {
                    val summary = SpeakableTextFilter.toSpeakableText(reply.content, skipCodeBlocks = true)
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
        }
    }
    return ChatVoiceBinding(
        dictating = dictationState.isRecording,
        speakingId = readState.speakingMessageId.takeIf { readState.isSpeaking },
        session = session,
        controller = controller,
        toggleSpeech = { msg, text ->
            if (visible && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                msg.conversationId == viewModel.currentConversation.value?.id) {
                pauseChatMediaForVoice()
                dictation.cancel()
                reader.toggle(msg.id, text)
            }
        },
        toggleDictation = if (settings.dictationEnabled && !readOnly) ::toggleDictation else null,
        startSession = if (!readOnly) ::startSession else null
    )
}
