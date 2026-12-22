package ai.antigem.data.agent.agy

import ai.antigem.data.agent.agy.AgyChatBackend.*
import ai.antigem.core.resources.R
import android.app.Application
import android.net.Uri
import androidx.lifecycle.viewModelScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.data.remote.services.AgyHubPinnedOperation
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.chat.ChatErrorPresentation
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelQuota
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import android.util.Log
import ai.antigem.data.files.AttachedFiles
import ai.antigem.domain.chat.TrajectoryEngine.Companion.CLIENT_MSG_TAG_PREFIX
import java.io.File
import java.util.UUID
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.domain.model.agyReasoningVariants
import ai.antigem.data.agent.updateConversationRow
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.domain.model.AgentKind
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.mergeAgentConversations
import ai.antigem.domain.model.PendingToolApproval
import kotlinx.coroutines.CoroutineScope

private val BTW_COMMAND_REGEX = Regex("""^/btw(?:\s+([\s\S]*))?$""", RegexOption.IGNORE_CASE)

internal fun AgyChatBackend.dismissSideQuestionImpl() {
    sideQuestionJob?.cancel()
    sideQuestionJob = null
    val active = _activeSideQuestion.value
    _activeSideQuestion.value = null
    val sideId = active?.sideCascadeId?.takeIf { it.isNotBlank() && active.isRunning } ?: return
    val hubUrl = activeHubUrl(active.parentConversationId)
    backendScope.launch(Dispatchers.IO) {
        runCatching { agyHubClient.cancelCascadeInvocation(sideId, hubUrl) }
    }
}

