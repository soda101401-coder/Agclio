package ai.antigem.data.agent.claude

import android.app.Application
import android.util.Log
import ai.antigem.data.agent.AgentChatBackend
import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.local.LocalServerManager
import ai.antigem.core.resources.R
import ai.antigem.data.agent.updateConversationRow
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.AgentCoalescingTask
import ai.antigem.data.agent.mergeAgentConversations
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ContextTokenGroup
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ToolCall
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import ai.antigem.data.agent.claude.ClaudeChatBackend.*
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.APP_COMMANDS
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.HIDDEN_COMMANDS
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.IMAGE_TYPES
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.INLINE_IMAGE_BYTES
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.PERMISSION_MODES
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.STARTUP_NOTICE_DELAY_MS
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.TAG
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.providerOf
import ai.antigem.data.agent.claude.ClaudeChatBackend.Companion.rawModel

internal fun ClaudeChatBackend.sendMessageWithReceiptImpl(content: String, onNotSent: (String) -> Unit, onAccepted: (String) -> Unit): Boolean {
    val atts = store.attachments.value
    if (content.isBlank() && atts.isEmpty()) return false
    val conv = store.currentConversation.value ?: return false
    if (conv.agent != AgentKind.CLAUDE) return false
    if (ClaudeTranscript.isSubagentId(conv.id)) { _controlMessages.tryEmit("子智能体聊天只能查看"); return false }
    if (atts.isNotEmpty()) store.attachments.value = emptyList()
    sendPrompt(conv, content.trim(), atts, onAccepted, onNotSent)
    return true
}

/** Only the attachment that prepared this frame may write it or place it in its reconnect outbox. */
internal fun ClaudeChatBackend.sendPreparedPrompt(id: String, revision: Long, frame: String): Boolean {
    if (!ownsSelectedAttachment(id, revision)) return false
    ensureConnected(id)
    send(frame)
    return true
}

