package com.agclio.ui.team

import com.agclio.core.voice.CascadedCallSummarySnapshot
import com.agclio.core.voice.VoiceSettings
import com.agclio.data.agent.AgentChatOptionsBackend
import com.agclio.data.agent.team.DotGroupTurnResult
import com.agclio.data.agent.team.DotNativeAssistantMessage
import com.agclio.data.agent.team.TeamSessionNode
import com.agclio.data.agent.team.DotPersonalMemoryInput
import com.agclio.data.agent.team.TeamSessionStatus
import com.agclio.data.local.TeamControlCapabilities
import com.agclio.data.local.TeamControlEvent
import com.agclio.data.local.TeamControlMailboxStatus
import com.agclio.data.local.TeamControlNode
import com.agclio.data.local.TeamControlNodeStatus
import com.agclio.data.local.TeamControlSnapshot
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import com.agclio.ui.chat.ChatViewModel
import android.content.Context
import com.agclio.data.files.AttachedFiles
import com.agclio.data.files.FileExplorerApi
import com.agclio.data.files.ImageShrinker
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.core.video.AssetKind
import com.agclio.core.video.VideoRoomMediaImporter
import kotlinx.coroutines.sync.withLock
import com.agclio.data.local.RustPublicServices
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.ChatAttachment
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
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
import kotlinx.coroutines.ensureActive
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
import com.agclio.ui.chat.SendMessageResult
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap


private const val MAX_ATTACHMENT_BYTES = 50L * 1024L * 1024L

internal data class TeamDotAttachmentDraft(
    val attachments: List<TeamDotAttachment>,
    val payloads: Map<String, ChatAttachment>,
) {
    companion object {
        fun capture(attachments: List<TeamDotAttachment>, payloads: Map<String, ChatAttachment>): TeamDotAttachmentDraft {
            val ready = attachments.filterNot { it.isUploading }
            return TeamDotAttachmentDraft(ready, ready.mapNotNull { item ->
                payloads[item.id]?.let { item.id to it }
            }.toMap())
        }
    }
}

/** Keep completed local drafts in their original room. In-flight staging is
 * cancelled on a switch (generation also rejects a late A → B → A result). */
internal fun TeamDotController.switchPendingAttachmentRoom(roomId: String) {
    if (pendingAttachmentRoomId == roomId) return
    pendingAttachmentGeneration++
    val saved = TeamDotAttachmentDraft.capture(pendingAttachments.value, pendingPayloads)
    if (saved.attachments.isNotEmpty()) roomAttachmentDrafts[pendingAttachmentRoomId] = saved
    else roomAttachmentDrafts.remove(pendingAttachmentRoomId)
    val cancelled = pendingUploadJobs.isNotEmpty()
    // Cancel only imports; completed draft blobs remain owned by their room.
    clearPendingAttachments(discardBlobs = false)
    pendingAttachmentRoomId = roomId
    roomAttachmentDrafts.remove(roomId)?.let { restored ->
        pendingPayloads.putAll(restored.payloads)
        pendingAttachments.value = restored.attachments
    }
    if (cancelled) AppToastHelper.showToast(
        appContext.getString(com.agclio.core.resources.R.string.team_dot_import_cancelled_room_changed),
        ChatToastType.ERROR,
    )
}

