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
import kotlinx.coroutines.CoroutineStart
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


private const val COORDINATOR_IDLE_ROTATE_MS = 45L * 60L * 1_000L
private const val COORDINATOR_MAX_TURNS = 24
private const val MAX_ATTACHMENT_BYTES = 50L * 1024L * 1024L

internal fun TeamDotController.addAttachmentsFromUris(uris: List<Uri>) {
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

internal fun TeamDotController.removePendingAttachment(id: String) {
    pendingUploadJobs.remove(id)?.cancel()
    pendingAttachments.update { list -> list.filterNot { it.id == id } }
    val payload = pendingPayloads.remove(id)
    if (payload != null) {
        scope.launch(Dispatchers.IO) {
            runCatching { AttachedFiles.discardLocal(appContext, payload) }
        }
    }
}

internal fun TeamDotController.clearPendingAttachments(discardBlobs: Boolean) {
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

private suspend fun TeamDotController.stageAttachmentFromUri(attId: String, uri: Uri): StagedDotAttachment? {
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

internal fun TeamDotController.sendMessage(rawText: String, fromVoice: Boolean = false, replyTo: TeamDotReplyRef? = null) {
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

internal fun TeamDotController.sendIsolatedSoloTurn(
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
    val scheduling = if (voiceDirective == null && text.isNotBlank()) {
        dotScheduleContext(appContext, activeCoordinator, userBubbleId)
    } else null

    val basePrompt = if (replyTo != null) {
        "[Replying to ${replyTo.senderName}: \"${replyTo.snippet}\"]\n$text"
    } else {
        text
    }
    val outboundPrompt = if (scheduling != null) {
        scheduling.prompt(basePrompt, now)
    } else if (!voiceDirective.isNullOrBlank()) {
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
    val job = scope.launch(start = CoroutineStart.LAZY) {
        var latestStreamed = ""
        val soloCoalescer = StreamBatchCoalescer<String, String>(
            scope = scope,
            intervalMs = STREAM_COALESCE_INTERVAL_MS,
            onFlush = { batch ->
                val (_, text) = batch.lastOrNull() ?: return@StreamBatchCoalescer
                coordinatorTyping.value = false
                onVoiceStreamingText?.invoke(text, true)
                convStore.upsertMessage(
                    threadId,
                    TeamDotThreadItem.DotBubble(
                        id = pendingId,
                        text = text,
                        timestampMs = System.currentTimeMillis(),
                        isAck = false,
                        groupStatus = GroupBubbleStatus.STREAMING,
                        stableKey = pendingId,
                    ),
                    persist = false,
                )
            },
        )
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
                        userText = basePrompt,
                        outboundPrompt = outboundPrompt,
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
                    val cleaned = if (scheduling != null && isDotScheduleReply(raw, streaming = true)) {
                        ""
                    } else cleanDotReplyText(raw)
                    if (cleaned.isNotEmpty()) {
                        latestStreamed = cleaned
                        soloCoalescer.enqueue(pendingId, cleaned)
                    }
                },
            )
            soloCoalescer.flushNow()
            when (result) {
                is DotGroupTurnResult.Completed -> {
                    var awaitingScheduleConfirmation = false
                    val finalText = if (scheduling != null && isDotScheduleReply(result.text)) {
                        val draft = parseDotScheduleReply(result.text, scheduling, System.currentTimeMillis())
                        if (draft == null || convStore.activeThreadId.value != threadId ||
                            !scheduleProposal.compareAndSet(null, DotScheduleProposal(scheduling, draft, threadId, pendingId))) {
                            appContext.getString(ai.antigem.core.resources.R.string.team_dot_schedule_invalid)
                        } else {
                            awaitingScheduleConfirmation = true
                            appContext.getString(ai.antigem.core.resources.R.string.team_dot_schedule_pending, draft.task.name)
                        }
                    } else cleanDotReplyText(result.text).ifEmpty { latestStreamed }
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
                            persist = !awaitingScheduleConfirmation,
                        )
                        onVoiceStreamingText?.invoke(finalText, false)
                    } else {
                        convStore.removeMessage(threadId, pendingId, persist = false)
                        onVoiceEndedWithoutReply?.invoke()
                    }
                }

                is DotGroupTurnResult.Aborted -> {
                    val partial = if (scheduling != null && isDotScheduleReply(result.partialText, streaming = true)) {
                        latestStreamed
                    } else cleanDotReplyText(result.partialText).ifEmpty { latestStreamed }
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
            soloCoalescer.cancel()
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
            soloCoalescer.cancel()
            // An interrupted native turn can finish cleanup after its replacement has started.
            if (soloJob === coroutineContext[Job]) {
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
    soloJob = job
    job.start()
}

private suspend fun TeamDotController.buildIsolatedSoloInitialPrompt(
    threadId: String,
    triggerUserId: String,
    userText: String,
    outboundPrompt: String,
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
        append(outboundPrompt)
    }
}