internal fun ClaudeChatBackend.sendPrompt(conv: Conversation, text: String, atts: List<ChatAttachment>,
    onAccepted: ((String) -> Unit)? = null, onNotSent: ((String) -> Unit)? = null) {
    val displayText = text.ifBlank { if (atts.any { it.isImage }) "Image" else "Attachment" }
    val title = if (conv.title == "New Chat" || conv.title.isBlank()) {
        val first = ai.antigem.data.remote.PromptExpansion.collapse(displayText).lines().firstOrNull { it.isNotBlank() } ?: "Chat"
        first.take(40) + if (first.length > 40) "..." else ""
    } else conv.title
    val targetModelId = _selectedModelId.value
    val updated = conv.copy(title = title, updatedAt = System.currentTimeMillis(), modelId = targetModelId)
    if (title != conv.title || targetModelId != conv.modelId) {
        store.currentConversation.value = updated
    }
    _runState.value = AgentRunSnapshot(conversationId = conv.id, agent = AgentKind.CLAUDE, phase = AgentRunPhase.WAITING_MODEL)
    _isTurnActive.value = true
    _isStreaming.value = true
    _needsLogin.value = false

    val uuid = UUID.randomUUID().toString()
    backendScope.launch(worker) {
        upsertLocal(updated)
        if (store.currentConversation.value?.let { it.id == conv.id && it.agent == AgentKind.CLAUDE } != true) {
            onNotSent?.invoke(conv.id)
            return@launch
        }
        if (attachedId != conv.id) {
            detachLocked()
            transcript.reset(conv.id)
            attachedId = conv.id
        }
        val revision = attachmentRevision
        fun sendOrRecover(frame: String) {
            if (!sendPreparedPrompt(conv.id, revision, frame)) {
                contextReceipts.remove(uuid)
                dequeue(conv.id, uuid)
                onNotSent?.invoke(conv.id)
            }
        }
        // A live, generation-pinned native socket is already the send
        // binding. Enter recovery/launch only when it is not available.
        val dotDisableTools = ai.antigem.data.context.DotSessionProfileRegistry
            .resolve(conv)?.disableTools == true
        if (!dotDisableTools) {
            ensureMemoryMcpAttached().onFailure {
                Log.w(TAG, "Unable to attach shared memory MCP", it)
            }
            ensureWebPreviewMcpAttached().onFailure {
                Log.w(TAG, "Unable to attach web preview MCP", it)
            }
        }
        val cwd = conv.workspaceUri.removePrefix("file://").takeIf { it.isNotBlank() }
        val teamSetup = if (!dotDisableTools && !AuthPreferences.isRemoteEndpoint() && !processLive &&
            !localTeam.isRegistered(conv.id) && cwd != null) {
            localTeam.enrollForRoot(conv, cwd)
        } else null
        if (!ownsSelectedAttachment(conv.id, revision)) {
            teamSetup?.first?.let { withContext(kotlinx.coroutines.NonCancellable) { localTeam.revoke(it) } }
            onNotSent?.invoke(conv.id)
            return@launch
        }
        val prepared = if (!AuthPreferences.isRemoteEndpoint() && processLive &&
            socketJob?.isActive == true && socket?.isCurrent() == true) {
            Result.success(false)
        } else client.prepareSend(conv.id, spawnConfig(mcpConfig = teamSetup?.second), isOnDisk(conv.id))
        if (!ownsSelectedAttachment(conv.id, revision)) {
            teamSetup?.first?.let { withContext(kotlinx.coroutines.NonCancellable) { localTeam.revoke(it) } }
            onNotSent?.invoke(conv.id)
            return@launch
        }
        if (prepared.isFailure) {
            teamSetup?.first?.let { withContext(kotlinx.coroutines.NonCancellable) { localTeam.revoke(it) } }
            onNotSent?.invoke(conv.id)
            if (!ownsSelectedAttachment(conv.id, revision)) return@launch
            transcript.addLocalUserMessage(uuid, displayText, atts)
            transcript.addError("Claude Code 未启动", prepared.exceptionOrNull()?.message ?: "会话绑定失败")
            transcript.endTurn()
            emitNow()
            return@launch
        }
        if (teamSetup != null && cwd != null) {
            val registered = localTeam.registerRoot(
                conv,
                cwd,
                _selectedModelId.value.ifBlank { "default" },
                teamSetup.first,
            )
            if (!registered) {
                withContext(kotlinx.coroutines.NonCancellable) { localTeam.revoke(teamSetup.first) }
            }
        }
        val checkpointRuntime = if (AuthPreferences.isRemoteEndpoint()) null else
            runCatching { ai.antigem.data.local.RustClaudeRuntime.runtimeIdForSession(application, conv.id) }.getOrNull()
        val checkpointStorage = if (AuthPreferences.isRemoteEndpoint() || checkpointRuntime != null)
            ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope(checkpointRuntime) else null
        if (!ownsSelectedAttachment(conv.id, revision)) {
            onNotSent?.invoke(conv.id)
            return@launch
        }
        if (prepared.getOrThrow()) {
            contextReceipts.clear()
            socketJob?.cancel()
            socketJob = null
            socket?.close()
            socket = null
            outbox.clear()
            lastSeq = -1
            processLive = false
        }
        ai.antigem.data.files.AttachedFiles.rememberMessage(application, conv.id, "claude", uuid, atts)
        if (onAccepted != null) {
            contextReceipts[uuid] = conv.id to onAccepted
            while (contextReceipts.size > 128) contextReceipts.remove(contextReceipts.keys.first())
        }
        val wireText = prependWorkspaceAgentsIfNeeded(conv, text, checkpointRuntime)
        if (!ownsSelectedAttachment(conv.id, revision)) {
            contextReceipts.remove(uuid)
            onNotSent?.invoke(conv.id)
            return@launch
        }
        if (processLive && transcript.isTurnActive) {
            // Claude is replying: the CLI queues it (command_lifecycle "queued") and delivers it at the next tool
            // boundary, or as the next turn. Its replay adds it to the chat once it is delivered ("started").
            synchronized(queuedByChat) {
                queuedByChat.getOrPut(conv.id) { LinkedHashMap() }[uuid] = ai.antigem.domain.model.QueuedMessage(
                    id = uuid,
                    text = displayText,
                    attachmentCount = atts.size,
                    canSendNow = true, // interrupts the current reply; the CLI then runs the queued message
                    canDelete = true,
                    interruptsCurrentTurn = true
                )
            }
            publishQueue()
            // project checkpoint (when on): sent while Claude works, so marked mid-turn; its reply never waits for it
            if (checkpointStorage != null) ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurnInBackground(AgentKind.CLAUDE, conv.id, conv.workspaceUri, uuid, displayText, storage = checkpointStorage)
            val frame = ClaudeJson.encodeToString(ClaudeUserMessage(uuid = uuid, message = ClaudeOutgoingMessage(buildBlocks(wireText, atts))))
            sendOrRecover(frame)
            return@launch
        }
        transcript.addLocalUserMessage(uuid, displayText, atts)
        if (!processLive) {
            awaitingProcess = true
            startupNoticeJob?.cancel()
            startupNoticeJob = backendScope.launch(worker) {
                delay(STARTUP_NOTICE_DELAY_MS)
                if (awaitingProcess) _startupStatus.value = "正在启动 Claude Code…"
            }
        }
        emitNow()
        // project checkpoint (when on): the files right before Claude gets the message. Suspend on IO
        // instead of runBlocking so the single-threaded worker stays responsive for events/cancel.
        if (checkpointStorage != null && ai.antigem.data.checkpoint.ProjectCheckpoints.mayCheckpoint(conv.workspaceUri, checkpointStorage)) {
            withContext(Dispatchers.IO) {
                ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurn(AgentKind.CLAUDE, conv.id, conv.workspaceUri, uuid, displayText, storage = checkpointStorage)
            }
        }
        val frame = ClaudeJson.encodeToString(ClaudeUserMessage(uuid = uuid, message = ClaudeOutgoingMessage(buildBlocks(wireText, atts))))
        sendOrRecover(frame)
    }
}

