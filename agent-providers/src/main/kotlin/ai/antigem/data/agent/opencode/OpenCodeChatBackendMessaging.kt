package ai.antigem.data.agent.opencode

import ai.antigem.data.preferences.AuthPreferences
import android.util.Log
import ai.antigem.data.agent.withDraftWorkspace
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.SessionUsageSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ai.antigem.data.agent.opencode.OpenCodeChatBackend.*
import ai.antigem.data.agent.opencode.OpenCodeChatBackend.Companion.TAG
import ai.antigem.data.agent.opencode.OpenCodeChatBackend.Companion.newId

internal fun OpenCodeChatBackend.startNewChatImpl() {
    conversationLoadJob?.cancel()
    conversationLoadJob = null
    childInteractionRefresh.cancel()
    _childInteractions.value = emptyList()
    clearNativeInbox()
    _nativeRevert.value = null
    restoreCachedModelsIfEmpty(currentCatalogOrigin())
    val id = newId("ses", descending = true)
    val conv = Conversation(
        id = id,
        title = "New Chat",
        modelId = _selectedModelId.value,
        sessionId = id,
        agent = AgentKind.OPENCODE
    ).withDraftWorkspace(ai.antigem.data.agent.nativeDraftWorkspace(application))
    _selectedModelId.value = prefs.model.value.takeIf { p -> _availableModels.value.any { it.id == p } }
        ?: defaultModelId?.takeIf { d -> _availableModels.value.any { it.id == d } }
        ?: _availableModels.value.firstOrNull()?.id.orEmpty()
    _agent.value = prefs.agent.value
    draftVariantChoice.value = preferredVariantChoice(_selectedModelId.value)
    _variant.value = rememberedVariant(_selectedModelId.value)
    effectivePermissionMode.value = prefs.permissionMode.value
    store.currentConversation.value = conv.copy(modelId = _selectedModelId.value)
    _conversationError.value = null
    _isLoadingConversation.value = false
    _isStreaming.value = false
    _pendingForms.value = emptyList()
    _pendingPermissions.value = emptyList()
    _notice.value = null
    _runState.value = AgentRunSnapshot.IDLE
    _contextState.value = ContextWindowState.EMPTY
    _sessionUsage.value = SessionUsageSummary.EMPTY
    backendScope.launch(worker) {
        attachedId = id
        permissionScope = null
        formScope = null
        transcript.reset(id)
        emitNow()
    }
    if (_state.value != OpenCodeState.READY || settingsCatalogLocation == null) {
        backendScope.launch {
            if (client.usesRustRuntime() && store.currentConversation.value?.id == id &&
                (_state.value != OpenCodeState.READY || settingsCatalogLocation == null)) {
                retryConnections()
            }
        }
    }
}

/** The folder of the fresh chat (nothing sent yet). */
internal fun OpenCodeChatBackend.setWorkspaceOfNewChatImpl(path: String) {
    val conv = store.currentConversation.value ?: return
    if (conv.agent != AgentKind.OPENCODE || conv.id in created || _isStreaming.value) return
    store.currentConversation.value = conv.withDraftWorkspace(path)
}

internal fun OpenCodeChatBackend.selectConversationImpl(id: String) {
    conversationLoadJob?.cancel()
    childInteractionRefresh.cancel()
    _childInteractions.value = emptyList()
    clearNativeInbox()
    _nativeRevert.value = null
    val conv = _conversations.value.find { it.id == id }
        ?: Conversation(id = id, title = "OpenCode 聊天", sessionId = id, agent = AgentKind.OPENCODE)
    created.add(id)
    store.currentConversation.value = conv
    if (conv.modelId.isNotBlank()) _selectedModelId.value = conv.modelId
    _variant.value = null
    _agent.value = ""
    effectivePermissionMode.value = ""
    _conversationError.value = null
    _isLoadingConversation.value = true
    _pendingForms.value = emptyList()
    _pendingPermissions.value = emptyList()
    _notice.value = null
    _runState.value = AgentRunSnapshot.IDLE
    _contextState.value = ContextWindowState.EMPTY
    _sessionUsage.value = SessionUsageSummary.EMPTY
    _messages.value = emptyList()
    conversationLoadJob = backendScope.launch {
        withContext(worker) {
            attachedId = id
            permissionScope = null
            formScope = null
            transcript.reset(id)
            reload(id)
        }
        if (isCurrentNativeSession(id)) _isLoadingConversation.value = false
    }
}

