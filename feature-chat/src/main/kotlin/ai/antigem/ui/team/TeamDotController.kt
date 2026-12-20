package ai.antigem.ui.team

import ai.antigem.core.voice.CascadedCallSummarySnapshot
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.team.DotGroupTurnResult
import ai.antigem.data.agent.team.dotVisibleReply
import ai.antigem.data.agent.team.TeamSessionNode
import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.local.TeamControlCapabilities
import ai.antigem.data.local.TeamControlEvent
import ai.antigem.data.local.TeamControlMailboxStatus
import ai.antigem.data.local.TeamControlNode
import ai.antigem.data.local.TeamControlNodeStatus
import ai.antigem.data.local.TeamControlSnapshot
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.ui.chat.ChatViewModel
import android.content.Context
import ai.antigem.data.files.AttachedFiles
import ai.antigem.data.files.FileExplorerApi
import ai.antigem.data.files.ImageShrinker
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ai.antigem.ui.chat.SendMessageResult
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-IM controller for the standalone Team Dot screen.
 * - Stores isolated Dot threads/messages in [TeamDotConversationStore] (migrating legacy history).
 * - Keeps Dot model + reasoning tier preferences in [TeamDotPreferences], separate from fast voice routing.
 * - Emits an immediate lightweight ack bubble on send, followed by concise colleague-style replies.
 * - Keeps background `team-control-v1` nodes/tasks accessible in the top-avatar sheet without cluttering the IM thread.
 * - Syncs voice-call user turns live (`recordVoiceUserTurn`) and call summaries on hangup without double-announcing.
 */