internal fun TeamDotController.addAttachmentsFromUris(uris: List<Uri>) {
    if (uris.isEmpty()) return
    if (AuthPreferences.isRemoteEndpoint()) {
        AppToastHelper.showToast(
            appContext.getString(com.agclio.core.resources.R.string.team_dot_remote_unsupported),
            ChatToastType.ERROR,
        )
        return
    }
    val originThreadId = convStore.activeThreadId.value
    switchPendingAttachmentRoom(originThreadId)
    val originGeneration = pendingAttachmentGeneration
    val originProfile = AgentPersistentStorage.activeProfile(appContext)
    val originRuntime = RuntimeEnvironments.current(appContext).id
    val originThread = convStore.threads.value.firstOrNull { it.id == originThreadId }
    val videoRoom = isVideoWorkRoom(originThread?.mode ?: activeMode(), prefs.config.value.forRoomProjection(originThread))
    fun stillCurrent() = pendingAttachmentGeneration == originGeneration &&
        convStore.activeThreadId.value == originThreadId &&
        AgentPersistentStorage.activeProfile(appContext) == originProfile &&
        RuntimeEnvironments.current(appContext).id == originRuntime
    var previousImport: Job? = null
    uris.forEach { uri ->
        val attId = "dot-att-${UUID.randomUUID()}"
        val predecessor = previousImport
        if (videoRoom) {
            pendingAttachments.update { it + TeamDotAttachment(attId, uri.lastPathSegment ?: "素材",
                localUri = uri.toString(), isUploading = true, progress = 0f) }
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val stagedList = if (videoRoom) {
                    predecessor?.join()
                    videoAttachmentMutex.withLock {
                        if (!stillCurrent()) return@withLock emptyList()
                        withContext(Dispatchers.IO) {
                            stageAttachmentFromUri(attId, uri, originThreadId, originProfile, ::stillCurrent)
                        }
                    }
                } else withContext(Dispatchers.IO) { stageAttachmentFromUri(attId, uri) }
                if (stagedList.isEmpty()) {
                    pendingAttachments.update { list -> list.filterNot { it.id == attId } }
                    if (!stillCurrent()) return@launch
                    AppToastHelper.showToast(
                        appContext.getString(com.agclio.core.resources.R.string.team_dot_attach_read_failed),
                        ChatToastType.ERROR,
                    )
                    return@launch
                }
                if (!stillCurrent()) {
                    pendingAttachments.update { list -> list.filterNot { it.id == attId } }
                    withContext(Dispatchers.IO) {
                        stagedList.forEach { staged -> staged.payload?.let { AttachedFiles.discardLocal(appContext, it) } }
                    }
                    return@launch
                }
                val newIds = hashSetOf(attId)
                stagedList.forEach { staged ->
                    staged.payload?.let { pendingPayloads[staged.ui.id] = it }
                    newIds.add(staged.ui.id)
                }
                pendingAttachments.update { list -> list.filterNot { it.id in newIds } + stagedList.map { it.ui } }
            } catch (e: CancellationException) {
                pendingAttachments.update { list -> list.filterNot { it.id == attId } }
                throw e
            } catch (e: Exception) {
                pendingAttachments.update { list -> list.filterNot { it.id == attId } }
                pendingPayloads.remove(attId)
                AppToastHelper.showToast(
                    e.message?.takeIf { it.isNotBlank() }
                        ?: appContext.getString(com.agclio.core.resources.R.string.team_dot_attach_read_failed),
                    ChatToastType.ERROR,
                )
            } finally {
                pendingUploadJobs.remove(attId)
            }
        }
        pendingUploadJobs[attId] = job
        if (videoRoom) previousImport = job
        job.start()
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
    val payload: ChatAttachment?,
)