/** Loads the chat's messages, pending approvals and questions from OpenCode (on [worker]). */
internal suspend fun OpenCodeChatBackend.reload(id: String, capturedScope: OpenCodeBridgeClient.McpLocation? = null, recentOnly: Boolean = false): Boolean {
    val turnAtStart = turnStartedAt
    val executionSeqAtStart = transcript.executionSeq
    val wasActive = transcript.isTurnActive
    // Focus changes before the worker attaches the new transcript. Also keep
    // newer live messages and interactions when history overlaps a native turn.
    fun stillCurrent() = isCurrentNativeSession(id) && turnStartedAt == turnAtStart &&
        transcript.executionSeq == executionSeqAtStart && transcript.isTurnActive == wasActive
    if (!stillCurrent()) return false
    val permissionSequenceAtStart = permissionReadSequence
    val modelRevisionAtStart = nativeControlLane.modelRevision
    val scope = capturedScope ?: try {
        client.mcpLocation(null, id)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (stillCurrent()) _conversationError.value = "无法连接此会话的 OpenCode 实例：${error.message}"
        return false
    }
    val history = client.readCursorPages("/session/$id/message?limit=200&order=desc", scope, if (recentOnly) 1 else 10)
        .getOrElse { e ->
            if (stillCurrent()) _conversationError.value = "无法加载此聊天：${e.message}"
            return false
        }
    val items = history.items
    val (activeStatus, sessionInfo, interactions) = coroutineScope {
        val statusRead = async { client.get("/session/active", scope).getOrNull().obj().o("data") }
        val sessionRead = async { client.get("/session/$id", scope).getOrNull().obj().o("data") }
        val permissionRead = async { client.get("/session/$id/permission", scope).getOrNull().obj().a("data")?.mapNotNull { it.obj() } }
        val formRead = async { client.get("/session/$id/form", scope).getOrNull().obj().a("data")?.mapNotNull { it.obj() } }
        Triple(statusRead.await(), sessionRead.await(), permissionRead.await() to formRead.await())
    }
    if (activeStatus == null) {
        if (stillCurrent()) _notice.value = "暂无法确认 CLI 任务状态，等待重新同步。"
        return false
    }
    val active = activeStatus.containsKey(id)
    val (perms, forms) = interactions
    try { client.verifyLocation(scope) } catch (_: OpenCodeLocationChangedException) { return false }
    if (!stillCurrent()) return false
    refreshNativeInbox(id, scope)
    try { client.verifyLocation(scope) } catch (_: OpenCodeLocationChangedException) { return false }
    if (!stillCurrent()) return false
    if (recentOnly) {
        if (active || transcript.isTurnActive) return false
        if (history.complete) transcript.loadHistory(items, false)
        else if (!transcript.mergeRecentHistory(items)) return reload(id, scope)
    } else {
        transcript.loadHistory(items, active)
        if (!history.complete) _conversationError.value = "历史尚未全部读取，当前仅显示最近一部分消息。"
    }
    permissionScope = scope.takeIf { perms != null }
    formScope = scope.takeIf { forms != null }
    if (perms != null) {
        transcript.pendingPermissions.clear()
        for (p in perms) permissionOf(p)?.let { transcript.addPermission(it) }
    }
    if (forms != null) transcript.pendingForms.clear()
    for (f in forms.orEmpty()) {
        if (f.o("state").str("status")?.let { it != "pending" } == true) continue
        val fid = f.str("id") ?: continue
        transcript.addForm(OpenCodeTranscript.Form(fid, id, f.str("title").orEmpty(), f.a("fields").orEmpty().mapNotNull { it.obj() },
            f.o("metadata") ?: JsonObject(emptyMap())))
    }
    publishNativeRevert(id, scope, sessionInfo)
    sessionInfo?.let { s ->
        if (s.str("id") == id) updateNativeLocation(s)
        if (nativeControlLane.allowsModelRead(modelRevisionAtStart) && s.str("id") == id)
            publishNativeModelControl(id, scope, s.o("model"))
        if (permissionSequenceAtStart == permissionReadSequence && isCurrentNativeSession(id)) {
            scheduleEffectivePermission(id, scope, s)
        }
    }
    if (active) {
        running.add(id)
        lastActivityAt = System.currentTimeMillis()
        startWatchdog()
    } else running.remove(id)
    val catalogUpdated = updateSessionSummary(id, sessionInfo, activeStatus, scope)
    if (!catalogUpdated) conversationCatalog.publish()
    emitNow()
    // Only active or previously observed requests need recovery; idle children are not queried.
    val candidates = activeStatus.keys.filter { childId ->
        conversationCatalog.nativeRows.any { it.id == childId && it.parentConversationId != null }
    } + _childInteractions.value.filter { it.parentId == id }.map { it.sessionId }
    for (childId in candidates.distinct()) {
        if (!isCurrentNativeSession(id)) break
        childInteractionRefresh.schedule(Triple(id, childId, scope))
    }
    return catalogUpdated
}