private fun AgyChatBackend.handleBtwSideQuestion(
    conv: Conversation,
    question: String,
    pinned: AgyHubPinnedOperation,
    onNotSent: (String) -> Unit,
    onAccepted: (String) -> Unit,
): Boolean {
    val cleanQuestion = question.trim()
    if (cleanQuestion.isBlank()) {
        ai.antigem.data.remote.DataUiBridge.showToast("请在 /btw 后输入旁白问题", true, false)
        return false
    }
    val isUnstarted = conv.id in unstartedCascadeIds || (conv.id !in knownDaemonCascadeIds && conv.stepCount <= 0)
    if (isUnstarted) {
        ai.antigem.data.remote.DataUiBridge.showToast("请先在当前会话发送消息后再使用 /btw", true, false)
        return false
    }
    dismissSideQuestionImpl()
    val origin = conversationQueueOrigin(conv.id)
    val modelEnum = ai.antigem.data.remote.AgyHubClient.resolveModelEnum(modelOfChat(conv.id))
    _activeSideQuestion.value = SideQuestionState(
        parentConversationId = conv.id,
        question = cleanQuestion,
        isRunning = true,
    )
    onAccepted(conv.id)
    sideQuestionJob = backendScope.launch(Dispatchers.IO + pinned) {
        var sideCascadeId: String? = null
        try {
            val forkedId = ai.antigem.data.remote.services.AgyChatService.instance.startSideQuestionCascade(
                parentConversationId = conv.id,
                modelEnum = modelEnum,
                workspaceUri = conv.workspaceUri,
                hubUrl = origin.hub,
                cloudProjectId = conv.cloudProjectId,
            ).getOrThrow()
            sideCascadeId = forkedId
            _activeSideQuestion.update { cur ->
                if (cur?.parentConversationId == conv.id) cur.copy(sideCascadeId = forkedId) else cur
            }
            agyHubClient.sendUserPrompt(
                cascadeId = forkedId,
                text = cleanQuestion,
                modelEnum = modelEnum,
                autoExecutionPolicy = "CASCADE_COMMANDS_AUTO_EXECUTION_OFF",
                hubUrl = origin.hub,
                deliveryStrategy = exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION,
                cloud = conv.isCloud,
            ).getOrThrow()

            val sideEngine = ai.antigem.domain.chat.TrajectoryEngine(application)
            sideEngine.reset(forkedId, force = true)
            var sawRunning = false
            agyHubClient.streamAgentStateUpdates(forkedId, origin.hub).collect { resp ->
                val update = resp.update ?: return@collect
                sideEngine.ingestAgentStateUpdate(update)
                if (sideEngine.isRunning) sawRunning = true
                val msgs = sideEngine.toChatMessages(forkedId)
                val lastAssistant = msgs.lastOrNull { it.role == MessageRole.ASSISTANT }
                val answer = lastAssistant?.content.orEmpty()
                val toolCount = lastAssistant?.toolCalls?.size ?: 0
                if (sideEngine.isWaitingInteraction) {
                    runCatching { agyHubClient.cancelCascadeInvocation(forkedId, origin.hub) }
                    _activeSideQuestion.update { cur ->
                        if (cur?.sideCascadeId == forkedId) {
                            cur.copy(answer = answer, toolCallCount = toolCount, isRunning = false, error = "旁白问题需要权限审批，请在主会话中提问")
                        } else cur
                    }
                    throw kotlinx.coroutines.CancellationException("side question requires approval")
                }
                val finished = !sideEngine.isRunning && (sawRunning || answer.isNotBlank() || sideEngine.fullyIdle)
                _activeSideQuestion.update { cur ->
                    if (cur?.sideCascadeId == forkedId) {
                        cur.copy(answer = answer, toolCallCount = toolCount, isRunning = !finished)
                    } else cur
                }
                if (finished) throw kotlinx.coroutines.CancellationException("side question complete")
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            if (cancelled.message != "side question complete" && cancelled.message != "side question requires approval") {
                sideCascadeId?.let { id -> runCatching { agyHubClient.cancelCascadeInvocation(id, origin.hub) } }
                throw cancelled
            }
        } catch (e: Exception) {
            Log.w("AgyChatBackend", "/btw side question failed: ${e.message}")
            _activeSideQuestion.update { cur ->
                if (cur?.parentConversationId == conv.id) {
                    cur.copy(isRunning = false, error = e.message ?: "旁白问题执行失败")
                } else cur
            }
            onNotSent(conv.id)
        }
    }
    return true
}

internal fun AgyChatBackend.sendMessageWithReceiptImpl(
    content: String, onNotSent: (String) -> Unit, onAccepted: (String) -> Unit,
    compactScope: ai.antigem.data.remote.SlashCommandsCache.Scope? = null,
): Boolean {
    if (content.isBlank() && _attachments.value.isEmpty()) return false
    if (!AuthPreferences.currentRemoteMode && ai.antigem.data.remote.AgyAccounts.versionChanging) {
        ai.antigem.data.remote.DataUiBridge.showToast("AGY 正在切换版本，请稍后再试", false, false)
        return false
    }

    val conv = _currentConversation.value ?: return false
    val target = targetRuntime(conv)
    val state = systemConnectionState.value
    val localRpc = target?.let { ai.antigem.data.local.LocalServerManager.currentAgyHubRpcBinding(it) }
    if (if (target != null) localRpc?.loggedIn != true else !state.canSend) {
        val reason = when (state.status) {
            ai.antigem.data.remote.SystemStatus.OFFLINE -> R.string.native_agy_toast_server_offline
            ai.antigem.data.remote.SystemStatus.STARTING -> R.string.native_agy_toast_server_starting
            ai.antigem.data.remote.SystemStatus.ACQUIRING_CSRF -> R.string.native_agy_toast_security_token
            ai.antigem.data.remote.SystemStatus.CHECKING_AUTH -> R.string.native_agy_toast_verifying_authentication
            ai.antigem.data.remote.SystemStatus.UNAUTHENTICATED -> R.string.native_agy_toast_sign_in_to_send
            ai.antigem.data.remote.SystemStatus.ERROR -> R.string.native_agy_toast_send_server_error
            else -> R.string.native_agy_toast_cannot_send_message
        }
        ai.antigem.data.remote.DataUiBridge.showToast(application.getString(reason), true, false)
        return false
    }

    val pinned = try {
        checkCascadeOwner(conv, newAllowed = conv.id in unstartedCascadeIds && conv.id !in knownDaemonCascadeIds, runtimeId = target)
        AgyHubPinnedOperation.capture(target)
    } catch (failure: Exception) {
        ai.antigem.data.remote.DataUiBridge.showToast(failure.message ?: "AGY 会话连接不可用。", true, false)
        return false
    }

    val currentAtts = _attachments.value
    val trimmedContent = content.trim()
    val btwMatch = if (compactScope == null && currentAtts.isEmpty()) BTW_COMMAND_REGEX.matchEntire(trimmedContent) else null
    if (btwMatch != null) {
        return handleBtwSideQuestion(conv, btwMatch.groupValues[1], pinned, onNotSent, onAccepted)
    }
    val finalPrompt = trimmedContent.ifBlank {
        if (currentAtts.any { it.isAudio }) "Voice note" else if (currentAtts.any { it.isImage }) "Image" else "Attachment"
    }
    if (currentAtts.isNotEmpty()) _attachments.value = emptyList()

    val userMsg = ChatMessage(
        conversationId = conv.id,
        role = MessageRole.USER,
        content = finalPrompt,
        attachments = currentAtts
    )

    var updatedConv = conv
    val isFirstUserMsg = _messages.value.none { it.role == MessageRole.USER }
    val isGenericTitle = updatedConv.title == "New Chat" || updatedConv.title == "Antigravity Chat" || updatedConv.title.isBlank()
    if (isGenericTitle || isFirstUserMsg) {
        val firstLine = ai.antigem.data.remote.PromptExpansion.collapse(finalPrompt).trim().lines().firstOrNull { it.isNotBlank() } ?: "Chat"
        val cleanTitle = firstLine.take(40) + if (firstLine.length > 40) "..." else ""
        updatedConv = updatedConv.copy(title = cleanTitle)
        if (
            ai.antigem.data.agent.resolveAppTitleLanguage(application) == ai.antigem.data.agent.AppTitleLanguage.ZH_HANS &&
            ai.antigem.data.agent.containsCjk(cleanTitle)
        ) {
            protectedChineseAutoTitleIds.add(updatedConv.id)
        }
    }

    val targetModelId = _selectedModelId.value
    val convChanged = updatedConv.title != conv.title || targetModelId != conv.modelId
    updatedConv = updatedConv.copy(updatedAt = System.currentTimeMillis(), modelId = targetModelId)
    if (convChanged) _currentConversation.value = updatedConv

    // Like the hub web UI: a fully idle chat runs the message now; otherwise it is queued and the daemon sends it
    // when the agent is done (it was always WHEN_IDLE before, so a message sent while the chat was "idle" with
    // background work vanished until then)
    val waitingForInteraction = trajectoryEngine.conversationId == conv.id && trajectoryEngine.isWaitingInteraction
    val queued = isCurrentChatActivelyRunning.value || isCurrentChatBackgroundActive.value || waitingForInteraction
    val clientMessageId = UUID.randomUUID().toString()
    val clientTag = ai.antigem.data.remote.services.AgyChatService.clientMsgTag(clientMessageId)
    val updatedList: List<ChatMessage>
    if (queued) {
        val entries = localQueued.getOrPut(conv.id) { LinkedHashMap() }
        synchronized(entries) {
            entries[clientTag] = ai.antigem.domain.model.QueuedMessage(
                id = clientTag,
                text = finalPrompt,
                attachmentCount = currentAtts.size,
                canSendNow = false,
                canDelete = false,
                isPending = true
            )
        }
        refreshQueuedMessages(conv.id)
        updatedList = _messages.value
    } else {
        startOptimisticSend(conv.id, clientTag)
        trajectoryEngine.submitUserPrompt(finalPrompt, currentAtts, conv.id, clientMessageId)
        updatedList = trajectoryEngine.toChatMessages(conv.id)
        _messages.value = updatedList
    }

    backendScope.launch(pinned) {
        _conversations.update { mergeAgentConversations(listOf(updatedConv), it) }

        // Prepare media payload for all attachments (images, audio, files) off the main thread
        val inlineText = currentAtts.mapNotNull { attachment ->
            ai.antigem.data.files.AttachedFiles.decodeInlineText(attachment)?.let {
                attachment.id to "Attached file: ${attachment.name}\n$it"
            }
        }.toMap()
        val mediaList = mutableListOf<ai.antigem.data.remote.AgyHubClient.AgyMediaItem>()
        val hubUrl = AuthPreferences.currentHubUrl

        for (att in currentAtts) {
            if (att.id in inlineText) continue
            // A file by path is already listed in the message's text. Its own path is never sent as Media.uri:
            // the hub MOVES a file given that way, so only an image's shrunk copy goes (saved as a hub artifact)
            if (att.reference && att.base64.isNullOrBlank()) continue
            var hostPath = if (!att.reference && att.path.isNotBlank() && !att.path.startsWith("/data/") && !att.path.startsWith("content://")) att.path else ""
            val resolvedPathFile = att.path.takeIf { it.isNotBlank() }
                ?.let { java.io.File(ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(application, it)) }
                ?.takeIf { it.isFile && it.canRead() }
            val b64 = when {
                !att.base64.isNullOrBlank() -> att.base64
                resolvedPathFile != null -> runCatching {
                    android.util.Base64.encodeToString(resolvedPathFile.readBytes(), android.util.Base64.NO_WRAP)
                }.getOrNull()
                !att.localUri.isNullOrBlank() -> runCatching {
                    val uri = android.net.Uri.parse(att.localUri)
                    val bytes = if (uri.scheme == "file") {
                        uri.path?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile && it.canRead() }?.readBytes()
                    } else {
                        application.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    }
                    bytes?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
                }.getOrNull()
                else -> null
            }

            val ext = (att.name.ifBlank { hostPath }).substringAfterLast('.', "").lowercase()
            val resolvedMime: String = att.mimeType?.takeIf { it.isNotBlank() } ?: when {
                att.isAudio -> "audio/mp4"
                att.isImage -> android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "image/jpeg"
                else -> android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            }

            if (hostPath.isBlank() && !b64.isNullOrBlank()) {
                try {
                    val saveRes = agyHubClient.saveMediaAsArtifact(
                        mimeType = resolvedMime,
                        base64Data = b64,
                        description = att.name,
                        thumbnailBase64 = if (att.isImage) b64 else "",
                        hubUrl = hubUrl
                    )
                    if (saveRes.isSuccess) {
                        hostPath = saveRes.getOrThrow()
                    }
                } catch (e: Exception) {
                    Log.w("ChatViewModel", "SaveMediaAsArtifact failed: ${e.message}")
                }
            }

            val isImageOrAudio = resolvedMime.startsWith("image/") || resolvedMime.startsWith("audio/")
            if (!b64.isNullOrBlank() || hostPath.isNotBlank()) {
                mediaList.add(
                    ai.antigem.data.remote.AgyHubClient.AgyMediaItem(
                        mimeType = resolvedMime,
                        base64 = if (isImageOrAudio) (b64 ?: "") else "",
                        durationSeconds = att.durationSeconds,
                        description = att.name.ifBlank { if (att.isAudio) "Voice note" else if (att.isImage) "Image" else "Attachment" },
                        uri = if (hostPath.isNotBlank()) hostPath else null,
                        thumbnail = if (att.isImage) b64 else null
                    )
                )
            }
        }

        ai.antigem.data.files.AttachedFiles.rememberMessage(application, conv.id, "agy", clientMessageId, currentAtts)
        executeStream(
            updatedConv, updatedList,
            mediaItems = mediaList,
            promptText = (listOf(finalPrompt) + inlineText.values).joinToString("\n\n"),
            queued = queued,
            clientMessageId = clientMessageId,
            onAccepted = onAccepted,
            pinnedOperation = pinned,
            compactScope = compactScope,
            onNotSent = onNotSent
        )
    }
    return true
}