/**
 * Claude Code does not natively read workspace `AGENTS.md`. Bridge the unified project
 * instructions as a hidden first-message block (re-sent on edit or after compaction) so
 * one project-level `AGENTS.md` applies across every engine without creating `CLAUDE.md`.
 */
internal suspend fun ClaudeChatBackend.prependWorkspaceAgentsIfNeeded(
    conv: Conversation,
    text: String,
    runtimeId: String?,
): String {
    if (AuthPreferences.isRemoteEndpoint() || text.trimStart().startsWith("/")) return text
    val workspace = conv.workspaceUri.removePrefix("file://").trimEnd('/').takeIf { it.isNotBlank() } ?: return text
    val manager = ai.antigem.data.agent.agy.AgyNativeConfigManager(application)
    val target = ai.antigem.data.agent.agy.AgyNativeConfigTarget(
        ai.antigem.data.agent.agy.AgyNativeConfigKind.AGENTS_MD,
        workspace = workspace,
    )
    val snap = runCatching {
        if (runtimeId != null) manager.inspectForRuntime(target, runtimeId) else manager.inspect(target)
    }.getOrNull() ?: return text
    val body = snap.text.trim()
    if (!snap.exists || body.isEmpty()) return text
    val fp = java.security.MessageDigest.getInstance("SHA-256")
        .digest(body.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    val alreadySent = synchronized(workspaceAgentsDelivered) { workspaceAgentsDelivered[conv.id] == fp }
    if (alreadySent) return text
    synchronized(workspaceAgentsDelivered) {
        workspaceAgentsDelivered.remove(conv.id)
        workspaceAgentsDelivered[conv.id] = fp
        while (workspaceAgentsDelivered.size > 200) workspaceAgentsDelivered.remove(workspaceAgentsDelivered.keys.first())
    }
    val note = "[Agclio project instructions from workspace AGENTS.md — apply these project-wide instructions to this conversation.]\n\n$body"
    return ai.antigem.data.remote.PromptExpansion.labeled("", note) + text
}

/** Synchronize the shared MCP before a new Claude process starts; never overwrite another server. */
internal suspend fun ClaudeChatBackend.ensureMemoryMcpAttached(): Result<Boolean> = runCatching {
    if (processLive || AuthPreferences.isRemoteEndpoint()) return@runCatching false
    val runtimeId = ai.antigem.data.local.RuntimeEnvironments.current(application).id
    val existing = client.mcpServers(targetRuntimeId = runtimeId).getOrThrow().servers
        .firstOrNull { it.name == ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME }
    suspend fun removeExisting() {
        client.removeMcpServer(
            ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
            scope = "user",
            cwd = null,
            targetRuntimeId = runtimeId,
        ).getOrThrow().also { check(it.success) { "Claude shared memory MCP removal failed" } }
    }
    ai.antigem.data.agent.extensions.reconcileLocalMemoryMcp(
        context = application,
        agent = AgentKind.CLAUDE,
        runtimeId = runtimeId,
        existingPresent = existing != null,
        existingConfig = existing?.config,
        onRemove = { removeExisting() },
        onUpsert = { endpoint, replacing ->
            if (replacing) removeExisting()
            client.addMcpServer(
                ClaudeMcpAddRequest(
                    name = ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
                    scope = "user",
                    transport = "http",
                    url = endpoint.url,
                    headers = endpoint.headers,
                ),
                targetRuntimeId = runtimeId,
            ).getOrThrow().also { check(it.success) { "Claude shared memory MCP add failed" } }
        },
    )
}

/** Synchronize the local Web Dev Preview MCP before a new Claude process starts. */
internal suspend fun ClaudeChatBackend.ensureWebPreviewMcpAttached(): Result<Boolean> = runCatching {
    if (processLive || AuthPreferences.isRemoteEndpoint()) return@runCatching false
    val runtimeId = ai.antigem.data.local.RuntimeEnvironments.current(application).id
    val existing = client.mcpServers(targetRuntimeId = runtimeId).getOrThrow().servers
        .firstOrNull { it.name == ai.antigem.data.agent.extensions.WEB_PREVIEW_MCP_NAME }
    suspend fun removeExisting() {
        client.removeMcpServer(
            ai.antigem.data.agent.extensions.WEB_PREVIEW_MCP_NAME,
            scope = "user",
            cwd = null,
            targetRuntimeId = runtimeId,
        ).getOrThrow().also { check(it.success) { "Claude web preview MCP removal failed" } }
    }
    ai.antigem.data.agent.extensions.reconcileLocalWebPreviewMcp(
        context = application,
        agent = AgentKind.CLAUDE,
        existingPresent = existing != null,
        existingConfig = existing?.config,
        onRemove = { removeExisting() },
        onUpsert = { endpoint, replacing ->
            if (replacing) removeExisting()
            client.addMcpServer(
                ClaudeMcpAddRequest(
                    name = ai.antigem.data.agent.extensions.WEB_PREVIEW_MCP_NAME,
                    scope = "user",
                    transport = "http",
                    url = endpoint.url,
                    headers = endpoint.headers,
                ),
                targetRuntimeId = runtimeId,
            ).getOrThrow().also { check(it.success) { "Claude web preview MCP add failed" } }
        },
    )
}


internal fun ClaudeChatBackend.publishQueue() {
    val id = attachedId ?: store.currentConversation.value?.id
    _queuedMessages.value = synchronized(queuedByChat) { id?.let { queuedByChat[it]?.values?.toList() }.orEmpty() }
}

/** A queued message was delivered (or dropped): out of the queue. */
internal fun ClaudeChatBackend.dequeue(chatId: String?, uuid: String) {
    chatId ?: return
    val removed = synchronized(queuedByChat) { queuedByChat[chatId]?.remove(uuid) != null }
    if (removed) publishQueue()
}

/** The process is gone: the open chat's queued messages were never delivered. */
internal fun ClaudeChatBackend.dropQueued(reason: String) {
    val dropped = synchronized(queuedByChat) { attachedId?.let { queuedByChat.remove(it) } }
    if (dropped.isNullOrEmpty()) return
    publishQueue()
    transcript.addError(
        if (dropped.size == 1) "排队消息未发送" else "${dropped.size} 条排队消息未发送",
        reason + "\n\n" + dropped.values.joinToString("\n") { "• " + it.text.take(120) }
    )
}

/** "Send now": interrupts the current reply; the CLI then runs the queued messages. */
internal fun ClaudeChatBackend.sendQueuedNowImpl(id: String) {
    val chatId = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE }?.id ?: return
    backendScope.launch(worker) {
        if (attachedId != chatId || store.currentConversation.value?.id != chatId) return@launch
        if (synchronized(queuedByChat) { queuedByChat[chatId]?.containsKey(id) == true })
            interruptAttachedTurn()
    }
}