internal fun OpenCodeChatBackend.permissionOf(p: JsonObject): OpenCodeTranscript.Permission? {
    val id = p.str("id") ?: return null
    return OpenCodeTranscript.Permission(
        id = id,
        sessionId = p.str("sessionID").orEmpty(),
        action = p.str("action").orEmpty(),
        resources = p.a("resources").orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
        save = p.a("save").orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
        toolCallId = p.o("source").str("id"),
        messageId = p.o("source").str("messageID"),
        metadata = p.o("metadata") ?: JsonObject(emptyMap())
    )
}

internal fun OpenCodeChatBackend.submitMessage(content: String, onNotSent: (String) -> Unit, onAccepted: (String) -> Unit,
                          replayAttachments: List<ChatAttachment>? = null): Boolean {
    val atts = replayAttachments ?: store.attachments.value
    if (content.isBlank() && atts.isEmpty()) return false
    val conv = store.currentConversation.value ?: return false
    if (conv.agent != AgentKind.OPENCODE) return false
    if (_nativeInbox.value.sessionId == conv.id && _nativeInbox.value.items.any { it.type == "move" }) {
        _toasts.tryEmit("原生会话移动尚未完成，请等待工作区更新或取消待处理移动。")
        return false
    }
    if (_state.value.isBlocking && client.sessionRuntimeId(conv.id) == null) {
        _toasts.tryEmit("OpenCode 不可用：${_state.value.label}。请检查设置 → OpenCode。")
        return false
    }
    val text = content.trim()
    // Match the wire text, not collapsed custom prompt expansions.
    val slashName = Regex("""^/([A-Za-z0-9_.:-]+)(?=\s|$)""").find(text)?.groupValues?.get(1)
    if (slashName == "compact" && text == "/compact" && atts.isEmpty()) {
        backendScope.launch {
            readNativeContext(conv.id).onSuccess { requestNativeCompaction(it) }
                .onFailure { _toasts.tryEmit("无法压缩：" + it.message) }
        }
        return true
    }
    val draftControls = if (conv.id !in created) runCatching { snapshotDraftControls(conv) }.getOrElse {
        _toasts.tryEmit(it.message ?: "无法核对 OpenCode 草稿的会话设置")
        return false
    } else null
    if (replayAttachments == null) store.attachments.value = emptyList()
    val title = if (conv.title == "New Chat" || conv.title.isBlank()) {
        val first = ai.antigem.data.remote.PromptExpansion.collapse(text.ifBlank { "Attachment" }).lines().firstOrNull { it.isNotBlank() } ?: "Chat"
        first.take(40) + if (first.length > 40) "..." else ""
    } else conv.title
    val updated = conv.copy(title = title, updatedAt = System.currentTimeMillis(),
        modelId = draftControls?.binding?.modelId ?: _selectedModelId.value)
    store.currentConversation.value = updated
    _isStreaming.value = true
    _conversationError.value = null
    val msgId = newId("msg", descending = false)
    backendScope.launch(worker) {
        val slashLocation = if (slashName != null) try {
            slashLocation(conv)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            onNotSent(conv.id)
            _toasts.tryEmit("无法连接原生命令服务：" + failure.message)
            if (store.currentConversation.value?.id == conv.id) {
                if (replayAttachments == null) store.attachments.value = atts
                _isStreaming.value = transcript.isTurnActive && attachedId == conv.id
                _conversationError.value = failure.message
            }
            return@launch
        } else null
        val inventory = if (slashLocation != null) try {
            readSlashInventory(slashLocation).also {
                require(slashName != null && (slashName in it.commandNames || slashName in it.skillIds)) {
                    "当前 OpenCode 会话不支持 /$slashName"
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            onNotSent(conv.id)
            _toasts.tryEmit(failure.message ?: "原生命令不可用")
            if (store.currentConversation.value?.id == conv.id) {
                if (replayAttachments == null) store.attachments.value = atts
                _isStreaming.value = transcript.isTurnActive && attachedId == conv.id
                _conversationError.value = failure.message
            }
            return@launch
        } else null
        if (slashLocation != null && store.currentConversation.value?.let {
                it.id == conv.id && it.workspaceUri == conv.workspaceUri
            } != true) {
            if (store.currentConversation.value?.id == conv.id) {
                _isStreaming.value = transcript.isTurnActive && attachedId == conv.id
            } else if (attachedId == conv.id || attachedId == null) {
                _isStreaming.value = false
            }
            onNotSent(conv.id)
            return@launch
        }
        if (attachedId != conv.id) {
            attachedId = conv.id
            permissionScope = null
            formScope = null
            transcript.reset(conv.id)
        }
        // OpenCode was still replying in this chat: the message waits in its queue (its checkpoint is mid-turn)
        val busy = transcript.isTurnActive
        // images show as previews, other files sent by the app by name; files by path come from the text's list
        val inline = atts.filter { !it.base64.isNullOrBlank() }
        ai.antigem.data.files.AttachedFiles.rememberMessage(application, conv.id, "opencode", msgId, atts)
        if (busy) {
            // Keep queued messages in the unified queued-messages card until OpenCode consumes them into the transcript.
            addPendingQueued(conv.id, msgId, text, atts.size)
        } else {
            transcript.addLocalPrompt(msgId, text, atts.filter { !it.reference && it !in inline }.map { it.name }, inline)
            turnStartedAt = System.nanoTime()
            lastActivityAt = System.currentTimeMillis()
            startWatchdog()
            emitNow()
        }
        if (draftControls != null) {
            suspend fun abortCreation(title: String, error: Throwable?, team: OpenCodeLocalTeam.PreparedRoot? = null) {
                localTeam.abortPrepared(team)
                onNotSent(conv.id)
                if (replayAttachments == null && store.currentConversation.value?.id == conv.id && store.attachments.value.isEmpty())
                    store.attachments.value = atts
                fail(conv.id, msgId, title, error)
            }
            val changed = "OpenCode 草稿的会话设置已变化，消息未发送。"
            if (!ownsDraftControls(draftControls)) {
                abortCreation(changed, null)
                return@launch
            }
            val creationLocation = slashLocation ?: try {
                client.catalogLocation(expectedRuntimeId = draftControls.origin.runtimeId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                abortCreation("无法连接 OpenCode 会话", error)
                return@launch
            }
            if (!draftControls.ownsCreationLocation(creationLocation) || !ownsDraftControls(draftControls)) {
                abortCreation(changed, null)
                return@launch
            }
            val dotProfile = ai.antigem.data.context.DotSessionProfileRegistry.resolve(conv)
            val pureChat = dotProfile?.disableTools == true
            val preparedTeam = if (pureChat) null else {
                ensureMemoryMcpAttached(creationLocation).onFailure {
                    Log.w("OpenCodeChatBackend", "Unable to attach shared memory MCP", it)
                }
                ensureWebPreviewMcpAttached(creationLocation).onFailure {
                    Log.w("OpenCodeChatBackend", "Unable to attach web preview MCP", it)
                }
                localTeam.prepareRoot(updated, creationLocation)
            }
            val sessionRules = if (pureChat) null else {
                resolveRustPermissionRules(draftControls.permission, draftControls.agent).getOrElse { err ->
                    abortCreation("无法解析 OpenCode 权限规则", err, preparedTeam)
                    return@launch
                }
            }
            if (!ownsDraftControls(draftControls)) {
                abortCreation(changed, null, preparedTeam)
                return@launch
            }
            val body = buildJsonObject {
                put("id", conv.id)
                draftControls.binding.workspaceId?.let { dir -> put("location", buildJsonObject { put("directory", dir) }) }
                modelRefJson(draftControls.binding.modelId, draftControls.variant)?.let { put("model", it) }
                if (draftControls.agent.isNotBlank()) put("agent", draftControls.agent)
                if (pureChat) {
                    put("permissions", buildJsonArray {
                        add(buildJsonObject {
                            put("action", "*")
                            put("resource", "*")
                            put("effect", "deny")
                        })
                    })
                } else {
                    sessionRules?.let { put("permissions", it) }
                }
            }
            val r = client.post("/session", body, creationLocation)
            if (r.isFailure) {
                abortCreation("无法启动 OpenCode 聊天", r.exceptionOrNull(), preparedTeam)
                return@launch
            }
            created.add(conv.id)
            conversationCatalog.localRows[conv.id] = updated
            running.add(conv.id)
            conversationCatalog.publish()
            localTeam.completeRoot(preparedTeam, conv.id, draftControls.binding.modelId, updated.title)
            val confirmed = r.getOrNull().obj().o("data")
            if (confirmed?.str("id") == conv.id)
                publishNativeModelControl(conv.id, creationLocation, confirmed.o("model"))
            if (isCurrentNativeSession(conv.id)) scheduleEffectivePermission(conv.id, creationLocation,
                confirmed?.takeIf { it.str("id") == conv.id && it.str("agent") != null && it.containsKey("permissions") })
        } else {
            running.add(conv.id)
            conversationCatalog.publish()
        }
        // project checkpoint (when on): the files right before OpenCode gets the message
        val checkpointRuntime = client.sessionRuntimeId(conv.id)
        if (AuthPreferences.isRemoteEndpoint() || checkpointRuntime != null) {
            val storage = ai.antigem.data.checkpoint.ProjectCheckpoints.storageScope(checkpointRuntime)
            if (busy) ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurnInBackground(AgentKind.OPENCODE, conv.id, updated.workspaceUri, msgId, text, storage = storage)
            else ai.antigem.data.checkpoint.ProjectCheckpoints.beforeTurn(AgentKind.OPENCODE, conv.id, updated.workspaceUri, msgId, text, storage = storage)
        }
        val files = mutableListOf<JsonObject>()
        val notes = mutableListOf<String>()
        for (a in atts) attachmentPart(a, files, notes, replay = replayAttachments != null)
        val promptText = (listOf(text) + notes).filter { it.isNotBlank() }.joinToString("\n\n")
        // Reuse the command's pinned location, or pin the daemon for a prompt and its manual retry.
        val location = slashLocation ?: if (!AuthPreferences.isRemoteEndpoint()) {
            try {
                client.mcpLocation(null, conv.id)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (busy) removePendingQueued(conv.id, msgId)
                else fail(conv.id, msgId, "无法连接 OpenCode", error)
                onNotSent(conv.id)
                return@launch
            }
        } else null
        // Check once after suspending preparation, immediately before either native send.
        val current = store.currentConversation.value
        if (current?.id != conv.id || current.workspaceUri != conv.workspaceUri) {
            if (busy) removePendingQueued(conv.id, msgId)
            else discardRejectedOpenCodePrompt(conv.id, msgId)
            onNotSent(conv.id)
            return@launch
        }
        // "/name …" picked from the "/" menu: one of OpenCode's commands runs through its command call (OpenCode
        // stores the command's own prompt as the message, so the typed one is dropped); a skill is attached
        if (slashName != null && inventory?.commandNames?.contains(slashName) == true) {
            val args = text.removePrefix("/$slashName").trim()
            val r = client.post("/session/${conv.id}/command", buildJsonObject {
                put("name", slashName)
                put("text", (listOf(args) + notes).filter { it.isNotBlank() }.joinToString("\n\n"))
                if (files.isNotEmpty()) put("files", JsonArray(files))
            }, location)
            val commandError = r.exceptionOrNull()
            if (commandError != null) {
                if (isDecisiveOpenCodePromptRejection(commandError)) onNotSent(conv.id)
                if (busy) {
                    removePendingQueued(conv.id, msgId)
                    _toasts.tryEmit("OpenCode 没能执行 /$slashName：${commandError.message ?: "未知错误"}")
                } else {
                    fail(conv.id, msgId, "OpenCode 没能执行 /$slashName", commandError)
                }
            } else if (busy) {
                if (attachedId == conv.id) refreshNativeInbox(conv.id, location)
                removePendingQueued(conv.id, msgId)
            } else {
                transcript.dropLocal(msgId)
                emitNow()
                onAccepted(conv.id)
            }
            return@launch
        }
        val body = buildJsonObject {
            put("id", msgId)
            put("text", promptText.ifBlank { "See the attached file." })
            if (files.isNotEmpty()) put("files", JsonArray(files))
            if (slashName != null && inventory?.skillIds?.contains(slashName) == true) put("skills", buildJsonArray { add(buildJsonObject { put("id", slashName) }) })
        }
        val input = OpenCodeRetryPrompt(
            ChatMessage(id = msgId, conversationId = conv.id, role = ai.antigem.domain.model.MessageRole.USER,
                content = text, attachments = atts, createdAt = updated.updatedAt),
            conv.workspaceUri, body, location, onAccepted,
        )
        postOpenCodePrompt(input, busy, onNotSent)
    }
    return true
}

/** Synchronize the shared MCP before a new OpenCode session is created; never replace an unrelated server. */
internal suspend fun OpenCodeChatBackend.ensureMemoryMcpAttached(
    preferredLocation: OpenCodeBridgeClient.McpLocation? = null,
): Result<Boolean> = runCatching {
    if (AuthPreferences.isRemoteEndpoint()) return@runCatching false
    val runtimeId = ai.antigem.data.local.RuntimeEnvironments.current(application).id
    val location = preferredLocation ?: client.catalogLocation(expectedRuntimeId = runtimeId)
    val existing = client.mcpList(location).getOrThrow()
        .firstOrNull { it.name == ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME }
    ai.antigem.data.agent.extensions.reconcileLocalMemoryMcp(
        context = application,
        agent = AgentKind.OPENCODE,
        runtimeId = runtimeId,
        existingPresent = existing != null,
        existingConfig = existing?.config,
        onRemove = {
            client.removeMcp(
                ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
                location = location,
            ).getOrThrow()
        },
        onUpsert = { endpoint, _ ->
            client.addRemoteMcp(
                ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
                endpoint.url,
                endpoint.headers,
                location = location,
            ).getOrThrow()
        },
    )
}

internal fun OpenCodeChatBackend.attachmentPart(a: ChatAttachment, files: MutableList<JsonObject>, notes: MutableList<String>, replay: Boolean = false) {
    val b64 = a.base64
    // a file by path is already listed in the message's text; only an image's shrunk copy is sent itself
    if (a.reference && b64.isNullOrBlank()) return
    val mime = a.mimeType ?: if (a.isImage) "image/png" else "application/octet-stream"
    if (b64.isNullOrBlank()) {
        if (a.path.startsWith("/")) notes.add("Attached file: ${a.path}")
        return
    }
    // A native historical payload already has its MIME and bytes. Let OpenCode resolve
    // supported media (including PDFs) instead of narrowing replay to our picker formats.
    if (replay || a.isImage || mime.startsWith("image/")) {
        files.add(buildJsonObject {
            put("uri", "data:$mime;base64,$b64")
            put("name", a.name)
            put("source", buildJsonObject { put("type", "inline") })
        })
        return
    }
    if (ai.antigem.data.files.AttachedFiles.decodeInlineText(a) != null) {
        files.add(buildJsonObject {
            put("uri", "data:text/plain;base64,$b64")
            put("name", a.name)
            put("source", buildJsonObject { put("type", "inline") })
        })
        return
    }
    notes.add("(The attachment ${a.name} could not be sent)")
}

internal fun OpenCodeChatBackend.fail(id: String, msgId: String, title: String, e: Throwable?) {
    Log.w(TAG, "$title: ${e?.message}")
    running.remove(id)
    if (attachedId == id) {
        transcript.failLocalPrompt(msgId, title, e?.message ?: "未知错误")
        emitNow()
    }
    conversationCatalog.publish()
}

/** Stops a chat's turn, open or not. Reconcile a missing terminal event from native status. */
internal suspend fun OpenCodeChatBackend.interruptImpl(id: String): Result<Unit> = withContext(worker) {
    runCatching {
        val started = turnStartedAt
        val scope = client.mcpLocation(null, id)
        val result = client.post("/session/$id/interrupt", location = scope)
        // An interrupt can itself fail when a session's location no longer exists.
        // Only the same server's active-session list can confirm that it is already idle.
        val active = client.get("/session/active", scope).getOrNull().obj().o("data")
        if (active != null && !active.containsKey(id)) {
            if (attachedId != id || turnStartedAt == started) {
                if (running.remove(id)) conversationCatalog.publish()
                if (attachedId == id && transcript.isTurnActive) {
                    // The active list confirms inactivity, not the outcome of the turn.
                    transcript.endInterruptedTurn(nativeConfirmed = false)
                    emitNow()
                }
            }
            if (attachedId == id && turnStartedAt == started) {
                transcript.dropPendingSupplements()
                emitNow()
            }
        } else {
            result.getOrThrow()
        }
        Unit
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
}

internal fun OpenCodeChatBackend.stopStreamingImpl(conversation: Conversation) {
    val id = conversation.id.takeIf { conversation.agent == kind && !conversation.isCloud && it in created } ?: return
    backendScope.launch(worker) {
        interrupt(id).onFailure { _toasts.tryEmit("无法停止：${it.message}") }
    }
}

internal fun OpenCodeChatBackend.deleteConversationImpl(id: String) {
    val connection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
    backendScope.launch {
        val existed = id in created
        val r = if (existed) client.api("DELETE", "/session/$id") else Result.success(JsonNull)
        if (r.isFailure) {
            _toasts.tryEmit("无法删除聊天：${r.exceptionOrNull()?.message}")
            return@launch
        }
        localTeam.onSessionDeleted(id)
        backendScope.launch(worker) {
            promptRetries.removeConversation(id)
            conversationCatalog.localRows.remove(id)
            conversationCatalog.nativeRows = conversationCatalog.nativeRows.filter { it.id != id }
            created.remove(id)
            conversationCatalog.publish()
        }
        if (store.currentConversation.value?.id == id) startNewChat()
        ai.antigem.data.files.AttachedFiles.deleteChatCopies(application, id, connection)
    }
}

internal fun OpenCodeChatBackend.forkConversationImpl(id: String) {
    backendScope.launch {
        client.post("/session/$id/fork", buildJsonObject { })
            .onSuccess { res ->
                val newId = res.obj().o("data").str("id") ?: res.obj().str("id")
                refreshSessions()
                if (newId != null) {
                    ai.antigem.data.files.AttachedFiles.shareCopies(application, id, newId)
                    selectConversation(newId)
                }
            }
            .onFailure { _toasts.tryEmit("无法复制聊天：${it.message}") }
    }
}

/**
 * OpenCode names a new chat itself right after the first message, but only when its title call works: when it fails
 * (no small model, quota, …) the chat keeps no title and the app's first-message title stays. After the first reply,
 * once: if OpenCode set no title by then, one is made with the chat's own model in a single stateless call (only the
 * first message, no chat context) and saved as the chat's title.
 */
internal fun OpenCodeChatBackend.titleIfMissing(sessionId: String) {
    val prompts = transcript.userPrompts()
    if (prompts.size != 1 || !titleChecked.add(sessionId)) return
    val titleLanguage = ai.antigem.data.agent.resolveAppTitleLanguage(application)
    val subject = ai.antigem.data.agent.titleSubject(prompts.first(), titleLanguage).take(900)
    if (subject.isBlank()) return
    val model = modelRefJson(_selectedModelId.value)
    backendScope.launch {
        delay(6_000)
        val current = client.get("/session/$sessionId").getOrNull().obj().o("data").str("title")
        if (!current.isNullOrBlank() && ai.antigem.data.agent.titleMatchesAppLanguage(current, titleLanguage)) {
            return@launch
        }
        // one stateless call with just this prompt (the chat's own context would be its whole system prompt, tools
        // and history); an OpenCode without it gets no title rather than that heavy call
        val text = client.post("/experimental/generate/text", buildJsonObject {
            put("prompt", ai.antigem.data.agent.buildOpenCodeTitlePrompt(subject, titleLanguage, current))
            model?.let { put("model", it) }
        }).getOrNull().obj().o("data").str("text") ?: return@launch
        val title = ai.antigem.data.remote.PromptExpansion.cleanTitle(text).lines().firstOrNull { it.isNotBlank() }
            ?.trim()?.trim('"', '\'', '`', '“', '”', '「', '」')?.removeSuffix(".")?.removeSuffix("。")
            ?.take(60)?.takeIf { it.isNotBlank() } ?: return@launch
        client.api("PATCH", "/session/$sessionId", buildJsonObject { put("title", title) })
            .onSuccess { backendScope.launch(worker) { conversationCatalog.rename(sessionId, title) } }
            .onFailure { Log.w(TAG, "could not save the title of $sessionId: ${it.message}") }
    }
}

internal fun OpenCodeChatBackend.renameConversationImpl(id: String, title: String) {
    backendScope.launch {
        client.api("PATCH", "/session/$id", buildJsonObject { put("title", title) })
            .onSuccess { response ->
                val session = response.obj().o("data")
                val nativeTitle = session.str("title")?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it) }?.takeIf { it.isNotBlank() }
                if (session.str("id") == id && nativeTitle != null) {
                    withContext(worker) { conversationCatalog.rename(id, nativeTitle) }
                } else if (!client.usesRustRuntime()) refreshSessions()
                // Native session.renamed is authoritative when the response has no summary.
            }
            .onFailure { _toasts.tryEmit("无法重命名：${it.message}") }
    }
}

/** Archives / unarchives a chat (`PATCH /session/{id}` with `archived`); native events update the corresponding session. */
internal fun OpenCodeChatBackend.setArchivedImpl(id: String, archived: Boolean) {
    backendScope.launch {
        if (id !in created) return@launch
        client.api("PATCH", "/session/$id", buildJsonObject { put("archived", archived) })
            .onSuccess {
                if (!client.usesRustRuntime() || !withContext(worker) { conversationCatalog.archive(id, archived) }) refreshSessions()
            }
            .onFailure { _toasts.tryEmit("无法${if (archived) "归档" else "取消归档"}聊天：${it.message}") }
    }
}

/** Messages of a chat that is not open (export / share from the sidebar). */
internal suspend fun OpenCodeChatBackend.loadMessagesImpl(id: String): List<ChatMessage> {
    val scope = client.mcpLocation(null, id)
    val history = client.readCursorPages("/session/$id/message?limit=200&order=desc", scope, 50)
        .getOrElse { _toasts.tryEmit("无法读取会话历史：${it.message}"); return emptyList() }
    if (!history.complete) {
        _toasts.tryEmit("会话历史尚未完整读取，不能导出不完整记录。")
        return emptyList()
    }
    val t = OpenCodeTranscript(id, application)
    t.loadHistory(history.items, active = false)
    return t.toChatMessages(id)
}

/** Asks again: the chat goes back to right before the prompt of reply [assistantMessageId] and sends it again. */
internal fun OpenCodeChatBackend.regenerateImpl(assistantMessageId: String) {
    val sid = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }?.id ?: return
    backendScope.launch(worker) {
        if (attachedId != sid) return@launch
        if (transcript.isTurnActive) { _toasts.tryEmit("请先停止回复"); return@launch }
        val prompt = transcript.promptBefore(assistantMessageId)
        if (prompt == null || prompt.local) { _toasts.tryEmit("此处没有可重试的内容"); return@launch }
        val direct = prompt.images.filterNot { it.reference }
        val ready = withContext(Dispatchers.IO) {
            direct.mapNotNull { ai.antigem.data.files.AttachedFiles.prepareForSend(application, it) }
        }
        // Paths already present in the original prompt stay there. Native inline inputs must be replayable before reverting.
        if (prompt.attachmentNames.isNotEmpty() || ready.size != direct.size ||
            ready.any { it.base64.isNullOrBlank() }) {
            _toasts.tryEmit("原生历史未返回完整可发送的附件，请编辑消息后重新选择附件。")
            return@launch
        }
        // Attachment preparation can suspend; do not revert a changed or newly running session.
        if (attachedId != sid || store.currentConversation.value?.id != sid ||
            transcript.isTurnActive || transcript.promptBefore(assistantMessageId)?.id != prompt.id) {
            _toasts.tryEmit("会话状态已变化，未执行重新生成。")
            return@launch
        }
        if (!revertTo(sid, prompt.id, restoreFiles = false)) return@launch
        reload(sid)
        withContextMain {
            if (store.currentConversation.value?.id == sid && store.currentConversation.value?.agent == AgentKind.OPENCODE)
                submitMessage(prompt.text, {}, {}, replayAttachments = ready)
        }
    }
}

/** Edits a sent prompt: the chat goes back to right before it (optionally restoring the files changed since) and its text returns to the input. */
internal fun OpenCodeChatBackend.editMessageImpl(userMessageId: String, restoreFiles: Boolean, onRestored: (String) -> Unit) {
    val sid = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }?.id ?: return
    backendScope.launch(worker) {
        if (attachedId != sid) return@launch
        if (transcript.isTurnActive) { _toasts.tryEmit("请先停止回复"); return@launch }
        val prompt = transcript.userMessage(userMessageId)
        if (prompt == null || prompt.local) { _toasts.tryEmit("此消息暂时无法编辑"); return@launch }
        if (!revertTo(sid, prompt.id, restoreFiles)) return@launch
        reload(sid)
        withContextMain {
            if (store.currentConversation.value?.id == sid && store.currentConversation.value?.agent == AgentKind.OPENCODE)
                onRestored(prompt.text)
        }
    }
}

