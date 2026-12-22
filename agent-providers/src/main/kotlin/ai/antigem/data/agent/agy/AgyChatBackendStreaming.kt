package ai.antigem.data.agent.agy

import ai.antigem.data.agent.agy.AgyChatBackend.*
import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.services.AgyHubPinnedOperation
import ai.antigem.domain.chat.ChatErrorPresentation
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.util.Log
import java.util.UUID
import ai.antigem.domain.model.AgentKind

/** startCascade failed only because the hub already has a chat with that id. */
internal fun AgyChatBackend.isAlreadyOnHub(err: String?): Boolean = err?.contains("already exists", ignoreCase = true) == true

internal fun AgyChatBackend.clearOptimisticSend() {
    optimisticTimeoutJob?.cancel()
    optimisticTimeoutJob = null
    _optimisticSend.value = null
}

internal fun AgyChatBackend.startOptimisticSend(conversationId: String, tag: String) {
    optimisticTimeoutJob?.cancel()
    _optimisticSend.value = OptimisticSend(conversationId, tag)
    // safety net only: the stream normally confirms within a moment
    optimisticTimeoutJob = backendScope.launch {
        delay(30_000)
        if (_optimisticSend.value?.tag == tag) _optimisticSend.value = null
    }
}

/** The open chat's queue: the daemon's queued messages plus sends from this app it does not list yet. */
internal fun AgyChatBackend.refreshQueuedMessages(conversationId: String) {
    if (_currentConversation.value?.id != conversationId) return
    val server = if (trajectoryEngine.conversationId == conversationId) trajectoryEngine.queuedMessages() else emptyList()
    val origin = conversationQueueOrigin(conversationId)
    val serverTags = server.flatMap { it.tags }.toSet()
    val local = localQueued[conversationId]
    val pending = if (local == null) emptyList() else synchronized(local) {
        // listed by the daemon now (or already delivered): no longer pending here
        local.keys.removeAll { it in serverTags || trajectoryEngine.hasSeenClientTag(it) }
        local.values.toList()
    }
    _queuedMessages.value = server.map { e ->
        val key = QueueKey(origin, conversationId, e.id)
        val operating = key in queueActions
        ai.antigem.domain.model.QueuedMessage(
            id = e.id,
            text = e.text,
            attachmentCount = e.media.size,
            canSendNow = !operating && key !in promotedOrUncertain &&
                e.deliveryStrategy == exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE,
            canDelete = !operating,
            isPending = operating
        )
    } + pending
}