/**
 * Legacy single-entry promotion is a send followed by delete, NOT an atomic
 * native reprioritize operation. Never retry an ambiguous send or hide the
 * original entry if the following delete fails.
 * NEXT_INVOCATION is step-boundary steering, not interruption.
 */
internal fun AgyChatBackend.sendQueuedNowImpl(id: String) {
    val conv = _currentConversation.value ?: return
    val selectedModelId = _selectedModelId.value
    if (trajectoryEngine.conversationId != conv.id) return
    val entry = trajectoryEngine.queuedMessages().singleOrNull { it.id == id } ?: return
    if (entry.deliveryStrategy != exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE) return
    val pinned = pinCascadeAction(conv.id) ?: return
    val origin = conversationQueueOrigin(conv.id)
    val key = QueueKey(origin, conv.id, id)
    if (key in promotedOrUncertain || !queueActions.add(key)) return
    if (promotedOrUncertain.size >= 512 || pendingSupplements.value.size >= 512) {
        queueActions.remove(key)
        return
    }
    // Promoting a queued message keeps its original client identity: the native queue entry
    // already carries this tag, and its attachments were saved under it.
    val originalClientMessageId = entry.tags
        .firstOrNull { it.startsWith(CLIENT_MSG_TAG_PREFIX) }
        ?.removePrefix(CLIENT_MSG_TAG_PREFIX)
        ?.takeIf { it.isNotBlank() }
    val clientMessageId = originalClientMessageId ?: UUID.randomUUID().toString()
    val tag = ai.antigem.data.remote.services.AgyChatService.clientMsgTag(clientMessageId)
    val (initialVisibleText, initialInlineAttachments) = AttachedFiles.extract(
        entry.text, "agy_supplement_${clientMessageId}"
    )
    pendingSupplements.update { it + (key to ChatMessage(
        id = "agy_supplement_$clientMessageId",
        conversationId = conv.id,
        role = MessageRole.USER,
        content = initialVisibleText,
        attachments = initialInlineAttachments,
        checkpointKey = clientMessageId,
        isSupplement = true,
        supplementDelivery = ai.antigem.domain.model.SupplementDelivery.SENDING
    )) }
    refreshQueuedMessages(conv.id)
    backendScope.launch(Dispatchers.IO + pinned) {
        var notice: String? = null
        var accepted = false
        try {
            val (restoredText, restoredAttachments) = AttachedFiles.restoreMessage(
                application, conv.id, "agy", originalClientMessageId ?: clientMessageId, entry.text,
                emptyList(), inlineTextInPrompt = true
            )
            if (restoredText != entry.text || restoredAttachments.isNotEmpty()) {
                val (visibleText, inlineAttachments) = AttachedFiles.extract(
                    restoredText, "agy_supplement_${clientMessageId}"
                )
                val pendingAttachments = (restoredAttachments + inlineAttachments).distinctBy { it.name to it.path }
                pendingSupplements.update { current ->
                    val existing = current[key] ?: return@update current
                    current + (key to existing.copy(content = visibleText, attachments = pendingAttachments))
                }
            }
            val modelEnum = ai.antigem.data.remote.AgyHubClient.resolveModelEnum(selectedModelId)
            val policy = securityManager.commandPolicy(conv)
            check(conversationQueueOrigin(conv.id) == origin && _currentConversation.value?.id == conv.id &&
                trajectoryEngine.conversationId == conv.id &&
                trajectoryEngine.queuedMessages().singleOrNull { it.id == id } == entry) { "队列已变化" }
            promotedOrUncertain.add(key)
            withContext(Dispatchers.Main) {
                if (_streamRun.value?.let { it.conversationId == conv.id && it.loopRunning } != true) {
                    startOptimisticSend(conv.id, tag)
                }
            }
            agyHubClient.sendUserPrompt(
                cascadeId = conv.id, text = entry.text, modelEnum = modelEnum,
                autoExecutionPolicy = policy,
                hubUrl = origin.hub,
                deliveryStrategy = exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION,
                clientMessageId = clientMessageId, rawMedia = entry.media, cloud = conv.isCloud,
                isSupplement = true,
                planningMode = securityManager.effectivePlanningMode()
            ).getOrThrow()
            accepted = true
            updateSupplementDelivery(key, ai.antigem.domain.model.SupplementDelivery.WAITING_FOR_AGENT)
            if (conversationQueueOrigin(conv.id) != origin) {
                notice = "发送已获确认，但账户或连接已变化；未删除旧队列项。"
            } else {
                val deleted = agyHubClient.deleteAgentMessage(conv.id, id, origin.hub)
                if (deleted.isFailure) notice = "新消息已提交，但原队列项删除未获确认；请核对，勿重复发送。"
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) {
            notice = if (key in promotedOrUncertain) "插入结果未获确认，原队列保留，请核对后处理。"
                else "队列或连接已变化，未执行插入。"
        } finally {
            queueActions.remove(key)
            if (!accepted) {
                if (key in promotedOrUncertain) {
                    updateSupplementDelivery(key, ai.antigem.domain.model.SupplementDelivery.UNCONFIRMED)
                } else pendingSupplements.update { it - key }
            }
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                if (_optimisticSend.value?.tag == tag && notice != null) clearOptimisticSend()
                refreshQueuedMessages(conv.id)
                notice?.let { ai.antigem.data.remote.DataUiBridge.showToast(it, true, false) }
            }
        }
    }
}