/** Removes a pending queued user message via Claude Code's `cancel_async_message` control request. */
internal fun ClaudeChatBackend.deleteQueuedImpl(id: String) {
    val chatId = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE }?.id ?: return
    backendScope.launch(worker) {
        if (attachedId != chatId || store.currentConversation.value?.id != chatId) return@launch
        if (synchronized(queuedByChat) { queuedByChat[chatId]?.containsKey(id) != true }) return@launch
        val reply = request(
            ClaudeControlRequestBody(subtype = "cancel_async_message", message_uuid = id),
            timeoutMs = 10_000
        )
        when {
            reply == null -> _controlMessages.tryEmit("取消排队消息超时，请稍后重试")
            reply.subtype == "error" -> _controlMessages.tryEmit(
                reply.error?.takeIf { it.isNotBlank() } ?: "当前 Claude Code CLI 版本暂不支持取消排队消息"
            )
            else -> {
                val cancelled = (reply.response?.get("cancelled") as? JsonPrimitive)
                    ?.takeUnless { it.isString }?.booleanOrNull
                val returnedId = reply.response?.get("message_uuid")
                when {
                    reply.subtype != "success" || cancelled == null ||
                        (returnedId != null && returnedId != JsonPrimitive(id)) ->
                        _controlMessages.tryEmit("未收到排队消息的取消确认")
                    !cancelled -> _controlMessages.tryEmit("该排队消息已进入执行，无法取消")
                    else -> {
                        contextReceipts.remove(id)
                        dequeue(chatId, id)
                    }
                }
            }
        }
    }
}