@Stable
internal class TeamDotController(
    private val appContext: Context,
    private val viewModel: ChatViewModel,
    private val scope: CoroutineScope,
) {
    private val prefs = TeamDotPreferences.get(appContext)
    private val convStore = TeamDotConversationStore.get(appContext)
    private val group = GroupChatRouter(appContext, viewModel.teamRuntime, convStore, scope)
    private val groupActions = TeamDotGroupActions(
        appContext = appContext,
        viewModel = viewModel,
        prefs = prefs,
        convStore = convStore,
        group = group,
        scope = scope,
    )
    private val channel = viewModel.teamRuntime.controlChannel
    private val client = channel.client
    private val coordinatorAgent = MutableStateFlow(
        prefs.config.value.dotAgent?.takeIf { it in viewModel.enabledAgents.value }
            ?: viewModel.enabledAgents.value.firstOrNull()
            ?: viewModel.newChatAgent.value
    )
    private val reasoningOption = MutableStateFlow<TeamDotReasoningOption?>(null)
    private val sending = MutableStateFlow(false)
    private val coordinatorTyping = MutableStateFlow(false)
    private val coordinatorRunning = MutableStateFlow(false)
    private val cancelingIds = MutableStateFlow<Set<String>>(emptySet())
    private val pendingAttachments = MutableStateFlow<List<TeamDotAttachment>>(emptyList())
    private val pendingPayloads = ConcurrentHashMap<String, ChatAttachment>()
    private val pendingUploadJobs = ConcurrentHashMap<String, Job>()
    private val seenWakeupMessageIds = object : LinkedHashMap<String, Boolean>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > 500
    }
    private val seenWakeupLock = Any()
    private fun markWakeupSeen(id: String): Boolean = synchronized(seenWakeupLock) {
        if (seenWakeupMessageIds.containsKey(id)) false else {
            seenWakeupMessageIds[id] = true
            true
        }
    }
    private val coordinatorTopicEffortByThread = ConcurrentHashMap<String, String>()
    private val coordinatorTurnCountByThread = ConcurrentHashMap<String, Int>()
    private val coordinatorLastActiveByThread = ConcurrentHashMap<String, Long>()
    private var soloJob: Job? = null
    private var voiceThreadId: String? = null
    private var pendingCoordinatorBubbleId: String? = null
    private var pendingCoordinatorThreadId: String? = null

    private val _uiState = MutableStateFlow(TeamDotUiState(coordinatorAgent = coordinatorAgent.value))
    val uiState: StateFlow<TeamDotUiState> = _uiState.asStateFlow()

    init {
        scope.launch {
            channel.events.collect(::onControlEvent)
        }
        observeReasoningControl()
        observeUnifiedState()
    }

    fun selectModel(option: TeamDotModelOption) {
        prefs.setDotModel(option.agentKind, option.modelId)
        coordinatorAgent.value = option.agentKind
    }

    fun selectReasoningTier(optionId: String, choiceId: String) {
        if (optionId.isBlank() || choiceId.isBlank()) return
        prefs.setDotReasoningTier(optionId, choiceId)
    }

    fun selectAutoReasoningTier() {
        prefs.setDotReasoningTier("", "")
    }

    private fun activeMode(): TeamDotMode =
        convStore.threads.value.firstOrNull { it.id == convStore.activeThreadId.value }?.mode
            ?: TeamDotMode.COORDINATOR

    fun setMode(mode: TeamDotMode) {
        if (mode == activeMode()) return
        if (activeMode() == TeamDotMode.GROUP_CHAT) group.pause()
        convStore.switchToMode(mode)
    }

    fun toggleGroupMember(option: TeamDotModelOption) {
        val wasSelected = prefs.config.value.groupMembers.any { it.memberId == option.groupMemberId }
        prefs.toggleGroupMember(option)
        if (wasSelected) {
            group.onMemberRemoved(convStore.activeThreadId.value, option.groupMemberId)
        }
    }
    fun setGroupRoutingPolicy(policy: GroupRoutingPolicy) = prefs.setGroupRoutingPolicy(policy)
    fun setMaxRelayRounds(rounds: Int) = prefs.setMaxRelayRounds(rounds)
    fun togglePinnedModel(option: TeamDotModelOption) = prefs.togglePinnedModel(option.groupMemberId)
    fun pauseGroupChat() = group.pause()
    fun updateGroupProfile(
        groupName: String,
        groupAvatarEmoji: String,
        ownerNickname: String,
        ownerAvatarEmoji: String,
    ) = groupActions.updateGroupProfile(groupName, groupAvatarEmoji, ownerNickname, ownerAvatarEmoji)
    fun updateGroupAnnouncement(text: String, notifyAll: Boolean = false) =
        groupActions.updateGroupAnnouncement(text, notifyAll)
    fun addGroupMember(
        option: TeamDotModelOption,
        displayName: String = option.displayName,
        roleTitle: String = "",
        persona: String = "",
        mentionOnly: Boolean = false,
        avatarEmoji: String = "",
    ) = groupActions.addGroupMember(option, displayName, roleTitle, persona, mentionOnly, avatarEmoji)
    fun updateGroupMember(memberId: String, transform: (GroupMemberConfig) -> GroupMemberConfig) =
        groupActions.updateGroupMember(memberId, transform)
    fun removeGroupMember(memberId: String) = groupActions.removeGroupMember(memberId)
    fun togglePinMessage(target: TeamDotMessageMenuTarget) = groupActions.togglePinMessage(target)
    fun unpinMessage(pinId: String) = groupActions.unpinMessage(pinId)
    fun addGroupFile(title: String, content: String) = groupActions.addGroupFile(title, content)
    fun removeGroupFile(fileId: String) = groupActions.removeGroupFile(fileId)
    fun nudgeGroupMember(memberId: String) = groupActions.nudgeGroupMember(memberId)
    fun summarizeGroupDiscussion(saveToAnnouncement: Boolean) =
        groupActions.summarizeGroupDiscussion(saveToAnnouncement)

    private fun clearPendingCoordinatorBubble() {
        val pendingId = pendingCoordinatorBubbleId
        val pendingThread = pendingCoordinatorThreadId
        pendingCoordinatorBubbleId = null
        pendingCoordinatorThreadId = null
        coordinatorTyping.value = false
        if (pendingId != null && pendingThread != null) {
            convStore.removeMessage(pendingThread, pendingId, persist = false)
        }
    }

    private fun usesIsolatedSoloRuntime(agent: AgentKind = activeAgent()): Boolean =
        viewModel.teamRuntime.dotGroup.supports(agent)

    private fun cancelSoloTurn(closeRoomThreadId: String? = null) {
        soloJob?.cancel()
        soloJob = null
        coordinatorRunning.value = false
        clearPendingCoordinatorBubble()
        if (!closeRoomThreadId.isNullOrBlank()) {
            viewModel.teamRuntime.dotGroup.closeRoom(closeRoomThreadId)
        }
    }

    fun stopCoordinatorReply() {
        if (soloJob != null) {
            cancelSoloTurn()
            return
        }
        clearPendingCoordinatorBubble()
        coordinatorRunning.value = false
    }

    fun dispose() {
        clearPendingAttachments(discardBlobs = true)
        cancelSoloTurn()
        group.dispose()
    }

    fun startNewTopic() {
        val threadId = convStore.activeThreadId.value
        if (threadId.isBlank()) return
        if (activeMode() == TeamDotMode.GROUP_CHAT) {
            group.onTopicReset(threadId)
        }
        convStore.startNewTopic(threadId)
        coordinatorTopicEffortByThread.remove(threadId)
        coordinatorTurnCountByThread.remove(threadId)
        coordinatorLastActiveByThread.remove(threadId)
        if (activeMode() == TeamDotMode.COORDINATOR) {
            cancelSoloTurn(closeRoomThreadId = threadId)
        } else {
            clearPendingCoordinatorBubble()
        }
    }

    fun setDotWorkProfile(profile: DotWorkProfile) {
        if (prefs.config.value.dotWorkProfile == profile) return
        prefs.setDotWorkProfile(profile)
        val threadId = convStore.activeThreadId.value
        if (activeMode() == TeamDotMode.GROUP_CHAT && threadId.isNotBlank()) {
            group.onTopicReset(threadId)
        }
    }

    fun setDotBuiltInEnabled(enabled: Boolean) = prefs.setDotBuiltInEnabled(enabled)

    fun setDotBuiltInTemplate(template: String?) = prefs.setDotBuiltInTemplate(template)

    fun setDotChatStyle(style: DotChatStyle) = prefs.setDotChatStyle(style)

    fun setDotCustomInstructions(instructions: String) = prefs.setDotCustomInstructions(instructions)

    /** Prepares an isolated Dot voice call on the active Dot thread without touching main chat. */
    fun prepareVoiceCall(): String? {
        if (activeMode() == TeamDotMode.GROUP_CHAT) return null
        val agent = activeAgent()
        if (!usesIsolatedSoloRuntime(agent)) {
            AppToastHelper.showToast(
                appContext.getString(ai.antigem.core.resources.R.string.team_dot_remote_unsupported),
                ChatToastType.ERROR,
            )
            return null
        }
        coordinatorAgent.value = agent
        val threadId = convStore.activeThreadId.value.ifBlank {
            convStore.ensureModeStream(TeamDotMode.COORDINATOR).id
        }
        voiceThreadId = threadId
        return threadId
    }

    fun canDispatchVoiceTurn(): Boolean {
        val threadId = voiceThreadId ?: convStore.activeThreadId.value
        return threadId.isNotBlank() && !coordinatorRunning.value && usesIsolatedSoloRuntime(activeAgent())
    }

    fun dispatchVoiceTurn(
        rawText: String,
        directive: String?,
        onStreamingText: (String, Boolean) -> Unit,
        onEndedWithoutReply: () -> Unit,
    ): Boolean {
        val text = rawText.trim()
        if (text.isEmpty() || coordinatorRunning.value) return false
        val threadId = voiceThreadId ?: convStore.activeThreadId.value.ifBlank {
            convStore.ensureModeStream(TeamDotMode.COORDINATOR).id
        }
        voiceThreadId = threadId
        val config = prefs.config.value
        val baseAgent = activeAgent()
        val fastTarget = TeamDotModelRouter.resolveFastVoiceTarget(
            viewModel = viewModel,
            config = config,
            fallbackAgent = baseAgent,
        )
        val targetAgent = fastTarget?.agent?.takeIf { usesIsolatedSoloRuntime(it) } ?: baseAgent
        if (!usesIsolatedSoloRuntime(targetAgent)) return false
        val targetModelId = fastTarget?.modelId?.takeIf { it.isNotBlank() && targetAgent == fastTarget.agent }
        sendIsolatedSoloTurn(
            threadId = threadId,
            activeCoordinator = targetAgent,
            text = text,
            fromVoice = true,
            replyTo = null,
            now = System.currentTimeMillis(),
            voiceDirective = directive,
            overrideModelId = targetModelId,
            onVoiceStreamingText = onStreamingText,
            onVoiceEndedWithoutReply = onEndedWithoutReply,
        )
        return true
    }

    fun interruptVoiceTurn() {
        cancelSoloTurn()
    }

    fun addAttachmentsFromUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (AuthPreferences.isRemoteEndpoint()) {
            AppToastHelper.showToast(
                appContext.getString(ai.antigem.core.resources.R.string.team_dot_remote_unsupported),
                ChatToastType.ERROR,
            )
            return
        }
        val originThreadId = convStore.activeThreadId.value
        uris.forEach { uri ->
            val attId = "dot-att-${UUID.randomUUID()}"
            val job = scope.launch {
                try {
                    val staged = withContext(Dispatchers.IO) { stageAttachmentFromUri(attId, uri) }
                    if (staged == null) {
                        AppToastHelper.showToast(
                            appContext.getString(ai.antigem.core.resources.R.string.team_dot_attach_read_failed),
                            ChatToastType.ERROR,
                        )
                        return@launch
                    }
                    if (convStore.activeThreadId.value != originThreadId) {
                        withContext(Dispatchers.IO) { AttachedFiles.discardLocal(appContext, staged.payload) }
                        return@launch
                    }
                    pendingPayloads[attId] = staged.payload
                    pendingAttachments.update { list -> list.filterNot { it.id == attId } + staged.ui }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    pendingAttachments.update { list -> list.filterNot { it.id == attId } }
                    pendingPayloads.remove(attId)
                    AppToastHelper.showToast(
                        e.message?.takeIf { it.isNotBlank() }
                            ?: appContext.getString(ai.antigem.core.resources.R.string.team_dot_attach_read_failed),
                        ChatToastType.ERROR,
                    )
                } finally {
                    pendingUploadJobs.remove(attId)
                }
            }
            pendingUploadJobs[attId] = job
        }
    }

    fun removePendingAttachment(id: String) {
        pendingUploadJobs.remove(id)?.cancel()
        pendingAttachments.update { list -> list.filterNot { it.id == id } }
        val payload = pendingPayloads.remove(id)
        if (payload != null) {
            scope.launch(Dispatchers.IO) {
                runCatching { AttachedFiles.discardLocal(appContext, payload) }
            }
        }
    }

    private fun clearPendingAttachments(discardBlobs: Boolean) {
        pendingUploadJobs.values.forEach { it.cancel() }
        pendingUploadJobs.clear()
        val payloads = pendingPayloads.values.toList()
        pendingPayloads.clear()
        pendingAttachments.value = emptyList()
        if (discardBlobs && payloads.isNotEmpty()) {
            scope.launch(Dispatchers.IO) {
                payloads.forEach { runCatching { AttachedFiles.discardLocal(appContext, it) } }
            }
        }
    }

    private data class StagedDotAttachment(
        val ui: TeamDotAttachment,
        val payload: ChatAttachment,
    )

    private suspend fun stageAttachmentFromUri(attId: String, uri: Uri): StagedDotAttachment? {
        val resolver = appContext.contentResolver
        var fileName = "attachment_${System.currentTimeMillis()}"
        var fileSize = -1L
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) c.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { fileName = it }
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) fileSize = c.getLong(sizeIdx)
                }
            }
        }
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val mimeType = resolver.getType(uri)
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: AttachedFiles.mimeOf(fileName)

        if (fileSize > MAX_ATTACHMENT_BYTES) {
            throw java.io.IOException(appContext.getString(ai.antigem.core.resources.R.string.team_dot_attach_too_large))
        }

        if (mimeType.startsWith("image/")) {
            val shrunk = ImageShrinker.fromUri(appContext, uri, mimeType, fileSize)
            if (shrunk != null) {
                val shrunkName = ImageShrinker.nameFor(fileName, shrunk)
                val base = ChatAttachment(
                    id = attId,
                    name = shrunkName,
                    path = "",
                    isImage = true,
                    localUri = uri.toString(),
                    size = shrunk.bytes.size.toLong(),
                    mimeType = shrunk.mimeType,
                    base64 = Base64.encodeToString(shrunk.bytes, Base64.NO_WRAP),
                )
                val saved = resolver.openInputStream(uri)?.use { stream ->
                    AttachedFiles.saveLocal(appContext, base, stream, originalName = shrunkName, maxBytes = MAX_ATTACHMENT_BYTES)
                } ?: AttachedFiles.saveLocal(appContext, base, shrunk.bytes.inputStream(), originalName = shrunkName, maxBytes = MAX_ATTACHMENT_BYTES)
                return StagedDotAttachment(
                    ui = TeamDotAttachment(
                        id = saved.id,
                        name = saved.name,
                        path = saved.path,
                        isImage = true,
                        localUri = saved.localUri,
                        size = saved.size,
                        mimeType = saved.mimeType,
                        reference = saved.reference,
                    ),
                    payload = saved,
                )
            }
        }

        if (AttachedFiles.isInlineTextMime(mimeType) && (fileSize < 0L || fileSize <= AttachedFiles.INLINE_TEXT_BYTES)) {
            val inlineBytes = resolver.openInputStream(uri)?.use { AttachedFiles.readInlineText(it) }
            if (inlineBytes != null) {
                val base = ChatAttachment(
                    id = attId,
                    name = fileName,
                    path = "",
                    isImage = false,
                    localUri = uri.toString(),
                    size = inlineBytes.size.toLong(),
                    mimeType = mimeType,
                    base64 = Base64.encodeToString(inlineBytes, Base64.NO_WRAP),
                )
                val saved = AttachedFiles.saveLocal(appContext, base, inlineBytes.inputStream(), originalName = fileName, maxBytes = MAX_ATTACHMENT_BYTES)
                return StagedDotAttachment(
                    ui = TeamDotAttachment(
                        id = saved.id,
                        name = saved.name,
                        path = saved.path,
                        isImage = false,
                        localUri = saved.localUri,
                        size = saved.size,
                        mimeType = saved.mimeType,
                        reference = false,
                    ),
                    payload = saved,
                )
            }
        }

        val placeholderUi = TeamDotAttachment(
            id = attId,
            name = fileName,
            isImage = false,
            localUri = uri.toString(),
            size = fileSize.coerceAtLeast(0L),
            mimeType = mimeType,
            reference = true,
            isUploading = true,
            progress = 0f,
        )
        pendingAttachments.update { list -> list.filterNot { it.id == attId } + placeholderUi }

        val localBase = ChatAttachment(
            id = attId,
            name = fileName,
            path = "",
            isImage = false,
            localUri = uri.toString(),
            size = fileSize.coerceAtLeast(0L),
            mimeType = mimeType,
            reference = true,
        )
        val savedLocal = resolver.openInputStream(uri)?.use { stream ->
            AttachedFiles.saveLocal(appContext, localBase, stream, originalName = fileName, maxBytes = MAX_ATTACHMENT_BYTES)
        } ?: return null

        var uploadedPath = ""
        val runtime = RuntimeEnvironments.current(appContext)
        if (runtime.isInstalled) {
            runCatching {
                val scopeKey = RustPublicServices.editorConnectionScope()
                val folder = AttachedFiles.newUploadFolder(
                    UUID.randomUUID().toString().replace("-", "").take(16),
                    runtime.id,
                )
                val safeName = fileName.map { c ->
                    if (c == '/' || c == '\\' || c == '`' || c.isISOControl()) '_' else c
                }.joinToString("").trim().take(80).let {
                    if (it.isBlank() || it == "." || it == "..") "attachment" else it
                }
                val target = "$folder/$safeName"
                val uploaded = FileExplorerApi.uploadScoped(
                    input = {
                        val localUri = savedLocal.localUri?.let(Uri::parse) ?: uri
                        resolver.openInputStream(localUri) ?: throw java.io.IOException("Unable to read attachment")
                    },
                    length = savedLocal.size.takeIf { it > 0L } ?: -1L,
                    targetPath = target,
                    conflict = "rename",
                    scope = scopeKey,
                    marker = null,
                ) { _ -> }
                if (uploaded.ok) {
                    uploadedPath = uploaded.path?.takeIf { it.isNotBlank() } ?: target
                }
            }
        }
        val finalPayload = savedLocal.copy(
            path = uploadedPath,
            reference = uploadedPath.isNotBlank(),
        )
        return StagedDotAttachment(
            ui = TeamDotAttachment(
                id = finalPayload.id,
                name = finalPayload.name,
                path = finalPayload.path,
                isImage = false,
                localUri = finalPayload.localUri,
                size = finalPayload.size,
                mimeType = finalPayload.mimeType,
                reference = finalPayload.reference,
                isUploading = false,
                progress = 1f,
            ),
            payload = finalPayload,
        )
    }

    fun sendMessage(rawText: String, fromVoice: Boolean = false, replyTo: TeamDotReplyRef? = null) {
        val text = rawText.trim()
        val currentPending = pendingAttachments.value
        if (currentPending.any { it.isUploading }) return
        if (text.isEmpty() && currentPending.isEmpty()) return
        val snapshotUi = currentPending
        val snapshotPayloads = snapshotUi.mapNotNull { pendingPayloads[it.id] }
        if (activeMode() == TeamDotMode.GROUP_CHAT) {
            val config = prefs.config.value
            val members = config.groupMembers.filter {
                it.agentKind in viewModel.enabledAgents.value && viewModel.teamRuntime.dotGroup.supports(it.agentKind)
            }
            if (members.size < 2) return
            val roomId = convStore.activeThreadId.value
            clearPendingAttachments(discardBlobs = false)
            if (snapshotPayloads.isNotEmpty()) {
                scope.launch(Dispatchers.IO) {
                    runCatching {
                        AttachedFiles.rememberCopies(appContext, roomId, AttachedFiles.refsOf(snapshotPayloads), snapshotPayloads)
                    }
                }
            }
            val user = TeamDotThreadItem.UserBubble(
                id = "user-${UUID.randomUUID()}",
                text = text,
                timestampMs = System.currentTimeMillis(),
                replyTo = replyTo,
                attachments = snapshotUi,
            )
            group.submit(roomId, user, config, members, snapshotPayloads)
            return
        }
        if (sending.value || coordinatorRunning.value) return
        val activeCoordinator = activeAgent()
        val threadId = convStore.activeThreadId.value.ifBlank {
            convStore.ensureModeStream(TeamDotMode.COORDINATOR).id
        }
        val now = System.currentTimeMillis()

        // Silent idle / turn-cap session rotation for Coordinator (Solo) mode when no child tasks are active.
        val lastActive = coordinatorLastActiveByThread[threadId] ?: 0L
        val priorTurns = coordinatorTurnCountByThread[threadId] ?: 0
        val shouldRotate = _uiState.value.activeNodes.isEmpty() && (
            (lastActive > 0L && now - lastActive >= COORDINATOR_IDLE_ROTATE_MS) ||
                priorTurns >= COORDINATOR_MAX_TURNS
            )
        if (shouldRotate) {
            coordinatorTopicEffortByThread.remove(threadId)
            coordinatorTurnCountByThread.remove(threadId)
        }

        // Dot IM always runs strictly inside its isolated headless DotGroupRuntime session and
        // never borrows or mutates the main Workspace ChatViewModel conversation.
        if (!usesIsolatedSoloRuntime(activeCoordinator)) {
            convStore.appendMessage(
                threadId,
                TeamDotThreadItem.DotBubble(
                    id = "err-${UUID.randomUUID()}",
                    text = appContext.getString(ai.antigem.core.resources.R.string.team_dot_remote_unsupported),
                    timestampMs = now,
                )
            )
            return
        }
        clearPendingAttachments(discardBlobs = false)
        if (snapshotPayloads.isNotEmpty()) {
            scope.launch(Dispatchers.IO) {
                runCatching {
                    AttachedFiles.rememberCopies(appContext, threadId, AttachedFiles.refsOf(snapshotPayloads), snapshotPayloads)
                }
            }
        }
        sendIsolatedSoloTurn(
            threadId = threadId,
            activeCoordinator = activeCoordinator,
            text = text,
            fromVoice = fromVoice,
            replyTo = replyTo,
            now = now,
            uiAttachments = snapshotUi,
            payloadAttachments = snapshotPayloads,
        )
    }

    private fun sendIsolatedSoloTurn(
        threadId: String,
        activeCoordinator: AgentKind,
        text: String,
        fromVoice: Boolean,
        replyTo: TeamDotReplyRef?,
        now: Long,
        uiAttachments: List<TeamDotAttachment> = emptyList(),
        payloadAttachments: List<ChatAttachment> = emptyList(),
        voiceDirective: String? = null,
        overrideModelId: String? = null,
        onVoiceStreamingText: ((String, Boolean) -> Unit)? = null,
        onVoiceEndedWithoutReply: (() -> Unit)? = null,
    ) {
        coordinatorAgent.value = activeCoordinator
        coordinatorLastActiveByThread[threadId] = now
        coordinatorTurnCountByThread[threadId] = (coordinatorTurnCountByThread[threadId] ?: 0) + 1

        val desiredEffort = if (
            coordinatorTopicEffortByThread[threadId] == TeamDotEffortPolicy.EFFORT_HIGH ||
            TeamDotEffortPolicy.isComplexTaskPrompt(text)
        ) {
            TeamDotEffortPolicy.EFFORT_HIGH
        } else {
            TeamDotEffortPolicy.EFFORT_LOW
        }
        coordinatorTopicEffortByThread[threadId] = desiredEffort

        val config = prefs.config.value
        val resolvedEffort = config.dotReasoningChoiceId.ifBlank { desiredEffort }
        val enabledPool = viewModel.enabledAgents.value.ifEmpty { setOf(activeCoordinator) }
        val modelId = overrideModelId?.ifBlank { null }
            ?: activeModelId(activeCoordinator).ifBlank { _uiState.value.coordinatorModelId }
        val displayName = _uiState.value.coordinatorDisplayName
        val userBubbleId = "user-${UUID.randomUUID()}"

        val basePrompt = if (replyTo != null) {
            "[Replying to ${replyTo.senderName}: \"${replyTo.snippet}\"]\n$text"
        } else {
            text
        }
        val outboundPrompt = if (!voiceDirective.isNullOrBlank()) {
            "[Voice call style]\n${voiceDirective.trim()}\n\n$basePrompt"
        } else {
            basePrompt
        }
        convStore.appendMessage(
            threadId,
            TeamDotThreadItem.UserBubble(
                id = userBubbleId,
                text = text,
                timestampMs = now,
                fromVoice = fromVoice,
                replyTo = replyTo,
                attachments = uiAttachments,
            )
        )

        clearPendingCoordinatorBubble()
        val pendingId = "dot-${UUID.randomUUID()}"
        pendingCoordinatorBubbleId = pendingId
        pendingCoordinatorThreadId = threadId
        convStore.upsertMessage(
            threadId,
            TeamDotThreadItem.DotBubble(
                id = pendingId,
                text = "",
                timestampMs = now + 1L,
                isAck = false,
                groupStatus = GroupBubbleStatus.STREAMING,
                stableKey = pendingId,
            ),
            persist = false,
        )
        coordinatorTyping.value = true
        coordinatorRunning.value = true

        soloJob?.cancel()
        soloJob = scope.launch {
            var latestStreamed = ""
            try {
                val result = viewModel.teamRuntime.dotGroup.runMemberTurn(
                    roomId = threadId,
                    memberId = "solo:${activeCoordinator.name.lowercase()}",
                    kind = activeCoordinator,
                    modelId = modelId,
                    displayName = displayName,
                    initialPrompt = {
                        buildIsolatedSoloInitialPrompt(
                            threadId = threadId,
                            triggerUserId = userBubbleId,
                            userText = outboundPrompt,
                            activeCoordinator = activeCoordinator,
                            config = config,
                            enabledPool = enabledPool,
                            isComplex = desiredEffort == TeamDotEffortPolicy.EFFORT_HIGH,
                        )
                    },
                    roomPrompt = outboundPrompt,
                    reasoningEffort = resolvedEffort,
                    pureChat = config.dotWorkProfile == DotWorkProfile.PURE_CHAT,
                    soloWork = config.dotWorkProfile == DotWorkProfile.WORK,
                    attachments = payloadAttachments,
                    onSession = { sessionId ->
                        ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(appContext).register(sessionId)
                        convStore.bindBackendConversation(threadId, sessionId)
                    },
                    onText = { raw ->
                        val cleaned = cleanDotReplyText(raw)
                        if (cleaned.isNotEmpty()) {
                            latestStreamed = cleaned
                            coordinatorTyping.value = false
                            onVoiceStreamingText?.invoke(cleaned, true)
                            convStore.upsertMessage(
                                threadId,
                                TeamDotThreadItem.DotBubble(
                                    id = pendingId,
                                    text = cleaned,
                                    timestampMs = System.currentTimeMillis(),
                                    isAck = false,
                                    groupStatus = GroupBubbleStatus.STREAMING,
                                    stableKey = pendingId,
                                ),
                                persist = false,
                            )
                        }
                    },
                )
                when (result) {
                    is DotGroupTurnResult.Completed -> {
                        val finalText = cleanDotReplyText(result.text).ifEmpty { latestStreamed }
                        if (finalText.isNotEmpty()) {
                            convStore.upsertMessage(
                                threadId,
                                TeamDotThreadItem.DotBubble(
                                    id = pendingId,
                                    text = finalText,
                                    timestampMs = System.currentTimeMillis(),
                                    isAck = false,
                                    groupStatus = GroupBubbleStatus.COMPLETED,
                                    stableKey = pendingId,
                                ),
                                persist = true,
                            )
                            onVoiceStreamingText?.invoke(finalText, false)
                        } else {
                            convStore.removeMessage(threadId, pendingId, persist = false)
                            onVoiceEndedWithoutReply?.invoke()
                        }
                    }

                    is DotGroupTurnResult.Aborted -> {
                        val partial = cleanDotReplyText(result.partialText).ifEmpty { latestStreamed }
                        if (partial.isNotEmpty()) {
                            convStore.upsertMessage(
                                threadId,
                                TeamDotThreadItem.DotBubble(
                                    id = pendingId,
                                    text = partial,
                                    timestampMs = System.currentTimeMillis(),
                                    isAck = false,
                                    groupStatus = GroupBubbleStatus.ABORTED,
                                    stableKey = pendingId,
                                ),
                                persist = true,
                            )
                            onVoiceStreamingText?.invoke(partial, false)
                        } else {
                            convStore.removeMessage(threadId, pendingId, persist = false)
                            onVoiceEndedWithoutReply?.invoke()
                        }
                    }

                    is DotGroupTurnResult.Failed -> {
                        if (latestStreamed.isNotEmpty()) {
                            convStore.upsertMessage(
                                threadId,
                                TeamDotThreadItem.DotBubble(
                                    id = pendingId,
                                    text = latestStreamed,
                                    timestampMs = System.currentTimeMillis(),
                                    isAck = false,
                                    groupStatus = GroupBubbleStatus.COMPLETED,
                                    stableKey = pendingId,
                                ),
                                persist = true,
                            )
                            onVoiceStreamingText?.invoke(latestStreamed, false)
                        } else {
                            convStore.upsertMessage(
                                threadId,
                                TeamDotThreadItem.DotBubble(
                                    id = pendingId,
                                    text = result.reason.ifBlank { "Request failed." },
                                    timestampMs = System.currentTimeMillis(),
                                    isAck = false,
                                    groupStatus = GroupBubbleStatus.FAILED,
                                    errorReason = result.reason.ifBlank { null },
                                    failed = true,
                                    stableKey = pendingId,
                                ),
                                persist = true,
                            )
                            onVoiceEndedWithoutReply?.invoke()
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                if (latestStreamed.isNotEmpty()) {
                    convStore.upsertMessage(
                        threadId,
                        TeamDotThreadItem.DotBubble(
                            id = pendingId,
                            text = latestStreamed,
                            timestampMs = System.currentTimeMillis(),
                            isAck = false,
                            groupStatus = GroupBubbleStatus.ABORTED,
                            stableKey = pendingId,
                        ),
                        persist = true,
                    )
                } else {
                    convStore.removeMessage(threadId, pendingId, persist = false)
                }
                throw cancelled
            } finally {
                if (pendingCoordinatorBubbleId == pendingId) {
                    pendingCoordinatorBubbleId = null
                    pendingCoordinatorThreadId = null
                }
                coordinatorTyping.value = false
                coordinatorRunning.value = false
                soloJob = null
            }
        }
    }

    private suspend fun buildIsolatedSoloInitialPrompt(
        threadId: String,
        triggerUserId: String,
        userText: String,
        activeCoordinator: AgentKind,
        config: TeamDotConfig,
        enabledPool: Set<AgentKind>,
        isComplex: Boolean,
    ): String {
        val systemContext = buildDotSoloSystemContext(
            config = config,
            enabledPool = enabledPool.joinToString { agentDisplayName(it) },
            isComplex = isComplex,
        )
        val memory = if (AgentMemory.enabled.value && AgentMemory.canRecall(activeCoordinator)) {
            withTimeoutOrNull(1_500L) {
                MemoryBridgeClient.recall(
                    project = null,
                    message = userText,
                    scope = MemoryBridgeClient.storageScope(),
                    limit = AgentMemory.listLimit.value,
                    namespace = MemoryBridgeClient.DOT_NAMESPACE,
                )
            }?.trim()?.takeIf { it.isNotEmpty() }
        } else null

        val transcript = convStore.messagesOfThread(threadId)
        val topic = transcript.drop(transcript.indexOfLast { it is TeamDotThreadItem.TopicDivider } + 1)
        val triggerIdx = topic.indexOfFirst { it.id == triggerUserId }.let { if (it < 0) topic.size else it }
        val prior = topic.take(triggerIdx).filter { item ->
            when (item) {
                is TeamDotThreadItem.UserBubble -> item.text.isNotBlank()
                is TeamDotThreadItem.DotBubble -> !item.failed && item.text.isNotBlank() &&
                    item.groupStatus == GroupBubbleStatus.COMPLETED
                is TeamDotThreadItem.TopicDivider -> false
                is TeamDotThreadItem.SystemNotice -> false
            }
        }.takeLast(12)

        return buildString {
            appendLine(systemContext)
            if (memory != null) {
                appendLine()
                appendLine("Dot personal memory:")
                appendLine(memory)
            }
            if (prior.isNotEmpty()) {
                appendLine()
                appendLine("Recent conversation in this Dot thread:")
                var chars = 0
                for (item in prior) {
                    val line = when (item) {
                        is TeamDotThreadItem.UserBubble -> {
                            val body = item.replyTo?.let { q ->
                                "[Replying to ${q.senderName}: \"${q.snippet}\"] ${item.text.trim()}"
                            } ?: item.text.trim()
                            "User: $body"
                        }
                        is TeamDotThreadItem.DotBubble -> "Dot: ${item.text.trim()}"
                        is TeamDotThreadItem.TopicDivider, is TeamDotThreadItem.SystemNotice -> continue
                    }
                    if (chars + line.length > 4_000) break
                    appendLine(line)
                    chars += line.length
                }
            }
            appendLine()
            append(userText)
        }
    }

    fun cancelNode(node: TeamControlNode) {
        if (node.sessionId in cancelingIds.value) return
        cancelingIds.update { it + node.sessionId }
        scope.launch(Dispatchers.IO) {
            try {
                val handled = viewModel.teamRuntime.cancelChild(node.rootSessionId, node.sessionId)
                if (!handled) {
                    client.updateNodePhase(
                        sessionId = node.sessionId,
                        status = TeamControlNodeStatus.CANCEL_REQUESTED,
                    )
                }
                channel.refreshNow()
            } finally {
                cancelingIds.update { it - node.sessionId }
            }
        }
    }

    fun dismissNode(node: TeamControlNode) {
        scope.launch(Dispatchers.IO) {
            viewModel.teamRuntime.dismissRecoveredNode(node.sessionId)
        }
    }

    fun resolveApproval(sessionId: String, approved: Boolean) {
        scope.launch(Dispatchers.IO) {
            val nextStatus = if (approved) TeamControlNodeStatus.RUNNING else TeamControlNodeStatus.CANCEL_REQUESTED
            client.updateNodePhase(
                sessionId = sessionId,
                status = nextStatus,
                triggeredBy = "user",
            )
            if (!approved) {
                val target = _uiState.value.waitingApprovalNodes.firstOrNull { it.sessionId == sessionId }
                if (target != null) {
                    viewModel.teamRuntime.cancelChild(target.rootSessionId, target.sessionId)
                }
            }
            channel.refreshNow()
        }
    }

    fun holdRootMailbox() {
        val rootId = _uiState.value.rootSessionId
        scope.launch(Dispatchers.IO) {
            client.holdMailbox(rootId)
            channel.refreshNow()
        }
    }

    fun resumeRootMailbox() {
        val rootId = _uiState.value.rootSessionId
        scope.launch(Dispatchers.IO) {
            client.resumeMailbox(rootId)
            channel.refreshNow()
        }
    }

    fun flushPendingWakeups() {
        scope.launch(Dispatchers.IO) {
            val flushed = client.flushWakeups(forceAll = true)
            flushed.forEach { msg ->
                val threadId = convStore.threadIdForBackend(msg.recipientSessionId) ?: return@forEach
                if (markWakeupSeen(msg.messageId)) {
                    val human = formatCoalescedForChat(msg.body)
                    if (human.isNotBlank()) {
                        convStore.appendMessage(
                            threadId,
                            TeamDotThreadItem.DotBubble(
                                id = "wake-${msg.messageId}",
                                text = human,
                                timestampMs = msg.createdAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                            )
                        )
                    }
                }
            }
            channel.refreshNow()
        }
    }

    fun clearCurrentHistory() {
        if (activeMode() != TeamDotMode.GROUP_CHAT) return
        val threadId = convStore.activeThreadId.value
        if (threadId.isBlank()) return
        group.onTopicReset(threadId)
        convStore.clearThreadMessages(threadId)
    }

    fun resetRootState() {
        if (activeMode() == TeamDotMode.GROUP_CHAT) {
            clearCurrentHistory()
            return
        }
        val rootId = _uiState.value.rootSessionId
        val threadId = convStore.activeThreadId.value
        cancelSoloTurn(closeRoomThreadId = threadId.ifBlank { null })
        coordinatorTopicEffortByThread.remove(threadId)
        coordinatorTurnCountByThread.remove(threadId)
        coordinatorLastActiveByThread.remove(threadId)
        scope.launch(Dispatchers.IO) {
            client.closeRoot(rootId)
            convStore.clearThreadMessages(threadId)
            channel.refreshNow()
        }
    }

    fun recordCallSummary(snapshot: CascadedCallSummarySnapshot) {
        val threadId = voiceThreadId ?: return
        voiceThreadId = null
        val durationSec = ((snapshot.durationMs + 500L) / 1_000L).toInt().coerceAtLeast(1)
        val summary = buildString {
            val assistantPart = cleanDotReplyText(snapshot.lastAssistantTranscript)
            val userPart = snapshot.lastUserTranscript.trim()
            if (assistantPart.isNotEmpty()) {
                append(assistantPart)
            } else if (userPart.isNotEmpty()) {
                append(userPart)
            }
        }
        convStore.appendMessage(
            threadId,
            TeamDotThreadItem.DotBubble(
                id = "call-${UUID.randomUUID()}",
                text = summary,
                timestampMs = System.currentTimeMillis(),
                isCallSummary = true,
                callDurationSec = durationSec,
            )
        )
    }

    private fun onControlEvent(event: TeamControlEvent) {
        if (event.kind == "wakeup_batch_flushed") {
            val rootId = event.rootSessionId ?: return
            val threadId = convStore.threadIdForBackend(rootId) ?: return
            val body = event.payload.optString("body")
            val messageId = event.payload.optString("message_id").ifBlank { "${event.epoch}-${event.seq}" }
            if (body.isNotBlank() && markWakeupSeen(messageId)) {
                val human = formatCoalescedForChat(body)
                if (human.isNotBlank()) {
                    convStore.appendMessage(
                        threadId,
                        TeamDotThreadItem.DotBubble(
                            id = "wake-$messageId",
                            text = human,
                            timestampMs = event.timestampMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                        )
                    )
                }
            }
        }
    }

    private fun observeReasoningControl() {
        scope.launch {
            combine(
                prefs.config,
                viewModel.enabledAgents,
                coordinatorAgent,
            ) { cfg, enabled, coord ->
                val pool = enabled.ifEmpty { setOf(coord) }
                val agent = cfg.dotAgent?.takeIf { it in pool }
                    ?: coord.takeIf { it in pool }
                    ?: pool.first()
                val modelId = if (cfg.dotAgent == agent) cfg.dotModelId else ""
                agent to modelId
            }.distinctUntilChanged().flatMapLatest { (agent, modelId) ->
                TeamDotModelRouter.observeReasoningControl(viewModel, agent, modelId)
            }.collect { reasoningOption.value = it }
        }
    }

    private fun observeUnifiedState() {
        scope.launch {
            val controlFlow = combine(
                channel.snapshot,
                channel.connected,
                viewModel.teamRuntime.sessions,
                viewModel.enabledAgents,
                coordinatorAgent,
            ) { snap, connected, runtimeSessions, enabled, coord ->
                ControlSlice(snap, connected, runtimeSessions, enabled, coord)
            }
            val convFlow = combine(
                convStore.activeMessages,
                convStore.threads,
                convStore.activeThreadId,
            ) { messages, threads, activeThreadId ->
                ConvSlice(messages, threads, activeThreadId)
            }
            val catalogChanges = combine(AgentKind.entries.map {
                viewModel.backendRegistry.backendOf(it).availableModels
            }) { Unit }
            val extrasFlow = combine(
                prefs.config,
                reasoningOption,
                combine(sending, coordinatorTyping, coordinatorRunning) { s, t, r -> Triple(s, t, r) },
                cancelingIds,
                catalogChanges,
            ) { config, reasoning, (isSending, isTyping, isCoordRunning), canceling, _ ->
                UiExtrasSlice(config, reasoning, isSending, isTyping, isCoordRunning, canceling)
            }
            val groupStateFlow = combine(
                group.running,
                pendingAttachments,
                groupActions.isSummarizing,
            ) { running, pending, summarizing -> Triple(running, pending, summarizing) }
            combine(controlFlow, convFlow, extrasFlow, groupStateFlow) { ctrl, conv, extras, (groupRunning, pending, summarizing) ->
                projectUiState(ctrl, conv, extras, groupRunning, pending, summarizing)
            }.collect { projected ->
                _uiState.value = projected
            }
        }
    }

    private fun projectUiState(
        ctrl: ControlSlice,
        conv: ConvSlice,
        extras: UiExtrasSlice,
        groupRunning: Boolean,
        pending: List<TeamDotAttachment>,
        isSummarizingGroup: Boolean,
    ): TeamDotUiState {
        val snap = ctrl.snapshot
        val runtimeAsNodes = ctrl.runtimeSessions.map { it.toControlNode() }
        val mergedNodesById = LinkedHashMap<String, TeamControlNode>()
        snap.nodes.forEach { mergedNodesById[it.sessionId] = it }
        runtimeAsNodes.forEach { rt -> mergedNodesById.putIfAbsent(rt.sessionId, rt) }
        val boundRoots = conv.threads.firstOrNull { it.id == conv.activeThreadId }?.boundBackendConversationIds.orEmpty()
        val activeRootId = boundRoots.lastOrNull() ?: conv.activeThreadId
        val dotRoots = boundRoots + conv.activeThreadId
        val allNodes = mergedNodesById.values.filter { it.rootSessionId in dotRoots }
        val childNodes = allNodes.filter { it.depth > 0 || it.parentSessionId != null }

        val activeNodes = childNodes.filter {
            it.status == TeamControlNodeStatus.PENDING ||
                it.status == TeamControlNodeStatus.RUNNING ||
                it.status == TeamControlNodeStatus.IDLE ||
                it.status == TeamControlNodeStatus.CANCEL_REQUESTED
        }
        val waitingApproval = childNodes.filter {
            it.status == TeamControlNodeStatus.WAITING_APPROVAL ||
                it.status == TeamControlNodeStatus.WAITING_INPUT
        }
        val completed = childNodes.filter {
            it.status == TeamControlNodeStatus.COMPLETED ||
                it.status == TeamControlNodeStatus.FAILED ||
                it.status == TeamControlNodeStatus.CANCELLED
        }
        val interrupted = childNodes.filter { it.status == TeamControlNodeStatus.INTERRUPTED }

        val enabledSet = ctrl.enabledAgents.ifEmpty { setOf(ctrl.coordinator) }
        val activeCoord = extras.config.dotAgent?.takeIf { it in enabledSet }
            ?: ctrl.coordinator.takeIf { it in enabledSet }
            ?: enabledSet.first()
        val selectedModelId = if (extras.config.dotAgent == activeCoord) extras.config.dotModelId else ""
        val modelOptions = TeamDotModelRouter.collectAvailableModels(
            viewModel = viewModel,
            selectedAgent = activeCoord,
            selectedModelId = selectedModelId,
        )
        val activeModelOption = modelOptions.firstOrNull { it.selected }
            ?: modelOptions.firstOrNull { it.agentKind == activeCoord }
        val coordDisplay = activeModelOption?.displayName ?: agentDisplayName(activeCoord)

        val roster = enabledSet.map { kind ->
            val busyCount = activeNodes.count { parseAgentKindOrDefault(it.agentKind, kind) == kind }
            TeamDotRosterMember(
                agentKind = kind,
                displayName = agentDisplayName(kind),
                activeTaskCount = busyCount,
                isCoordinator = kind == activeCoord,
            )
        }

        val timeline = conv.messages.sortedBy { it.timestampMs }
        val heldCount = snap.mailbox.count { it.recipientSessionId in dotRoots && it.status == TeamControlMailboxStatus.HELD }

        val mode = conv.threads.firstOrNull { it.id == conv.activeThreadId }?.mode ?: TeamDotMode.COORDINATOR
        val groupOptions = modelOptions.filter {
            it.modelId.isNotBlank() && viewModel.teamRuntime.dotGroup.supports(it.agentKind)
        }
        return TeamDotUiState(
            mode = mode,
            groupName = extras.config.groupName,
            groupAvatarEmoji = extras.config.groupAvatarEmoji,
            ownerNickname = extras.config.ownerNickname,
            ownerAvatarEmoji = extras.config.ownerAvatarEmoji,
            groupAnnouncement = extras.config.groupAnnouncement,
            groupAnnouncementUpdatedAtMs = extras.config.groupAnnouncementUpdatedAtMs,
            pinnedMessages = extras.config.pinnedMessages,
            groupFiles = extras.config.groupFiles,
            isSummarizingGroup = isSummarizingGroup,
            groupMembers = extras.config.groupMembers,
            groupModelOptions = groupOptions,
            groupRoutingPolicy = extras.config.groupRoutingPolicy,
            maxRelayRounds = extras.config.maxRelayRounds,
            groupRunning = groupRunning,
            rootSessionId = activeRootId,
            activeThreadId = conv.activeThreadId,
            coordinatorAgent = activeCoord,
            coordinatorModelId = activeModelOption?.modelId.orEmpty(),
            coordinatorDisplayName = coordDisplay,
            modelOptions = modelOptions,
            reasoningOption = extras.reasoningOption,
            isAutoReasoning = extras.config.dotReasoningChoiceId.isBlank(),
            dotWorkProfile = extras.config.dotWorkProfile,
            dotBuiltInEnabled = extras.config.dotBuiltInEnabled,
            dotBuiltInTemplate = extras.config.dotBuiltInTemplate,
            dotChatStyle = extras.config.dotChatStyle,
            dotCustomInstructions = extras.config.dotCustomInstructions,
            pinnedModelKeys = extras.config.pinnedModelKeys,
            fastVoiceTarget = TeamDotModelRouter.resolveFastVoiceTarget(
                viewModel = viewModel,
                config = extras.config,
                fallbackAgent = activeCoord,
            ),
            roster = roster,
            timeline = timeline,
            pendingAttachments = pending,
            activeNodes = activeNodes,
            waitingApprovalNodes = waitingApproval,
            completedNodes = completed,
            interruptedNodes = interrupted,
            tasks = snap.tasks.filter { it.rootSessionId in dotRoots },
            heldMailboxCount = heldCount,
            pendingWakeupBatchCount = snap.pendingWakeups.count { it.parentSessionId in dotRoots },
            recoveryStats = snap.recovery,
            controlPlaneConnected = ctrl.connected,
            isSending = extras.isSending,
            coordinatorTyping = extras.coordinatorTyping,
            coordinatorRunning = extras.coordinatorRunning,
            cancelingNodeIds = extras.cancelingIds,
        )
    }

    private fun activeAgent(): AgentKind {
        val cfg = prefs.config.value
        val pool = viewModel.enabledAgents.value.ifEmpty { setOf(coordinatorAgent.value) }
        return cfg.dotAgent?.takeIf { it in pool }
            ?: coordinatorAgent.value.takeIf { it in pool }
            ?: pool.first()
    }

    private fun activeModelId(agent: AgentKind): String {
        val cfg = prefs.config.value
        return if (cfg.dotAgent == null || cfg.dotAgent == agent) cfg.dotModelId else ""
    }

    private data class ControlSlice(
        val snapshot: TeamControlSnapshot,
        val connected: Boolean,
        val runtimeSessions: List<TeamSessionNode>,
        val enabledAgents: Set<AgentKind>,
        val coordinator: AgentKind,
    )

    private data class ConvSlice(
        val messages: List<TeamDotThreadItem>,
        val threads: List<TeamDotThreadMeta>,
        val activeThreadId: String,
    )

    private data class UiExtrasSlice(
        val config: TeamDotConfig,
        val reasoningOption: TeamDotReasoningOption?,
        val isSending: Boolean,
        val coordinatorTyping: Boolean,
        val coordinatorRunning: Boolean,
        val cancelingIds: Set<String>,
    )

    companion object {
        private const val COORDINATOR_IDLE_ROTATE_MS = 45L * 60L * 1_000L
        private const val COORDINATOR_MAX_TURNS = 24
        private const val MAX_ATTACHMENT_BYTES = 50L * 1024L * 1024L
    }
}

@Composable
internal fun rememberTeamDotController(
    viewModel: ChatViewModel,
): TeamDotController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller = remember(viewModel) {
        TeamDotController(
            appContext = context.applicationContext,
            viewModel = viewModel,
            scope = scope,
        )
    }
    DisposableEffect(controller) {
        onDispose { controller.dispose() }
    }
    return controller
}



private val DOT_INTERNAL_HEADER_LINE = Regex("(?m)^\\[(?:Dot IM Chat \\||Team Child Update\\])[^\\n]*\\n?")
private val DOT_TRAILING_CONTROL_MARKER = Regex("\\s*\\[(?:PASS|DONE)\\][.。!！]*\\s*$", RegexOption.IGNORE_CASE)

private fun cleanDotReplyText(raw: String): String {
    val trimmed = dotVisibleReply(raw).trim()
    if (trimmed.isEmpty()) return ""
    return trimmed
        .replace(DOT_INTERNAL_HEADER_LINE, "")
        .let { text ->
            if ("<!--" in text) text else text
                .replace(Regex("^```[a-zA-Z0-9_-]*\\n?"), "")
                .replace(Regex("\\n?```$"), "")
        }
        .replace(DOT_TRAILING_CONTROL_MARKER, "")
        .trim()
}

private fun formatCoalescedForChat(raw: String): String {
    val lines = dotVisibleReply(raw).lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("[Team Child Update]") }
    return lines.joinToString("\n").trim()
}