internal suspend fun OpenCodeChatBackend.revertTo(sid: String, messageId: String, restoreFiles: Boolean): Boolean = revertLock.withLock {
    val scope = client.mcpLocation(null, sid)
    val current = client.get("/session/$sid", scope).getOrNull().obj().o("data")
    if (current?.str("id") != sid || attachedId != sid) {
        _toasts.tryEmit("无法确认当前会话状态，未执行回退。")
        return@withLock false
    }
    publishNativeRevert(sid, scope, current)
    if (current["revert"] != null && current["revert"] != JsonNull) {
        _toasts.tryEmit("已有待确认回退，请先处理该回退。")
        return@withLock false
    }
    // Stage with files=true actually restores files in current v2. It is
    // not a read-only preview. Only an explicit restoreFiles request may do it.
    val staged = client.post("/session/$sid/revert/stage", buildJsonObject {
        put("messageID", messageId)
        put("files", restoreFiles)
    }, scope)
    if (staged.isFailure) {
        refreshNativeRevert(sid, scope)
        _toasts.tryEmit("回退阶段未确认：${staged.exceptionOrNull()?.message}，请检查原生回退状态。")
        return@withLock false
    }
    val expected = staged.getOrNull().obj().o("data")
    val after = client.get("/session/$sid", scope).getOrNull().obj().o("data")
    publishNativeRevert(sid, scope, after)
    if (expected.str("messageID") != messageId || after?.str("id") != sid ||
        after.o("revert") != expected || attachedId != sid || transcript.isTurnActive) {
        _toasts.tryEmit("回退边界未确认或已变化，请检查待确认回退。")
        return@withLock false
    }
    val committed = client.post("/session/$sid/revert/commit", location = scope)
    if (committed.isFailure) {
        refreshNativeRevert(sid, scope)
        _toasts.tryEmit("提交回退未确认：${committed.exceptionOrNull()?.message}。未自动撤销。")
        return@withLock false
    }
    // A successful HTTP response alone is not proof of settlement.
    val settled = client.get("/session/$sid", scope).getOrNull().obj().o("data")
    publishNativeRevert(sid, scope, settled)
    if (settled?.str("id") != sid || attachedId != sid ||
        (settled["revert"] != null && settled["revert"] != JsonNull)) {
        _toasts.tryEmit("回退提交后的状态尚未确认，未继续发送或编辑消息。")
        return@withLock false
    }
    true
}