internal fun ClaudeChatBackend.stopStreamingImpl() {
    val chatId = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE }?.id ?: return
    backendScope.launch(worker) {
        if (attachedId == chatId) interruptAttachedTurn()
    }
}

internal suspend fun ClaudeChatBackend.interruptAttachedTurn() {
    if (socket == null) {
        awaitingProcess = false
        endCompactingNotice()
        clearStartupNotice()
        transcript.endTurn()
        emitNow()
        return
    }
    sendControl(ClaudeControlRequestBody(subtype = "interrupt"))
}


// ------------------------------------------------------------------ approvals, plans & questions

internal fun ClaudeChatBackend.approveToolImpl(toolCall: ToolCall) = respondTool(toolCall.id) { p ->
    ClaudePermissionResult(behavior = "allow", updatedInput = p.input, toolUseID = p.toolUseId) to "RUNNING"
}

/** Allow and remember: applies the CLI's [suggestionIndex]-th permission suggestion (a rule, a directory, a mode). */
internal fun ClaudeChatBackend.approveToolAlwaysImpl(toolUseId: String, suggestionIndex: Int) = respondTool(toolUseId) { p ->
    val suggestion = p.suggestions?.getOrNull(suggestionIndex)
    ClaudePermissionResult(
        behavior = "allow",
        updatedInput = p.input,
        updatedPermissions = suggestion?.let { JsonArray(listOf(it)) },
        toolUseID = p.toolUseId
    ) to "RUNNING"
}