private fun TeamSessionNode.toControlNode(): TeamControlNode = TeamControlNode(
    sessionId = sessionId,
    rootSessionId = rootSessionId,
    parentSessionId = parentSessionId,
    depth = depth,
    profileId = profileId,
    agentKind = agentKind.name,
    modelId = modelId,
    title = title,
    status = when (status) {
        TeamSessionStatus.PENDING -> TeamControlNodeStatus.PENDING
        TeamSessionStatus.RUNNING -> TeamControlNodeStatus.RUNNING
        TeamSessionStatus.IDLE -> TeamControlNodeStatus.IDLE
        TeamSessionStatus.WAITING_APPROVAL -> TeamControlNodeStatus.WAITING_APPROVAL
        TeamSessionStatus.WAITING_INPUT -> TeamControlNodeStatus.WAITING_INPUT
        TeamSessionStatus.COMPLETED -> TeamControlNodeStatus.COMPLETED
        TeamSessionStatus.FAILED -> TeamControlNodeStatus.FAILED
        TeamSessionStatus.CANCEL_REQUESTED -> TeamControlNodeStatus.CANCEL_REQUESTED
        TeamSessionStatus.CANCELLED -> TeamControlNodeStatus.CANCELLED
        TeamSessionStatus.REJECTED -> TeamControlNodeStatus.CANCELLED
        TeamSessionStatus.UNCONFIRMED -> TeamControlNodeStatus.INTERRUPTED
    },
    turnCount = turnCount,
    readOnly = readOnly,
    worktreePath = worktreePath,
    bindingEpoch = "",
    lastSummary = this.lastSummary,
    capabilities = TeamControlCapabilities(),
    checkpoints = emptyList(),
    lastTriggeredBy = null,
    lastHeartbeatMs = updatedAtMs,
    createdAtMs = createdAtMs,
    updatedAtMs = updatedAtMs,
)