internal fun AgyChatBackend.updateSupplementDelivery(key: QueueKey, delivery: ai.antigem.domain.model.SupplementDelivery) {
    pendingSupplements.update { drafts ->
        val draft = drafts[key] ?: return@update drafts
        drafts + (key to draft.copy(supplementDelivery = delivery))
    }
}

internal fun AgyChatBackend.reconcileSupplements(conversationId: String, native: List<ChatMessage>) {
    if (pendingSupplements.value.isEmpty()) return
    val origin = conversationQueueOrigin(conversationId)
    val receipts by lazy(LazyThreadSafetyMode.NONE) {
        native.asSequence()
            .filter { it.conversationId == conversationId && it.role == MessageRole.USER }
            .mapNotNull { it.checkpointKey }.toHashSet()
    }
    pendingSupplements.update { drafts ->
        if (drafts.keys.none { it.conversation == conversationId && it.origin == origin } ||
            receipts.isEmpty()) return@update drafts
        drafts.filterNot { (key, draft) ->
            key.conversation == conversationId && key.origin == origin && draft.checkpointKey in receipts
        }
    }
}

/** Native deletion; leave the row visible until a real queue update removes it. */
internal fun AgyChatBackend.deleteQueuedImpl(id: String) {
    val conv = _currentConversation.value ?: return
    if (trajectoryEngine.conversationId != conv.id ||
        trajectoryEngine.queuedMessages().count { it.id == id } != 1) return
    val pinned = pinCascadeAction(conv.id) ?: return
    val origin = conversationQueueOrigin(conv.id)
    val key = QueueKey(origin, conv.id, id)
    if (!queueActions.add(key)) return
    refreshQueuedMessages(conv.id)
    backendScope.launch(Dispatchers.IO + pinned) {
        var notice: String? = null
        try {
            check(conversationQueueOrigin(conv.id) == origin && _currentConversation.value?.id == conv.id)
            agyHubClient.deleteAgentMessage(conv.id, id, origin.hub).getOrThrow()
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { notice = "队列删除未获确认，请等待原生状态更新。" }
        finally {
            queueActions.remove(key)
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                refreshQueuedMessages(conv.id)
                notice?.let { ai.antigem.data.remote.DataUiBridge.showToast(it, true, false) }
            }
        }
    }
}