private suspend fun TeamDotController.stageAttachmentFromUri(
    attId: String, uri: Uri, videoRoomId: String? = null, videoProfile: String? = null,
    stillCurrent: () -> Boolean = { true },
): List<StagedDotAttachment> {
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
    val mimeType = AttachedFiles.effectiveMime(fileName, resolver.getType(uri))

    if (videoRoomId != null && videoProfile != null) {
        val existing = currentVideoProject(videoRoomId, videoProfile)
        val kind = when {
            mimeType.startsWith("video/") -> AssetKind.VIDEO
            mimeType.startsWith("audio/") && existing != null -> AssetKind.AUDIO
            else -> null
        }
        if (kind != null) {
            val placeholder = TeamDotAttachment(id = attId, name = fileName, localUri = uri.toString(),
                size = fileSize.coerceAtLeast(0), mimeType = mimeType, isUploading = true, progress = 0f)
            pendingAttachments.update { list -> list.filterNot { it.id == attId } + placeholder }
            check(stillCurrent()) { "视频工作组已切换，请重新选择素材。" }
            val registered = VideoRoomMediaImporter(appContext).register(uri, kind, fileName, existing?.planId,
                attId.removePrefix("dot-att-"), videoProfile)
            check(stillCurrent()) { "视频工作组已切换，请重新选择素材。" }
            registered.warning?.let { AppToastHelper.showToast(it, ChatToastType.INFO) }
            val receipt = DotVideoAssetRef(videoRoomId, registered.profile, registered.planId, registered.assetId, registered.version)
            // Keep the exact current project in memory until the receipt is published.
            selectedVideoProject.value = DotVideoProjectRef(videoRoomId, registered.profile, registered.planId)
            return listOf(StagedDotAttachment(placeholder.copy(localUri = registered.previewUri,
                isUploading = false, progress = 1f, videoAsset = receipt), payload = null))
        }
    }

    if (fileSize > MAX_ATTACHMENT_BYTES) {
        throw java.io.IOException(appContext.getString(com.agclio.core.resources.R.string.team_dot_attach_too_large))
    }

    if (mimeType.startsWith("image/")) {
        val shrunkList = ImageShrinker.fromUriBatch(appContext, uri, mimeType, fileSize)
        if (shrunkList.isNotEmpty()) {
            val tiled = shrunkList.size > 1
            return shrunkList.mapIndexed { idx, shrunk ->
                val itemId = if (idx == 0) attId else "dot-att-${UUID.randomUUID()}"
                val shrunkName = ImageShrinker.nameForTile(fileName, shrunk, idx, shrunkList.size)
                val base = ChatAttachment(
                    id = itemId,
                    name = shrunkName,
                    path = "",
                    isImage = true,
                    localUri = if (tiled) null else uri.toString(),
                    size = shrunk.bytes.size.toLong(),
                    mimeType = shrunk.mimeType,
                    base64 = Base64.encodeToString(shrunk.bytes, Base64.NO_WRAP),
                )
                val saved = if (tiled) {
                    AttachedFiles.saveLocal(appContext, base, shrunk.bytes.inputStream(), originalName = shrunkName, maxBytes = MAX_ATTACHMENT_BYTES)
                } else {
                    resolver.openInputStream(uri)?.use { stream ->
                        AttachedFiles.saveLocal(appContext, base, stream, originalName = shrunkName, maxBytes = MAX_ATTACHMENT_BYTES)
                    } ?: AttachedFiles.saveLocal(appContext, base, shrunk.bytes.inputStream(), originalName = shrunkName, maxBytes = MAX_ATTACHMENT_BYTES)
                }
                StagedDotAttachment(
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
            return listOf(
                StagedDotAttachment(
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
    } ?: return emptyList()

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
        }.onFailure { if (it is CancellationException) throw it }
    }
    val candidate = savedLocal.copy(
        path = uploadedPath,
        reference = uploadedPath.isNotBlank(),
    )
    // Only show a ready attachment when a native payload or the actual upload exists.
    // A content URI is host-owned and cannot serve as a CLI path.
    val finalPayload = if (uploadedPath.isNotBlank()) candidate else
        AttachedFiles.nativeMediaForSend(appContext, listOf(candidate)).single()
    if (finalPayload.path.isBlank() && finalPayload.base64.isNullOrBlank()) {
        AttachedFiles.discardLocal(appContext, savedLocal)
        return emptyList()
    }
    return listOf(
        StagedDotAttachment(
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
    )
}

internal fun TeamDotController.sendMessage(rawText: String, fromVoice: Boolean = false, replyTo: TeamDotReplyRef? = null) {
    val text = rawText.trim()
    switchPendingAttachmentRoom(convStore.activeThreadId.value)
    val currentPending = pendingAttachments.value
    if (currentPending.any { it.isUploading }) return
    if (text.isEmpty() && currentPending.isEmpty()) return
    val snapshotUi = currentPending
    val snapshotPayloads = snapshotUi.mapNotNull { pendingPayloads[it.id] }
    val roomId = convStore.activeThreadId.value
    val thread = convStore.threads.value.firstOrNull { it.id == roomId }
    val config = prefs.config.value.forRoomProjection(thread)
    val profile = AgentPersistentStorage.activeProfile(appContext)
    if (snapshotUi.any { it.videoAsset?.let { ref ->
                !isVideoWorkRoom(activeMode(), config) || ref.roomId != roomId || ref.profile != profile
            } == true }) {
        AppToastHelper.showToast("视频素材属于原视频工作组，请返回原工作组发送或移除。", ChatToastType.ERROR)
        return
    }
    if (activeMode() == TeamDotMode.GROUP_CHAT) {
        // Freeze the saved room roster, not the current provider/catalog visibility.
        // The native adapter reports a failed attempt if a member cannot actually run.
        val members = config.groupMembers
        if (members.size < 2) return
        clearPendingAttachments(discardBlobs = false)
        val user = TeamDotThreadItem.UserBubble(
            id = "user-${UUID.randomUUID()}",
            text = text,
            timestampMs = System.currentTimeMillis(),
            replyTo = replyTo,
            attachments = snapshotUi,
        )
        browserRoom()?.takeIf { it.room == roomId }?.let { room ->
            com.agclio.ui.components.NativeBrowserSessions.onUserTurnStarted(
                ownerMatches = { owner -> viewModel.teamRuntime.dotGroup.ownsBrowserSession(room.room, owner, room.members) },
            )
        }
        group.submit(roomId, user, config, members, snapshotPayloads)
        return
    }
    val activeCoordinator = activeAgent()
    val threadId = convStore.activeThreadId.value.ifBlank {
        convStore.ensureModeStream(TeamDotMode.COORDINATOR).id
    }
    val now = System.currentTimeMillis()

    // Dot IM always runs strictly inside its isolated headless DotGroupRuntime session and
    // never borrows or mutates the main Workspace ChatViewModel conversation.
    if (!usesIsolatedSoloRuntime(activeCoordinator)) {
        convStore.appendMessage(
            threadId,
            TeamDotThreadItem.DotBubble(
                id = "err-${UUID.randomUUID()}",
                text = appContext.getString(com.agclio.core.resources.R.string.team_dot_remote_unsupported),
                timestampMs = now,
            )
        )
        return
    }
    clearPendingAttachments(discardBlobs = false)
    val previous = soloJob
    if (previous != null && previous.isActive && pendingCoordinatorThreadId == threadId && soloVoiceMemberId == null) {
        val bubbleId = "user-${UUID.randomUUID()}"
        convStore.appendMessage(threadId, TeamDotThreadItem.UserBubble(bubbleId, text, now,
            fromVoice = fromVoice, replyTo = replyTo, attachments = snapshotUi))
        val supplementText = if (replyTo == null) text else "[Replying to ${replyTo.senderName}: \"${replyTo.snippet}\"]\n$text"
        scope.launch {
            val result = viewModel.teamRuntime.dotGroup.supplementActiveMember(
                threadId, dotSoloMemberId(activeCoordinator, null), supplementText, snapshotPayloads)
            when (result) {
                is DotGroupTurnResult.SupplementAccepted -> Unit
                null -> {
                    soloSupplementMutex.withLock {
                        previous.join()
                        while (pendingCoordinatorThreadId == threadId && soloJob?.isActive == true) soloJob?.join()
                        // Never replace another room's active turn or replay a native send.
                        if (convStore.activeThreadId.value == threadId && soloJob == null) {
                            sendIsolatedSoloTurn(threadId, activeCoordinator, text, fromVoice, replyTo, now,
                                snapshotUi, snapshotPayloads, checkRotation = true, existingUserBubbleId = bubbleId)
                        } else {
                            convStore.appendMessage(threadId, TeamDotThreadItem.SystemNotice("dot-supplement-$bubbleId",
                                System.currentTimeMillis(), appContext.getString(com.agclio.core.resources.R.string.team_dot_group_dispatch_unknown)))
                        }
                    }
                }
                else -> convStore.appendMessage(threadId, TeamDotThreadItem.SystemNotice("dot-supplement-$bubbleId",
                    System.currentTimeMillis(), (result as? DotGroupTurnResult.Failed)?.reason
                        ?: appContext.getString(com.agclio.core.resources.R.string.team_dot_group_dispatch_unknown)))
            }
        }
        return
    }
    browserRoom()?.takeIf { it.room == threadId }?.let { room ->
        com.agclio.ui.components.NativeBrowserSessions.onUserTurnStarted(
            ownerMatches = { owner -> viewModel.teamRuntime.dotGroup.ownsBrowserSession(room.room, owner, room.members) },
        )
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
        checkRotation = true,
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
    voiceCall: TeamDotVoiceCallOwner? = null,
    voiceSettings: VoiceSettings? = null,
    checkRotation: Boolean = false,
    existingUserBubbleId: String? = null,
    onVoiceStreamingText: ((String, Boolean) -> Unit)? = null,
    onVoiceEndedWithoutReply: (() -> Unit)? = null,
) {
    if (voiceCall == null) coordinatorAgent.value = activeCoordinator
    val config = prefs.config.value.let { current ->
        current.copy(dotWorkProfile = voiceCall?.workProfile ?: current.soloWorkProfile)
    }
    val enabledPool = viewModel.enabledAgents.value.ifEmpty { setOf(activeCoordinator) }
    val modelId = voiceCall?.modelId ?: activeModelId(activeCoordinator).ifBlank { _uiState.value.coordinatorModelId }
    val displayName = voiceCall?.displayName ?: _uiState.value.coordinatorDisplayName
    val userBubbleId = existingUserBubbleId ?: "user-${UUID.randomUUID()}"
    val scheduling = if (voiceCall == null && voiceDirective == null && text.isNotBlank()) {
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
    if (existingUserBubbleId == null) convStore.appendMessage(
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
        val turnJob = coroutineContext[Job]
        val member = GroupMemberConfig(
            memberId = dotSoloMemberId(activeCoordinator, voiceCall),
            agentKind = activeCoordinator,
            modelId = modelId,
            displayName = displayName,
            mentionHandle = "",
        )
        var lastVisibleReply = ""
        val voiceReplies = voiceCall?.let { DotVoiceReplyProjection(it.profile) }
        val existingPublicIds = completedDotMessageIds(convStore.messagesOfThread(threadId))
        val nativeMessages = DotNativeMessagePublication(threadId, member.memberId,
            TeamDotThreadItem.DotBubble(id = pendingId, text = "", timestampMs = now + 1L),
            put = { bubble, persist -> convStore.upsertMessage(threadId, bubble, persist) },
            remove = { id -> convStore.removeMessage(threadId, id, persist = true) },
            onPublicMessageCompleted = { bubble ->
                DotMessageNotifications.publish(appContext, convStore.threads.value.firstOrNull { it.id == threadId }, bubble,
                    alreadyPublished = bubble.id in existingPublicIds)
            })
        fun ownsTurn() = soloJob === turnJob && pendingCoordinatorBubbleId == pendingId &&
            (voiceCall == null || voiceCallOwner === voiceCall)
        try {
            val voiceDirectory = voiceCall?.let { resolveVoiceReasoningDirectory(it) }
            val projected = RustTeamDotContext.solo(
                context = appContext,
                transcript = convStore.messagesOfThread(threadId),
                triggerId = userBubbleId,
                text = text,
                roomId = threadId,
                rootIds = convStore.threads.value.firstOrNull { it.id == threadId }?.boundTeamRootIds.orEmpty(),
                nowMs = now,
                checkRotation = checkRotation,
                voiceCallId = voiceCall?.id,
                manualEffort = dotTurnManualEffort(config.dotReasoningChoiceId, voiceSettings, voiceDirectory),
            )
            val result = if (projected == null) {
                DotGroupTurnResult.Failed(null, appContext.getString(com.agclio.core.resources.R.string.team_dot_status_offline))
            } else {
                if (soloJob !== coroutineContext[Job] || (voiceCall != null && !ownsTurn())) return@launch
                viewModel.teamRuntime.dotGroup.runMemberTurn(
                    roomId = threadId,
                    memberId = member.memberId,
                    kind = activeCoordinator,
                    modelId = modelId,
                    displayName = displayName,
                    initialPrompt = {
                        buildIsolatedSoloInitialPrompt(
                            history = projected.history,
                            outboundPrompt = outboundPrompt,
                            config = config,
                            enabledPool = enabledPool,
                            isComplex = projected.complex,
                        )
                    },
                    roomPrompt = outboundPrompt,
                    reasoningEffort = projected.effort,
                    pureChat = config.dotWorkProfile == DotWorkProfile.PURE_CHAT,
                    soloWork = config.dotWorkProfile == DotWorkProfile.WORK,
                    personalMemory = convStore.threads.value.firstOrNull { it.id == threadId && it.mode == TeamDotMode.COORDINATOR }
                        ?.memoryDomain(config.dotWorkProfile)?.let { DotPersonalMemoryInput(userBubbleId, text, threadId, it) },
                    attachments = payloadAttachments,
                    onSession = { sessionId ->
                        if (ownsTurn()) voiceReplies?.bindSession(sessionId)
                        com.agclio.data.agent.team.DotIsolatedSessionRegistry.get(appContext).register(sessionId)
                        convStore.bindBackendConversation(threadId, sessionId)
                    },
                    onTeamRoot = { rootId -> convStore.bindTeamRoot(threadId,rootId) },
                    onReplyObserved = { reply ->
                        val visible = TeamDotGroupProtocol.sanitizeStreamingText(cleanDotReplyText(reply, streaming = true))
                        if (ownsTurn() && reply.isEmpty() && nativeMessages.hasItems() && lastVisibleReply.isNotEmpty()) {
                            lastVisibleReply = ""
                            convStore.updateGroupReply(threadId, TeamDotThreadItem.DotBubble(
                                id = pendingId, text = "", timestampMs = now + 1L,
                                groupStatus = GroupBubbleStatus.STREAMING, stableKey = pendingId), persist = false)
                        }
                        if (ownsTurn() && visible.isNotBlank()) {
                            coordinatorTyping.value = false
                            if (config.dotWorkProfile == DotWorkProfile.WORK && voiceCall == null &&
                                visible != lastVisibleReply &&
                                !(scheduling != null && isDotScheduleReply(reply, streaming = true))) {
                                lastVisibleReply = visible
                                convStore.updateGroupReply(
                                    threadId,
                                    TeamDotThreadItem.DotBubble(
                                        id = pendingId,
                                        text = visible,
                                        timestampMs = now + 1L,
                                        isAck = false,
                                        groupStatus = GroupBubbleStatus.STREAMING,
                                        stableKey = pendingId,
                                    ),
                                    persist = false,
                                )
                            }
                        }
                    },
                    nativeAssistantObservationOnly = voiceReplies != null,
                    onNativeAssistant = when {
                        voiceReplies != null -> { item: DotNativeAssistantMessage ->
                            if (ownsTurn()) {
                                val visible = TeamDotGroupProtocol.sanitizeStreamingText(
                                    cleanDotReplyText(item.text, streaming = item.streaming))
                                voiceReplies.observe(item, visible)?.let { text ->
                                    coordinatorTyping.value = false
                                    onVoiceStreamingText?.invoke(text, true)
                                }
                            }
                        }
                        config.dotWorkProfile == DotWorkProfile.WORK -> { item: DotNativeAssistantMessage ->
                            if (ownsTurn()) {
                                val visible = TeamDotGroupProtocol.sanitizeStreamingText(cleanDotReplyText(item.text, streaming = item.streaming))
                                if (visible.isNotBlank()) coordinatorTyping.value = false
                                nativeMessages.observe(item, visible.takeUnless {
                                    scheduling != null && isDotScheduleReply(item.text, streaming = item.streaming)
                                }.orEmpty())
                            }
                        }
                        else -> null
                    },
                    onExecution = if (config.dotWorkProfile == DotWorkProfile.WORK) { state ->
                        if (ownsTurn()) {
                            group.publishExecution(pendingId, GroupExecutionPublication(threadId, member, state))
                            if (state.tools.isNotEmpty()) coordinatorTyping.value = false
                        }
                    } else null,
                )
            }
            coroutineContext.ensureActive()
            if (voiceCall != null && !ownsTurn()) return@launch
            when (result) {
                is DotGroupTurnResult.SupplementAccepted -> Unit
                is DotGroupTurnResult.Completed -> {
                    var awaitingScheduleConfirmation = false
                    val finalText = if (scheduling != null && isDotScheduleReply(result.text)) {
                        val draft = parseDotScheduleReply(result.text, scheduling, System.currentTimeMillis())
                        if (draft == null || convStore.activeThreadId.value != threadId ||
                            !scheduleProposal.compareAndSet(null, DotScheduleProposal(scheduling, draft, threadId, pendingId))) {
                            appContext.getString(com.agclio.core.resources.R.string.team_dot_schedule_invalid)
                        } else {
                            awaitingScheduleConfirmation = true
                            appContext.getString(com.agclio.core.resources.R.string.team_dot_schedule_pending, draft.task.name)
                        }
                    } else cleanDotReplyText(result.text)
                    if (finalText.isNotEmpty()) {
                        // Schedule controls retain the existing pending ID used by their proposal.
                        if (scheduling != null && isDotScheduleReply(result.text)) nativeMessages.discardFinal()
                        val finalBubble = nativeMessages.finalize(TeamDotThreadItem.DotBubble(
                                id = pendingId,
                                text = finalText,
                                timestampMs = System.currentTimeMillis(),
                                isAck = false,
                                groupStatus = GroupBubbleStatus.COMPLETED,
                                stableKey = pendingId,
                                executionTools = group.executions.value[pendingId]?.state?.tools.orEmpty(),
                                soloContextReceipt = projected?.receipt?.put("nativeSessionId", result.sessionId)
                                    ?.put("completedAtMs", System.currentTimeMillis())
                                    ?.apply { voiceCall?.id?.let { put("voiceCallId", it) } }?.toString(),
                            ))
                        if (finalBubble.id != pendingId) {
                            if (lastVisibleReply.isNotBlank()) convStore.upsertMessage(threadId, TeamDotThreadItem.DotBubble(
                                id = pendingId, text = lastVisibleReply, timestampMs = now + 1L,
                                groupStatus = GroupBubbleStatus.COMPLETED, stableKey = pendingId), persist = true)
                            else convStore.removeMessage(threadId, pendingId, persist = true)
                        }
                        convStore.upsertMessage(threadId, finalBubble, persist = !awaitingScheduleConfirmation)
                        if (!awaitingScheduleConfirmation && voiceCall == null &&
                            !(scheduling != null && isDotScheduleReply(result.text))) {
                            DotMessageNotifications.publish(appContext, convStore.threads.value.firstOrNull { it.id == threadId }, finalBubble,
                                alreadyPublished = finalBubble.id in existingPublicIds)
                        }
                        onVoiceStreamingText?.invoke(
                            voiceReplies?.complete(TeamDotGroupProtocol.sanitizeStreamingText(finalText)) ?: finalText,
                            false,
                        )
                    } else {
                        convStore.upsertMessage(
                            threadId,
                            TeamDotThreadItem.DotBubble(
                                id = pendingId,
                                text = "",
                                timestampMs = System.currentTimeMillis(),
                                groupStatus = GroupBubbleStatus.FAILED,
                                errorReason = appContext.getString(com.agclio.core.resources.R.string.team_dot_group_member_unavailable),
                                failed = true,
                                stableKey = pendingId,
                            ),
                            persist = true,
                        )
                        onVoiceEndedWithoutReply?.invoke()
                    }
                }

                is DotGroupTurnResult.Aborted -> {
                    convStore.removeMessage(threadId, pendingId, persist = false)
                    onVoiceEndedWithoutReply?.invoke()
                }

                is DotGroupTurnResult.Failed -> {
                    convStore.upsertMessage(
                        threadId,
                        TeamDotThreadItem.DotBubble(
                            id = pendingId,
                            text = "",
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
        } catch (cancelled: CancellationException) {
            convStore.removeMessage(threadId, pendingId, persist = false)
            throw cancelled
        } finally {
            nativeMessages.preserveInterrupted()
            group.clearExecution(pendingId)
            // An interrupted native turn can finish cleanup after its replacement has started.
            if (soloJob === coroutineContext[Job]) {
                if (pendingCoordinatorBubbleId == pendingId) {
                    pendingCoordinatorBubbleId = null
                    pendingCoordinatorThreadId = null
                }
                coordinatorTyping.value = false
                coordinatorRunning.value = false
                soloVoiceMemberId = null
                soloJob = null
            }
        }
    }
    soloJob = job
    soloVoiceMemberId = voiceCall?.memberId
    job.start()
}

private fun TeamDotController.buildIsolatedSoloInitialPrompt(
    history: String,
    outboundPrompt: String,
    config: TeamDotConfig,
    enabledPool: Set<AgentKind>,
    isComplex: Boolean,
): String {
    val systemContext = buildDotSoloSystemContext(
        config = config,
        enabledPool = enabledPool.joinToString { agentDisplayName(it) },
        isComplex = isComplex,
    )
    return buildString {
        appendLine(systemContext)
        append(history)
        appendLine()
        append(outboundPrompt)
    }
}