internal suspend fun AgyChatBackend.executeStream(
    conv: Conversation,
    currentHistory: List<ChatMessage>,
    isRetryAfterRefresh: Boolean = false,
    existingAssistantMsgId: String? = null,
    existingToolCalls: List<ai.antigem.domain.model.ToolCall> = emptyList(),
    priorTextPrefix: String = "",
    mediaItems: List<ai.antigem.data.remote.AgyHubClient.AgyMediaItem> = emptyList(),
    // the text to send; null = the last user message of [currentHistory]
    promptText: String? = null,
    // queued for after the current work: no reply placeholder, it shows in the queued-messages card
    queued: Boolean = false,
    clientMessageId: String? = null,
    onAccepted: ((String) -> Unit)? = null,
    pinnedOperation: AgyHubPinnedOperation? = null,
    compactScope: ai.antigem.data.remote.SlashCommandsCache.Scope? = null,
    onNotSent: ((String) -> Unit)? = null
) {
    val pinned = try {
        pinnedOperation ?: AgyHubPinnedOperation.capture(targetRuntime(conv))
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (_currentConversation.value?.id == conv.id) _conversationError.value = failure.message
        onNotSent?.invoke(conv.id)
        return
    }
    _bridgeStatusMessage.value = null

    val assistantMsgId = if (queued) (currentAssistantMsgId ?: "") else existingAssistantMsgId ?: UUID.randomUUID().toString()
    if (!queued) currentAssistantMsgId = assistantMsgId
    val clientTag = clientMessageId?.let { ai.antigem.data.remote.services.AgyChatService.clientMsgTag(it) }

    // a queued message that could not be sent: out of the queue card, and say so
    suspend fun failQueued(err: String) = withContext(Dispatchers.Main) {
        localQueued[conv.id]?.let { synchronized(it) { it.remove(clientTag) } }
        refreshQueuedMessages(conv.id)
        ai.antigem.data.remote.DataUiBridge.showToast(application.getString(R.string.native_agy_toast_queue_failed, err), true, false)
    }

    if (queued) {
        // nothing to show in the chat yet
    } else if (existingAssistantMsgId == null) {
        val hasStreamingAssistant = _messages.value.any { it.role == MessageRole.ASSISTANT && it.isStreaming }
        if (!hasStreamingAssistant) {
            val assistantMsg = ChatMessage(
                id = assistantMsgId,
                conversationId = conv.id,
                role = MessageRole.ASSISTANT,
                content = priorTextPrefix,
                toolCalls = existingToolCalls,
                isStreaming = true
            )
            _messages.value = _messages.value + assistantMsg
        }
    } else {
        updateAssistantMessage(
            msgId = assistantMsgId,
            content = priorTextPrefix,
            thought = "",
            thoughtDuration = null,
            toolCalls = existingToolCalls,
            isStreaming = true,
            forceImmediate = true
        )
    }

    val hubUrl = AuthPreferences.currentHubUrl
    val userPrompt = promptText ?: currentHistory.lastOrNull { it.role == MessageRole.USER }?.content ?: ""
    val deliveryStrategy = if (queued) exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE
        else exa.language_server_pb.MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION
    val modelEnum = ai.antigem.data.remote.AgyHubClient.resolveModelEnum(conv.modelId)

    val convWorkspace = conv.workspaceUri

    val isKnownOnDaemon = knownDaemonCascadeIds.contains(conv.id) ||
            (conv.id !in unstartedCascadeIds && conv.stepCount > 0)

    backendScope.launch(Dispatchers.IO + pinned) {
        var deliveryAttempted = false
        try {
            pinned.verify()
            if (compactScope != null) check(isKnownOnDaemon && !queued && compactScope.cascadeId == conv.id)
            checkCascadeOwner(conv, newAllowed = !isKnownOnDaemon && conv.id in unstartedCascadeIds && pinnedOperation != null, runtimeId = pinned.runtimeId)
            val workspaceUri = if (isKnownOnDaemon || convWorkspace.isBlank() || conv.isCloud) "" else {
                val path = convWorkspace.removePrefix("file://")
                val runtime = pinned.runtimeId?.let {
                    ai.antigem.data.local.RuntimeEnvironments.byId(application, it)
                }
                val mapped = if (runtime == null) path else
                    ai.antigem.data.local.RuntimeEnvironments.projectPathForRuntime(application, runtime, path)
                "file://$mapped"
            }
            // If brand new conversation not yet on daemon, call startCascade FIRST and await it!
            if (!isKnownOnDaemon) {
                val startRes = agyHubClient.startCascade(
                    cascadeId = conv.id,
                    modelEnum = modelEnum,
                    workspaceUri = workspaceUri,
                    hubUrl = hubUrl,
                    cloudProjectId = conv.cloudProjectId
                )
                // already on the hub (e.g. a voice call started it): nothing to start, carry on and send
                if (startRes.isFailure && !isAlreadyOnHub(startRes.exceptionOrNull()?.message)) {
                    val rawErr = startRes.exceptionOrNull()?.message ?: "Failed to start conversation on daemon"
                    val err = if (conv.isCloud) AgyCloud.friendlyError(rawErr) else rawErr
                    Log.e("ChatViewModel", "startCascade error: $rawErr")
                    // No prompt RPC has been made, even if cascade creation itself is uncertain.
                    onNotSent?.invoke(conv.id)
                    val isAuth = err.contains("auth", ignoreCase = true) || rawErr.contains("auth", ignoreCase = true)
                    val formattedErr = ChatErrorPresentation(
                        title = when {
                            conv.isCloud -> application.getString(R.string.onboarding_chat_agy_cloud_start_failed_title)
                            isAuth -> application.getString(R.string.onboarding_chat_agy_auth_required_title)
                            else -> application.getString(R.string.onboarding_chat_agy_start_conv_failed_title)
                        },
                        userMessage = when {
                            conv.isCloud -> err
                            isAuth -> application.getString(R.string.onboarding_chat_agy_auth_required_detail)
                            else -> application.getString(R.string.onboarding_chat_agy_start_conv_failed_detail)
                        },
                        shortError = err,
                        fullError = rawErr
                    ).marker()
                    if (queued) {
                        failQueued(err)
                        return@launch
                    }
                    withContext(Dispatchers.Main) {
                        clearOptimisticSend()
                        isPromptInFlight = false
                        _isStreaming.value = false
                        hasSeenTurnActivity = false
                        trajectoryEngine.cancelRunning()
                        updateAssistantMessage(
                            msgId = assistantMsgId,
                            content = formattedErr,
                            isStreaming = false,
                            forceImmediate = true
                        )
                    }
                    return@launch
                }
                if (!conv.isCloud && ai.antigem.data.local.LocalServerManager.ownsAgyHub()) {
                    pinned.verify()
                    check(rememberCascadeOwner(conv.id, pinned.runtimeId)) { "无法确认新 AGY 会话所属环境。" }
                }
                knownDaemonCascadeIds.add(conv.id)
                unstartedCascadeIds.remove(conv.id)
                if (workspaceUri.isNotBlank()) {
                    val projName = java.io.File(workspaceUri.removePrefix("file://")).name
                    agyHubClient.updateProjectSettings(
                        projectId = "default-cli-project",
                        projectName = projName,
                        folderUris = listOf(workspaceUri),
                        hubUrl = hubUrl
                    )
                }
                val updatedWithWs = conv.copy(workspaceUri = ai.antigem.data.agent.appWorkspaceUri(application, workspaceUri))
                withContext(Dispatchers.Main) {
                    _currentConversation.value = updatedWithWs
                    _conversations.value = _conversations.value.map { if (it.id == updatedWithWs.id) updatedWithWs else it }
                }
            }

            // Ensure persistent stream is active for this conversation
            if (activeStreamConversationId != conv.id || persistentStreamJob?.isActive != true) {
                startPersistentStream(conv.id)
            }

            // Reset turn boundary and state for this active turn (a queued message does not start one now)
            if (!queued) {
                currentTurnStartStep = totalStepsCount
                hasStartedRunning = false
                hasSeenTurnActivity = false
            }

            val currentAutoExecPolicy = securityManager.commandPolicy(conv)

            // project checkpoint (when on): the files right before Antigravity gets the message (local projects
            // only: a cloud chat's files are not on the bridge's machine). A queued one never holds anything up.
            if (compactScope == null && clientMessageId != null && !conv.isCloud) {
                val ws = _currentConversation.value?.takeIf { it.id == conv.id }?.workspaceUri?.takeIf { it.isNotBlank() } ?: conv.workspaceUri
                val title = promptText ?: userPrompt
                val checkpointRuntime = if (AuthPreferences.isRemoteEndpoint()) null else nativeRuntimeId(conv.id)
                if (AuthPreferences.isRemoteEndpoint() || checkpointRuntime != null) {
                    val storage = ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope(checkpointRuntime)
                    if (queued) ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurnInBackground(AgentKind.AGY, conv.id, ws, clientMessageId, title, storage = storage)
                    else ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurn(AgentKind.AGY, conv.id, ws, clientMessageId, title, storage = storage)
                }
            }

            if (compactScope == null && !conv.isCloud) {
                val teamConv = _currentConversation.value?.takeIf { it.id == conv.id } ?: conv
                localTeam.ensureRoot(teamConv, pinned, hubUrl)
            }

            deliveryAttempted = true
            var sendRes = agyHubClient.sendUserPrompt(
                cascadeId = conv.id,
                text = userPrompt,
                modelEnum = modelEnum,
                autoExecutionPolicy = currentAutoExecPolicy,
                media = mediaItems,
                hubUrl = hubUrl,
                deliveryStrategy = deliveryStrategy,
                clientMessageId = clientMessageId,
                cloud = conv.isCloud,
                compactScope = compactScope,
                planningMode = securityManager.effectivePlanningMode(),
            )

            if (sendRes.isFailure) {
                val err = sendRes.exceptionOrNull()?.message ?: "Failed to send message"
                Log.e("ChatViewModel", "sendUserPrompt error: $err")
                // If trajectory was not found on daemon (e.g. daemon restarted or session expired),
                // attempt to re-start cascade and retry sending the prompt once!
                // Never recreate a lost local trajectory automatically: it may
                // belong to another HOME or service generation.
                if (compactScope == null && !ai.antigem.data.local.LocalServerManager.ownsAgyHub() &&
                    (err.contains("trajectory not found", ignoreCase = true) || err.contains("not found", ignoreCase = true))) {
                    Log.i("ChatViewModel", "Trajectory not found on daemon. Attempting to restart cascade ${conv.id} and retry...")
                    val restartRes = agyHubClient.startCascade(
                        cascadeId = conv.id,
                        modelEnum = modelEnum,
                        workspaceUri = workspaceUri,
                        hubUrl = hubUrl,
                        cloudProjectId = conv.cloudProjectId
                    )
                    if (restartRes.isSuccess) {
                        knownDaemonCascadeIds.add(conv.id)
                        sendRes = agyHubClient.sendUserPrompt(
                            cascadeId = conv.id,
                            text = userPrompt,
                            modelEnum = modelEnum,
                            autoExecutionPolicy = currentAutoExecPolicy,
                            media = mediaItems,
                            hubUrl = hubUrl,
                            deliveryStrategy = deliveryStrategy,
                            clientMessageId = clientMessageId,
                            cloud = conv.isCloud,
                            planningMode = securityManager.effectivePlanningMode(),
                        )
                    }
                }
            }

            if (sendRes.isSuccess) {
                if (!queued) onAccepted?.invoke(conv.id)
                isPromptInFlight = false
            } else if (queued) {
                failQueued(sendRes.exceptionOrNull()?.message ?: "Failed to send message")
            } else {
                val rawErr = sendRes.exceptionOrNull()?.message ?: "Failed to send message"
                // a cloud chat: Google's limits (busy, daily VM time, chat limits) in plain words
                val err = if (conv.isCloud) AgyCloud.friendlyError(rawErr) else rawErr
                Log.e("ChatViewModel", "sendUserPrompt final error: $rawErr")
                val isAuthErr = err.contains("auth", ignoreCase = true) || rawErr.contains("auth", ignoreCase = true)
                val isQuotaErr = err.contains("quota", ignoreCase = true) || err.contains("credit", ignoreCase = true) || err.contains("429")
                val isModelErr = err.contains("model not found", ignoreCase = true)
                val isConnErr = err.contains("connect", ignoreCase = true) || err.contains("network", ignoreCase = true)
                val formattedErr = ChatErrorPresentation(
                    title = when {
                        conv.isCloud -> application.getString(R.string.onboarding_chat_agy_cloud_agent_title)
                        isAuthErr -> application.getString(R.string.onboarding_chat_agy_auth_required_title)
                        isQuotaErr -> application.getString(R.string.onboarding_chat_agy_quota_exceeded_title)
                        isModelErr -> application.getString(R.string.onboarding_chat_agy_model_not_found_title)
                        isConnErr -> application.getString(R.string.onboarding_chat_agy_server_conn_error_title)
                        else -> application.getString(R.string.onboarding_chat_agy_delivery_error_title)
                    },
                    userMessage = when {
                        conv.isCloud -> err
                        isAuthErr -> application.getString(R.string.onboarding_chat_agy_auth_required_detail)
                        isQuotaErr -> application.getString(R.string.onboarding_chat_agy_quota_exceeded_detail)
                        isModelErr -> application.getString(R.string.onboarding_chat_agy_model_not_found_detail)
                        isConnErr -> application.getString(R.string.onboarding_chat_agy_server_conn_error_detail)
                        else -> application.getString(R.string.onboarding_chat_agy_delivery_error_detail)
                    },
                    shortError = err,
                    fullError = rawErr
                ).marker()
                withContext(Dispatchers.Main) {
                    clearOptimisticSend()
                    _isServerOnline.value = false
                    isPromptInFlight = false
                    _isStreaming.value = false
                    hasSeenTurnActivity = false
                    trajectoryEngine.cancelRunning()
                    updateAssistantMessage(
                        msgId = assistantMsgId,
                        content = formattedErr,
                        isStreaming = false,
                        forceImmediate = true
                    )
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (!deliveryAttempted) onNotSent?.invoke(conv.id)
            Log.e("ChatViewModel", "sendUserPrompt exception: ${e.message}", e)
            if (queued) {
                failQueued(e.message ?: "未知错误")
                return@launch
            }
            val errorMessage = e.message ?: "未知错误"
            val formattedErr = ChatErrorPresentation(
                title = application.getString(R.string.onboarding_chat_agy_execution_failed_title),
                userMessage = application.getString(R.string.onboarding_chat_agy_execution_failed_detail),
                shortError = errorMessage,
                fullError = e.stackTraceToString()
            ).marker()
            withContext(Dispatchers.Main) {
                clearOptimisticSend()
                _isServerOnline.value = false
                isPromptInFlight = false
                _isStreaming.value = false
                hasSeenTurnActivity = false
                trajectoryEngine.cancelRunning()
                updateAssistantMessage(
                    msgId = assistantMsgId,
                    content = formattedErr,
                    isStreaming = false,
                    forceImmediate = true
                )
            }
        }
    }
}

internal fun AgyChatBackend.updateAssistantMessage(
    msgId: String,
    content: String,
    thought: String? = null,
    thoughtDuration: Long? = null,
    toolCalls: List<ai.antigem.domain.model.ToolCall> = emptyList(),
    isStreaming: Boolean,
    tokenUsage: ai.antigem.domain.model.TokenUsage? = null,
    rawPayload: String? = null,
    forceImmediate: Boolean = false
) {
    val now = System.currentTimeMillis()
    if (!forceImmediate && isStreaming && (now - lastStreamUpdateTime < 30)) {
        return
    }
    lastStreamUpdateTime = now
    // Auto-extract chat title if present
    if (content.contains("<chat_title>", ignoreCase = true)) {
        val titleMatch = Regex("<chat_title>([\\s\\S]*?)</chat_title>", RegexOption.IGNORE_CASE).find(content)
        if (titleMatch != null) {
            val extractedTitle = titleMatch.groupValues[1].trim().replace("\"", "").replace("'", "")
            val conv = _currentConversation.value
            if (conv != null && extractedTitle.isNotBlank() && conv.title != extractedTitle) {
                val updated = conv.copy(title = extractedTitle)
                _currentConversation.value = updated
                _conversations.value = _conversations.value.map { if (it.id == updated.id) updated else it }
            }
        }
    }

    val list = _messages.value.toMutableList()
    val index = list.indexOfFirst { it.id == msgId }
    if (index >= 0) {
        val existing = list[index]
        val finalToolCalls = if (toolCalls.isNotEmpty()) toolCalls else existing.toolCalls
        list[index] = existing.copy(
            content = content,
            thoughtText = thought?.ifEmpty { null } ?: existing.thoughtText,
            thoughtDurationMs = thoughtDuration ?: existing.thoughtDurationMs,
            toolCalls = finalToolCalls,
            isStreaming = isStreaming,
            tokenUsage = tokenUsage ?: existing.tokenUsage,
            rawPayload = rawPayload ?: existing.rawPayload
        )
        _messages.value = list
        android.util.Log.d("PERF_TRACE", "🌊 [Streaming Emit] ID=${msgId.take(8)}, len=${content.length}, isStreaming=$isStreaming")
    } else {
        val conv = _currentConversation.value
        if (conv != null) {
            val newMsg = ChatMessage(
                id = msgId,
                conversationId = conv.id,
                role = MessageRole.ASSISTANT,
                content = content,
                toolCalls = toolCalls,
                isStreaming = isStreaming
            )
            list.add(newMsg)
            _messages.value = list
        }
    }
}

internal fun AgyChatBackend.stopStreamingImpl() {
    val conv = _currentConversation.value ?: return
    val pinned = pinCascadeAction(conv.id) ?: return
    val origin = conversationQueueOrigin(conv.id)
    backendScope.launch(pinned) {
        val result = agyHubClient.cancelCascadeInvocation(conv.id, origin.hub)
        if (result.isFailure) {
            uiHooks.onErrorMessage("无法确认 AGY 已取消任务：${result.exceptionOrNull()?.message ?: "原生服务未确认"}")
            return@launch
        }
        // A supplement still waiting for its native echo will not be delivered into a canceled turn.
        dropPendingSupplements(conv.id)
        if (_optimisticSend.value?.conversationId == conv.id) clearOptimisticSend()
        // A confirmed cancel settles the foreground turn now; background work remains visible
        // through the native frames that keep arriving on the persistent stream.
        trajectoryEngine.cancelRunning()
        _isStreaming.value = false
        if (activeStreamConversationId == conv.id) {
            _streamRun.value = StreamRunState(
                conv.id,
                loopRunning = false,
                fullyIdle = _streamRun.value?.takeIf { it.conversationId == conv.id }?.fullyIdle ?: true,
            )
        }
        // RPC success acknowledges cancellation, not termination of all work.
        // Keep receiving native trajectory state, including final tool updates.
        if (_currentConversation.value?.id == conv.id && conversationQueueOrigin(conv.id) == origin &&
            (activeStreamConversationId != conv.id || persistentStreamJob?.isActive != true)) {
            startPersistentStream(conv.id)
        }
    }
}