internal fun AgyChatBackend.retryMessageImpl(messageId: String) {
    if (_isStreaming.value) return
    val conv = _currentConversation.value?.copy(modelId = _selectedModelId.value) ?: return
    val current = _messages.value
    val index = current.indexOfFirst { it.id == messageId }
    if (index < 0) return

    val targetMsg = current[index]
    if (targetMsg.role == MessageRole.USER) {
        // Truncate following assistant responses and re-stream
        val truncated = current.take(index + 1)
        _messages.value = truncated
        backendScope.launch {
            executeStream(conv, truncated)
        }
    } else {
        // Assistant response retry: truncate this response and re-execute
        val truncated = current.take(index)
        _messages.value = truncated
        backendScope.launch {
            executeStream(conv, truncated)
        }
    }
}

/** Restore the input only after the owning Hub confirms the native rewind. */
internal fun AgyChatBackend.revertAndEditLastUserMessageImpl(targetMsg: ChatMessage, onRestored: (String) -> Unit) {
    val conv = _currentConversation.value?.takeIf { it.id == targetMsg.conversationId } ?: return
    val current = _messages.value
    val index = current.indexOfFirst { it.id == targetMsg.id && it.role == MessageRole.USER }
    if (index < 0) return
    val step = targetMsg.stepIndex ?: run {
        uiHooks.onErrorMessage("无法确认要回退的原生用户消息。")
        return
    }
    val pinned = pinCascadeAction(conv.id) ?: return
    val origin = conversationQueueOrigin(conv.id)
    val model = modelOfChat(conv.id)
    val imageRegex = Regex("""\[Attached Image:\s*([^\]]+)\]\([^\)]+\)""", RegexOption.IGNORE_CASE)
    val fileRegex = Regex("""\[Attached File:\s*([^\]]+)\]\([^\)]+\)""", RegexOption.IGNORE_CASE)
    var cleanText = targetMsg.content
        .replace(imageRegex, "")
        .replace(fileRegex, "")
        .trim()
    if (cleanText == "Voice note" || cleanText == "Voice message") {
        cleanText = ""
    }

    backendScope.launch(pinned) {
        if (conversationQueueOrigin(conv.id) != origin || _currentConversation.value?.id != conv.id) {
            uiHooks.onErrorMessage("会话或连接已变化，未执行回退。")
            return@launch
        }
        val result = agyHubClient.revertUserMessage(conv.id,
            ai.antigem.data.remote.AgyHubClient.resolveModelEnum(model), step, origin.hub)
        result.onSuccess { targetStep ->
            if (targetStep < 0) {
                _conversations.value = _conversations.value.filter { it.id != conv.id }
                knownDaemonCascadeIds.remove(conv.id)
            }
            if (_currentConversation.value?.id != conv.id || conversationQueueOrigin(conv.id) != origin) return@onSuccess
            persistentStreamJob?.cancel()
            persistentStreamJob = null
            activeStreamConversationId = null
            _isStreaming.value = false
            isPromptInFlight = false
            _messages.value = current.take(index)
            dropPendingSupplements(conv.id)
            clearOptimisticSend()
            trajectoryEngine.cancelRunning()
            _streamRun.value = StreamRunState(conv.id, loopRunning = false, fullyIdle = true)
            if (targetMsg.attachments.isNotEmpty()) _attachments.value = targetMsg.attachments
            onRestored(cleanText)
            if (targetStep < 0) {
                val draft = Conversation(
                    id = UUID.randomUUID().toString(),
                    title = "New Chat",
                    modelId = model,
                    sessionId = UUID.randomUUID().toString(),
                    workspaceUri = conv.workspaceUri,
                    cloudProjectId = conv.cloudProjectId
                )
                unstartedCascadeIds.add(draft.id)
                _currentConversation.value = draft
                trajectoryEngine.reset(draft.id, force = true)
                uiHooks.onChatFocusChanged(draft.id)
            } else startPersistentStream(conv.id)
        }.onFailure {
            uiHooks.onErrorMessage("回退未获确认：${it.message}")
        }
    }
}