internal fun ClaudeChatBackend.rejectToolImpl(toolCall: ToolCall, reason: String? = null) = rejectToolById(toolCall.id, reason)

internal fun ClaudeChatBackend.rejectToolByIdImpl(toolUseId: String, reason: String?, interrupt: Boolean = false) = respondTool(toolUseId) { p ->
    val message = reason?.takeIf { it.isNotBlank() } ?: "User rejected this tool call."
    ClaudePermissionResult(behavior = "deny", message = message, interrupt = interrupt.takeIf { it }, toolUseID = p.toolUseId) to "REJECTED"
}

/** The native permission response approves ExitPlanMode and changes mode atomically. */
internal fun ClaudeChatBackend.approvePlanImpl(toolUseId: String, nextMode: String) {
    if (nextMode !in setOf("acceptEdits", "default", "auto")) return
    respondTool(toolUseId) { p ->
        ClaudePermissionResult(behavior = "allow", updatedInput = p.input, toolUseID = p.toolUseId,
            updatedPermissions = JsonArray(listOf(buildJsonObject {
                put("type", "setMode")
                put("mode", nextMode)
                put("destination", "session")
            }))) to "RUNNING"
    }
}

/** Plan rejected: Claude keeps planning with the feedback. */
internal fun ClaudeChatBackend.keepPlanningImpl(toolUseId: String, feedback: String) = rejectToolById(
    toolUseId,
    feedback.ifBlank { "The user wants you to keep planning. Revise the plan before calling ExitPlanMode again." }
)

internal fun ClaudeChatBackend.submitChoicesImpl(toolCall: ToolCall, responses: List<AskQuestionResponseItemDto>, summaryDisplay: String) {
    backendScope.launch(worker) {
        val p = transcript.pendingFor(toolCall.id) ?: return@launch
        if (p.toolName != "AskUserQuestion") return@launch
        val input = claudeQuestionInput(p.input, responses, sessionFlags.value.reportsUnanswered) ?: return@launch
        if (!respond(p.requestId, ClaudePermissionResult(behavior = "allow", updatedInput = input, toolUseID = p.toolUseId))) return@launch
        transcript.markPermissionAnswered(p.toolUseId, "RUNNING", summaryDisplay)
        emitNow()
    }
}

internal fun ClaudeChatBackend.skipChoicesImpl(toolCall: ToolCall) = respondTool(toolCall.id) { p ->
    val input = checkNotNull(claudeQuestionInput(p.input, null, sessionFlags.value.reportsUnanswered))
    ClaudePermissionResult(behavior = "allow", updatedInput = input, toolUseID = p.toolUseId) to "RUNNING"
}

internal fun ClaudeChatBackend.cancelChoicesImpl(toolCall: ToolCall) = respondTool(toolCall.id) { p ->
    ClaudePermissionResult(behavior = "deny", message = "The user cancelled the question.", interrupt = true, toolUseID = p.toolUseId) to "REJECTED"
}

internal fun ClaudeChatBackend.respondTool(toolUseId: String, build: (ClaudeTranscript.PendingPermission) -> Pair<ClaudePermissionResult, String>) {
    backendScope.launch(worker) {
        val p = transcript.pendingFor(toolUseId) ?: return@launch
        val (result, status) = build(p)
        if (!respond(p.requestId, result)) return@launch
        transcript.markPermissionAnswered(p.toolUseId, status, result.message?.takeIf { status == "REJECTED" })
        emitNow()
    }
}

// ------------------------------------------------------------------ edit / regenerate / rewind / export