/** A Hub interaction belongs to the native cascade that produced the displayed tool.
 * Keep the existing trajectory acknowledgement marker, but let native updates determine completion.
 */
internal fun AgyChatBackend.submitHubInteraction(
    toolCall: ai.antigem.domain.model.ToolCall,
    messageId: String,
    failureLabel: String,
    respondsToStep: Boolean = true,
    action: suspend (String, Int, String, String) -> Result<Unit>
) {
    val conv = _currentConversation.value ?: return
    val stepIndex = toolCall.stepIndex ?: return
    if (trajectoryEngine.conversationId != conv.id ||
        _messages.value.none { it.id == messageId && it.conversationId == conv.id }) return
    val trajectoryId = toolCall.trajectoryId?.takeIf { it.isNotBlank() } ?: trajectoryEngine.trajectoryId
    val pinned = pinCascadeAction(conv.id) ?: return
    val origin = conversationQueueOrigin(conv.id)
    if (respondsToStep) {
        if (!trajectoryEngine.userRespondedStepIndices.add(stepIndex)) return
        _messages.value = trajectoryEngine.toChatMessages(conv.id)
    }

    backendScope.launch(pinned) {
        val result = try {
            check(conversationQueueOrigin(conv.id) == origin) { "会话连接已切换。" }
            action(conv.id, stepIndex, trajectoryId, origin.hub)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
        result.onFailure { failure ->
            val error = "$failureLabel：${failure.message ?: "Hub 未确认操作"}"
            Log.e("AgyChatBackend", error)
            if (_currentConversation.value?.id == conv.id && trajectoryEngine.conversationId == conv.id &&
                conversationQueueOrigin(conv.id) == origin) {
                if (respondsToStep) trajectoryEngine.unmarkStepResponded(stepIndex)
                _messages.value = trajectoryEngine.toChatMessages(conv.id)
                _conversationError.value = error
            } else {
                ai.antigem.data.remote.DataUiBridge.showToast(error, true, false)
            }
        }
    }
}

internal fun AgyChatBackend.hubInteractionType(toolCall: ai.antigem.domain.model.ToolCall): String =
    toolCall.interactionType ?: if (toolCall.name.startsWith("mcp_") ||
        toolCall.name in setOf("call_mcp_tool", "read_resource", "list_resources")) "mcp" else "permission"

internal fun AgyChatBackend.approveAndExecuteTerminalToolImpl(
    toolCall: ai.antigem.domain.model.ToolCall,
    messageId: String,
    scope: String?) {
    submitHubInteraction(toolCall, messageId, "审批失败") { id, step, trajectory, hub ->
        val selected = scope ?: authPrefs.defaultApprovalScope.firstOrNull() ?: "PERMISSION_SCOPE_ONCE"
        val resolvedScope = if (toolCall.nativeApprovalScopes?.let { selected !in it } == true)
            "PERMISSION_SCOPE_ONCE" else selected
        agyHubClient.handleCascadeUserInteraction(
            cascadeId = id, stepIndex = step, trajectoryId = trajectory, allow = true,
            scope = resolvedScope, interactionType = hubInteractionType(toolCall), hubUrl = hub
        )
    }
}

internal fun AgyChatBackend.rejectTerminalToolImpl(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, reason: String?) {
    submitHubInteraction(toolCall, messageId, "拒绝失败") { id, step, trajectory, hub ->
        agyHubClient.handleCascadeUserInteraction(
            cascadeId = id, stepIndex = step, trajectoryId = trajectory, allow = false,
            userDenyInstruction = reason ?: "User rejected this command.",
            interactionType = hubInteractionType(toolCall), hubUrl = hub
        )
    }
}

internal fun AgyChatBackend.approveAllPendingToolsImpl(list: List<PendingToolApproval>) {
    list.forEach { approval -> approveAndExecuteTerminalTool(approval.toolCall, approval.messageId, "PERMISSION_SCOPE_ONCE") }
}

internal fun AgyChatBackend.rejectAllPendingToolsImpl(list: List<PendingToolApproval>, reason: String?) {
    list.forEach { approval -> rejectTerminalTool(approval.toolCall, approval.messageId, reason) }
}

internal fun AgyChatBackend.terminateRunningTerminalToolImpl(toolCall: ai.antigem.domain.model.ToolCall, messageId: String) {
    submitHubInteraction(toolCall, messageId, "终止工具失败", respondsToStep = false) { id, step, _, hub ->
        agyHubClient.cancelCascadeSteps(id, listOf(step), hub)
    }
}

internal fun AgyChatBackend.proceedAfterTerminationImpl(toolCall: ai.antigem.domain.model.ToolCall, messageId: String, userInstructions: String?) {
    _terminatedToolDialog.value = null
    val conv = _currentConversation.value?.copy(modelId = _selectedModelId.value) ?: return
    val msg = _messages.value.find { it.id == messageId && it.conversationId == conv.id } ?: return
    val pinned = pinCascadeAction(conv.id) ?: return
    val currentHistory = _messages.value.filter { it.id != messageId }

    backendScope.launch(pinned) {
        val promptFeedback = if (!userInstructions.isNullOrBlank()) "\nUser Feedback: $userInstructions" else ""
        val syntheticHistory = currentHistory + listOf(
            ChatMessage(
                conversationId = conv.id,
                role = MessageRole.ASSISTANT,
                content = "<execute_command>${toolCall.command}</execute_command>"
            ),
            ChatMessage(
                conversationId = conv.id,
                role = MessageRole.USER,
                content = "[Terminal Command `${toolCall.command}` was terminated by user]:\n```\n${toolCall.output.ifEmpty { "(No output before termination)" }}\n```$promptFeedback"
            )
        )

        executeStream(
            conv = conv,
            currentHistory = syntheticHistory,
            existingAssistantMsgId = messageId,
            existingToolCalls = msg.toolCalls,
            priorTextPrefix = msg.content,
            pinnedOperation = pinned
        )
    }
}

internal fun AgyChatBackend.submitUserChoicesImpl(
    toolCall: ai.antigem.domain.model.ToolCall,
    messageId: String,
    responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>,
    summaryDisplay: String
) {
    submitHubInteraction(toolCall, messageId, "提交问答失败") { id, step, trajectory, hub ->
        agyHubClient.handleAskQuestionInteraction(id, step, trajectory, responses, hub)
    }
}

internal fun AgyChatBackend.skipUserChoicesImpl(
    toolCall: ai.antigem.domain.model.ToolCall,
    messageId: String,
    responses: List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>) {
    val actualResponses = responses.ifEmpty {
        toolCall.questionnaire?.questions?.map { q ->
            ai.antigem.data.remote.dto.AskQuestionResponseItemDto(
                question = q.prompt,
                options = q.options.map { ai.antigem.data.remote.dto.AskQuestionOptionDto(id = it.id, text = it.label) },
                isMultiSelect = if (q.isMultiSelect) true else null,
                skipped = true
            )
        }.orEmpty()
    }
    submitHubInteraction(toolCall, messageId, "跳过问答失败") { id, step, trajectory, hub ->
        agyHubClient.handleAskQuestionInteraction(id, step, trajectory, actualResponses, hub)
    }
}

internal fun AgyChatBackend.cancelUserChoicesImpl(toolCall: ai.antigem.domain.model.ToolCall, messageId: String) {
    submitHubInteraction(toolCall, messageId, "取消问答失败") { id, step, trajectory, hub ->
        agyHubClient.handleAskQuestionInteraction(id, step, trajectory, emptyList(), hub, cancelled = true)
    }
}