/**
 * Edits the prompt with [userMessageId] in place, like the CLI's rewind: the chat is cut right before that
 * prompt (the next message continues from there) and the prompt text is returned for the input box. With
 * [restoreCode], files changed since that prompt are restored first.
 */
internal fun ClaudeChatBackend.editMessageImpl(userMessageId: String, restoreCode: Boolean, onRestored: (String) -> Unit) {
    val conv = store.currentConversation.value ?: return
    val userUuid = userMessageId.removePrefix("user_")
    backendScope.launch(worker) {
        if (attachedId != conv.id) return@launch
        val text = transcript.userText(userUuid).orEmpty()
        if (restoreCode) rewindFilesLocked(userUuid)
        if (rewindLocked(conv.id, userUuid)) withContext(Dispatchers.Main) {
            if (store.currentConversation.value?.id == conv.id) onRestored(text)
        }
    }
}

/** Regenerates the reply [assistantMessageId]: the chat is cut before its prompt and that prompt is sent again. */
internal fun ClaudeChatBackend.regenerateImpl(assistantMessageId: String) {
    val conv = store.currentConversation.value ?: return
    backendScope.launch(worker) {
        if (attachedId != conv.id) return@launch
        val userUuid = transcript.userBefore(assistantMessageId) ?: return@launch
        val text = transcript.userText(userUuid).orEmpty()
        val attachments = transcript.userAttachments(userUuid)
        val direct = attachments.filterNot { it.reference }
        val ready = withContext(Dispatchers.IO) {
            direct.mapNotNull { ai.antigem.data.files.AttachedFiles.prepareForSend(application, it) }
        }
        if (ready.size != direct.size) {
            _controlMessages.tryEmit("部分历史附件已不可读取，请编辑消息后重新选择。")
            return@launch
        }
        val refs = ai.antigem.data.files.AttachedFiles.refsOf(attachments)
        val prompt = if (refs.isEmpty()) text else listOf(text, ai.antigem.data.files.AttachedFiles.block(refs))
            .filter { it.isNotBlank() }.joinToString("\n\n")
        if (rewindLocked(conv.id, userUuid)) {
            withContext(Dispatchers.Main) {
                store.currentConversation.value?.takeIf { it.id == conv.id }?.let { sendPrompt(it, prompt, ready) }
            }
        }
    }
}

/** Cuts chat [id] right before the prompt [userUuid] on the bridge and reloads it. */
internal suspend fun ClaudeChatBackend.rewindLocked(id: String, userUuid: String): Boolean {
    _isLoadingConversation.value = true
    val res = client.rewind(id, userUuid).mapCatching { if (!it.success) error(it.error ?: "桥接服务拒绝了请求") }
    if (res.isFailure) {
        _isLoadingConversation.value = false
        _controlMessages.tryEmit("无法编辑此消息：${res.exceptionOrNull()?.message}")
        return false
    }
    if (store.currentConversation.value?.id != id) return false
    detachLocked()
    attachedId = id
    loadAndAttach(id)
    return true
}

internal suspend fun ClaudeChatBackend.rewindFilesLocked(userUuid: String, dryRun: Boolean = false): ClaudeRewindResult? {
    val id = attachedId ?: return null
    ensureConnected(id)
    val reply = request(ClaudeControlRequestBody(subtype = "rewind_files", user_message_id = userUuid, dry_run = dryRun)) ?: return null
    return reply.response?.let { runCatching { ClaudeJson.decodeFromJsonElement<ClaudeRewindResult>(it) }.getOrNull() }
        ?: ClaudeRewindResult(error = reply.error)
}

/** The conversation as plain text (the CLI's /export format). */
internal fun ClaudeChatBackend.exportConversationImpl(onResult: (ClaudeExportResult?) -> Unit) {
    backendScope.launch(worker) {
        val id = attachedId
        val res = if (id == null) null else {
            ensureConnected(id)
            request(ClaudeControlRequestBody(subtype = "export_conversation"))?.response
                ?.let { runCatching { ClaudeJson.decodeFromJsonElement<ClaudeExportResult>(it) }.getOrNull() }
        }
        withContext(Dispatchers.Main) { onResult(res) }
    }
}

/**
 * The prompt's content blocks. Images (already shrunk by the app) go inline, so Claude sees them directly. Other
 * files never come here as data: the message's text lists them by path (see AttachedFiles) and Claude opens them
 * in place with its tools.
 */
internal fun ClaudeChatBackend.buildBlocks(text: String, atts: List<ChatAttachment>): List<ClaudeContentBlock> {
    val blocks = mutableListOf<ClaudeContentBlock>()
    val notes = mutableListOf<String>()
    for (a in atts) {
        val b64 = a.base64
        if (a.reference && b64.isNullOrBlank()) continue
        val mime = a.mimeType?.lowercase().orEmpty()
        if (b64.isNullOrBlank()) {
            notes.add("[Attachment ${a.name} could not be read]")
            continue
        }
        if (mime in IMAGE_TYPES && b64.length * 3L / 4 <= INLINE_IMAGE_BYTES) {
            blocks.add(ClaudeContentBlock(type = "image", source = ClaudeBlockSource("base64", mime, b64)))
            continue
        }
        val inlineText = ai.antigem.data.files.AttachedFiles.decodeInlineText(a)
        if (inlineText != null) {
            blocks.add(ClaudeContentBlock(type = "text", text = "Attached file: ${a.name}\n$inlineText"))
            continue
        }
        notes.add("[Attachment ${a.name} could not be sent]")
    }
    val fullText = (notes + listOf(text))
        .filter { it.isNotBlank() }
        .joinToString("\n\n")
    if (fullText.isNotBlank() || blocks.isEmpty()) blocks.add(ClaudeContentBlock(type = "text", text = fullText.ifBlank { " " }))
    return blocks
}

/** Native AskUserQuestion input: single picks retain notes; multi-select answers use CLI quoting. */
internal fun claudeQuestionInput(
    input: JsonObject,
    responses: List<AskQuestionResponseItemDto>?,
    reportsUnanswered: Boolean
): JsonObject? {
    val questions = ClaudeTranscript.questionnaireFrom(input).questions
    if (responses != null && (questions.size != responses.size ||
            questions.zip(responses).any { (q, r) -> q.prompt != r.question })) return null
    val answers = linkedMapOf<String, JsonElement>()
    val annotations = linkedMapOf<String, JsonElement>()
    for ((index, q) in questions.withIndex()) {
        val response = responses?.get(index)
        val selected = if (response == null || response.skipped == true) emptyList() else
            response.selectedOptionIds.orEmpty().map { id -> q.options.find { it.id == id }?.label ?: return null }
        val note = response?.takeUnless { it.skipped == true }?.writeInResponse?.trim().orEmpty()
        if (!q.isMultiSelect && selected.size > 1) return null
        val answer = if (q.isMultiSelect) {
            (selected + listOfNotNull(note.takeIf { it.isNotEmpty() })).joinToString(", ") {
                if (it.contains(", ") || it.contains('"')) JsonPrimitive(it).toString() else it
            }
        } else selected.firstOrNull() ?: note
        if (answer.isNotEmpty()) {
            answers[q.prompt] = JsonPrimitive(answer)
            if (!q.isMultiSelect && selected.isNotEmpty() && note.isNotEmpty())
                annotations[q.prompt] = buildJsonObject { put("notes", note) }
        } else if (reportsUnanswered) {
            annotations[q.prompt] = buildJsonObject { put("unanswered", if (responses == null) "dismissed" else "skipped") }
        }
    }
    return JsonObject((input - "annotations") + ("answers" to JsonObject(answers)) +
        if (annotations.isEmpty()) emptyMap() else mapOf("annotations" to JsonObject(annotations)))
}
