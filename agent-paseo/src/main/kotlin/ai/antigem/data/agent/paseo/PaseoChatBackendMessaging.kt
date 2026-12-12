package ai.antigem.data.agent.paseo

import android.net.Uri
import ai.antigem.data.agent.paseo.PaseoChatBackend.*
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun PaseoChatBackend.startNewChatImpl(workspace: String, providerId: String?, modelId: String?) {
    if (!client.connected) refresh()
    val id = "paseo-draft:${UUID.randomUUID()}"
    if (providerId != null) {
        val provider = _providers.value.firstOrNull { it.id == providerId && it.available }
            ?: error("Paseo 主智能体不可用。")
        require(modelId == null || provider.models.any { it.id == modelId && it.isSelectable }) { "Paseo 模型不可用。" }
        val previous = selection
        val sameProvider = previous.provider == provider.id
        val resolvedModel = modelId ?: previous.model.takeIf { sameProvider }
        val sameModel = sameProvider && previous.model == resolvedModel
        // An explicit launch of the same Provider retains its selected native defaults.
        persistSelection(previous.copy(
            provider = provider.id, model = resolvedModel,
            profileId = previous.profileId.takeIf { sameModel },
            modeId = if (sameProvider) previous.modeId else provider.defaultModeId,
            thinkingOptionId = previous.thinkingOptionId.takeIf { sameModel },
            featuresJson = if (sameProvider) previous.featuresJson else "{}"
        ))
    }
    val defaults = selection
    val provider = providerId ?: defaults.provider ?: _providers.value.firstOrNull { it.available }?.id
    val model = defaults.model ?: if (providerId != null) "" else
        _providers.value.firstOrNull { it.id == provider }?.models?.firstOrNull { it.isSelectable }?.id.orEmpty()
    val conv = Conversation(id = id, sessionId = id, title = "新建 Paseo Agent", workspaceUri = workspace,
        agent = AgentKind.AGY, paseo = true, paseoProvider = provider, modelId = model)
    currentId = id
    store.currentConversation.value = conv
    store.messages.value = emptyList()
}

internal fun PaseoChatBackend.setDraftProjectImpl(path: String) {
    if (_connectionConfig.value.mode != PaseoConnectionMode.AUTO) return
    val conv = store.currentConversation.value?.takeIf { it.id.startsWith("paseo-draft:") } ?: return
    store.currentConversation.value = conv.copy(workspaceUri = path, paseoWorkspaceId = null)
}

/** New root agents use the selected local execution environment. Child agents
 * continue to use the parent daemon, and manual connections are explicit. */
internal fun PaseoChatBackend.requireNewAgentRuntime(connection: PaseoLocalDaemonAccess.Connection) {
    if (_connectionConfig.value.mode != PaseoConnectionMode.AUTO) return
    check(connection.discoveredLocally) { "Paseo 本机 Daemon 归属未确认。" }
    val owner = connection.linuxRuntime?.let { selection ->
        val distro = checkNotNull(RuntimeEnvironments.independentDistro(selection)) {
            "Paseo 原有 Linux 环境不可识别。"
        }
        RuntimeEnvironments.independentLinux(app, distro)
    } ?: RuntimeEnvironments.appRuntime(app)
    check(owner.identity == RuntimeEnvironments.current(app).identity) {
        "Paseo Daemon 尚未连接所选运行环境；不会在其他环境创建新任务。"
    }
}

internal suspend fun PaseoChatBackend.createAgentImpl(
    title: String,
    cwd: String,
    prompt: String,
    settings: PaseoAgentSettings,
    parentId: String?,
    requestedWorkspaceId: String?,
    idempotencyKey: String?,
    openConversation: Boolean,
    images: List<Map<String, String>>,
    clientMessageId: String?,
    attachments: List<Map<String, Any?>>,
    onCreated: (Conversation) -> Unit
): Conversation {
    require(prompt.isNotBlank() || images.isNotEmpty() || attachments.isNotEmpty()) { "Paseo Agent 初始提示不能为空" }
    if (parentId != null) {
        check(_conversations.value.any { it.id == parentId }) { "当前 Paseo Daemon 中找不到父 Agent。" }
        require(!requestedWorkspaceId.isNullOrBlank()) { "请为 Paseo 子 Agent 选择工作区。" }
    }
    val serverId = client.serverId?.takeIf { client.connected } ?: error("请先连接 Paseo Daemon。")
    val connection = checkNotNull(client.activeConnection) { "Paseo 连接未确认。" }
    if (parentId == null) requireNewAgentRuntime(connection)
    val resolvedWorkspace = resolveWorkspace(cwd, requestedWorkspaceId)
    check(client.connected && client.serverId == serverId && client.activeConnection == connection) {
        "Paseo 连接已变化，请重新选择工作区。"
    }
    if (parentId == null) requireNewAgentRuntime(connection)
    val actualCwd = resolvedWorkspace.workspaceDirectory.takeIf(String::isNotBlank)
        ?: resolvedWorkspace.projectRootPath.takeIf(String::isNotBlank)
        ?: throw IllegalStateException("Paseo Daemon 没有可用工作区，请先在 Paseo 中添加工作区。")
    val labels = mutableMapOf<String, String>()
    if (parentId != null) {
        labels["paseo.parent-agent-id"] = parentId
        labels["paseo.parent-server-id"] = serverId
    }
    val launchSettings = if (connection.discoveredLocally && !ai.antigem.data.local.LocalCliSandboxPrefs.isEnabled(app, ai.antigem.data.local.LocalCliSandboxAgent.PASEO))
        localProviderSettings(settings) else settings
    val response = client.createAgent(
        PaseoAgentCreate(
            title = title,
            cwd = actualCwd,
            workspaceId = resolvedWorkspace.id,
            prompt = prompt,
            settings = launchSettings,
            parentAgentId = parentId,
            idempotencyKey = idempotencyKey,
            labels = labels,
            subscribe = openConversation,
            background = true.takeUnless { openConversation },
            images = images,
            clientMessageId = clientMessageId,
            attachments = attachments
        )
    )
    val payload = response.optJSONObject("payload") ?: response
    val agent = payload.optJSONObject("agent") ?: payload.optJSONObject("snapshot") ?: payload
    if (agent.optString("id").isBlank()) {
        error(payload.optString("error").takeUnless { payload.isNull("error") || it.isBlank() }
            ?: "Paseo 未返回已创建的 Agent")
    }
    val conv = agent.toConversation(parentId)
    observeSessionControls(agent)
    upsert(conv)
    onCreated(conv)
    if (!openConversation) return conv
    currentId = conv.id
    store.currentConversation.value = conv
    store.messages.value = emptyList()
    try {
        client.request("agent.timeline.set_subscription.request", JSONObject().put("agentIds", JSONArray(listOf(conv.id))))
    } catch (timeout: TimeoutCancellationException) {
        _error.value = "Paseo 已创建 Agent，但订阅聊天记录超时。"
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        _error.value = error.message ?: "Paseo 已创建 Agent，但未能订阅聊天记录。"
    }
    refreshTimeline(conv.id)
    return conv
}

/** Detaches UI display focus from the current Paseo chat without stopping Daemon background tasks. */
internal fun PaseoChatBackend.detachImpl() {
    currentId = null
    slashCommandsJob?.cancel()
    _slashCommands.value = emptyList()
}

/** Refreshes native slash commands & skills for the active Paseo session via `list_commands_request`. */
internal fun PaseoChatBackend.refreshSlashCommandsImpl() {
    slashCommandsJob?.cancel()
    _slashCommands.value = emptyList()
    val conv = store.currentConversation.value?.takeIf { it.paseo } ?: return
    val target = client.captureConnectedSocket() ?: return
    val expectedId = conv.id
    slashCommandsJob = scope.launch(Dispatchers.IO) {
        try {
            val draftConfig = if (conv.id.startsWith("paseo-draft:")) {
                val settings = selectedSettings(conv.paseoProvider, conv.modelId)
                val cwd = conv.workspaceUri.removePrefix("file://").ifBlank { providerWorkspaceCwd() }
                buildMap<String, Any?> {
                    put("provider", settings.provider)
                    put("cwd", cwd)
                    settings.modeId?.let { put("modeId", it) }
                    settings.model?.let { put("model", it) }
                    settings.thinkingOptionId?.let { put("thinkingOptionId", it) }
                    if (settings.features.isNotEmpty()) put("providerOptions", settings.features)
                }
            } else null
            val response = client.listCommands(
                agentId = if (draftConfig != null) "" else conv.id,
                draftConfig = draftConfig,
                expectedSocket = target
            )
            val payload = response.optJSONObject("payload") ?: response
            if (!payload.isNull("error")) return@launch
            if (store.currentConversation.value?.id != expectedId || !client.ownsSocket(target)) return@launch
            val arr = payload.optJSONArray("commands") ?: JSONArray()
            val mapped = (0 until arr.length()).mapNotNull { idx ->
                val obj = arr.optJSONObject(idx) ?: return@mapNotNull null
                val rawName = obj.optString("name").trim()
                if (rawName.isBlank()) return@mapNotNull null
                val cleanName = rawName.removePrefix("/")
                val kind = obj.optString("kind").ifBlank { "command" }
                SlashCommandItem(
                    name = cleanName,
                    command = "/$cleanName",
                    description = obj.optString("description"),
                    type = if (kind == "skill") "skill" else "command",
                    argumentHint = obj.optString("argumentHint")
                )
            }
            _slashCommands.value = mapped
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Gracefully degrade when connected Daemon or Provider does not expose list_commands_request.
            if (store.currentConversation.value?.id == expectedId && client.ownsSocket(target)) _slashCommands.value = emptyList()
        }
    }
}

internal fun PaseoChatBackend.selectConversationImpl(id: String) {
    val conv = _conversations.value.firstOrNull { it.id == id } ?: return
    currentId = id
    store.currentConversation.value = conv
    store.messages.value = timelineReplicas[id]?.publishedMessages.orEmpty()
    scope.launch {
        try {
            client.request("agent.timeline.set_subscription.request", JSONObject().put("agentIds", JSONArray(listOf(id))))
            refreshTimeline(id)
        } catch (t: Throwable) { _error.value = t.message ?: "读取 Paseo 会话失败" }
    }
}

internal fun PaseoChatBackend.sendMessageImpl(
    text: String,
    activeTurnBehavior: String?,
    attachments: List<ChatAttachment>,
    prepareContext: ((serverId: String, conversationId: String) -> Pair<String, (String) -> Unit>)?
): Boolean {
    val conv = store.currentConversation.value?.takeIf { it.paseo } ?: return false
    if (text.isBlank() && attachments.isEmpty()) return false
    val originServer = client.serverId?.takeIf { client.connected } ?: error("请先连接 Paseo Daemon。")
    val originConnection = checkNotNull(client.activeConnection) { "Paseo 连接未确认。" }
    if (conv.id.startsWith("paseo-draft:")) requireNewAgentRuntime(originConnection)
    if (conv.id.startsWith("paseo-draft:") && paseoAgentKind(conv.paseoProvider)?.let { teamProviderId(it) } != null) {
        require(conv.modelId.isNotBlank()) { "请先选择 Paseo 服务支持的模型。" }
    }
    val images = attachments.mapNotNull { attachment ->
        val data = attachment.base64?.takeIf { attachment.isImage && it.isNotBlank() } ?: return@mapNotNull null
        mapOf("data" to data, "mimeType" to (attachment.mimeType ?: "image/jpeg"))
    }
    val files = attachments.filterNot { it.isImage && !it.base64.isNullOrBlank() }
    val submission = PaseoSubmission(
        id = UUID.randomUUID().toString(),
        conversationId = conv.id,
        text = text,
        serverId = originServer,
        attachments = attachments
    )
    _submissions.update { it + (submission.id to submission) }
    scope.launch {
        var agentId = conv.id
        try {
            _error.value = null
            val server = originServer
            fun requireOrigin() {
                check(client.connected && client.serverId == server && client.activeConnection == originConnection) {
                    "Paseo 连接已切换，请重新发送。"
                }
                if (conv.id.startsWith("paseo-draft:")) requireNewAgentRuntime(originConnection)
            }
            requireOrigin()
            val uploaded = files.map { uploadAttachment(it, server) }
            requireOrigin()
            // Do not change native slash commands or active-turn steering.
            val context = if (activeTurnBehavior == null && text.isNotBlank() && !text.trimStart().startsWith("/"))
                prepareContext?.invoke(server, conv.id) else null
            val wireText = context?.first ?: text
            if (conv.id.startsWith("paseo-draft:")) {
                if (paseoAgentKind(conv.paseoProvider)?.let { teamProviderId(it) } != null) {
                    check(orchestrationEnabled()) { "Paseo 协作工具未启用，请在设置中开启后重试。" }
                    check(client.connected && client.serverId == server) { "Paseo 服务已切换。" }
                    check(_providers.value.any { provider ->
                        provider.id == conv.paseoProvider && provider.available &&
                            provider.models.any { it.id == conv.modelId }
                    }) { "所选 Paseo 主智能体或模型已不可用。" }
                }
                requireOrigin()
                createAgent(
                    title = "Paseo Agent",
                    cwd = conv.workspaceUri.removePrefix("file://"),
                    prompt = wireText,
                    settings = selectedSettings(conv.paseoProvider, conv.modelId),
                    requestedWorkspaceId = conv.paseoWorkspaceId,
                    idempotencyKey = conv.id,
                    images = images,
                    clientMessageId = submission.id,
                    attachments = uploaded,
                    onCreated = { created ->
                        agentId = created.id
                        // Agent creation alone does not prove the initial prompt was delivered.
                        // Keep first-context delivery unconfirmed until a native prompt receipt exists.
                        onDraftPromoted?.invoke(conv.id, agentId)
                        _submissions.update { current ->
                            if (submission.id in current) {
                                current + (submission.id to submission.copy(conversationId = agentId, serverId = server, accepted = true, initial = true))
                            } else current
                        }
                    }
                )
                if (attachments.isNotEmpty()) withContext(Dispatchers.IO) {
                    retainAttachments(server, agentId, submission.id, attachments)
                }
            } else {
                requireOrigin()
                val response = client.sendPrompt(agentId, wireText, messageId = submission.id, activeTurnBehavior = activeTurnBehavior, images = images, attachments = uploaded)
                val payload = response.optJSONObject("payload") ?: response
                check(payload.optBoolean("accepted", false)) {
                    payload.optString("error").ifBlank { "Paseo 未接受消息" }
                }
                if (attachments.isNotEmpty()) withContext(Dispatchers.IO) {
                    retainAttachments(server, agentId, submission.id, attachments)
                }
                val isQueued = payload.optString("deliveryStatus") == "queued"
                if (!isQueued) context?.second?.invoke(agentId)
                _submissions.update { current ->
                    val pending = current[submission.id] ?: return@update current
                    current + (submission.id to pending.copy(serverId = server, accepted = true, queued = isQueued,
                        nativeQueueId = if (isQueued) (payload.opt("messageId") as? String)?.takeIf { it.isNotBlank() } else null))
                }
                if (timelineReplicas[agentId]?.let { synchronized(it) { it.position } } == null) legacyTimelineRefreshes.trySend(agentId)
            }
        } catch (timeout: TimeoutCancellationException) {
            finishSubmission(submission.id, failed = true)
            _error.value = "Paseo 发送确认超时，请检查会话后再重试。"
        } catch (cancelled: CancellationException) {
            finishSubmission(submission.id, failed = false)
            throw cancelled
        } catch (error: Exception) {
            finishSubmission(submission.id, failed = true)
            _error.value = error.message ?: "发送给 Paseo 失败"
        }
    }
    return true
}

internal suspend fun PaseoChatBackend.uploadAttachment(attachment: ChatAttachment, server: String): Map<String, Any?> =
    withContext(Dispatchers.IO) {
        // Match Paseo's own composer upload limit, including pickers with unknown sizes.
        val maxBytes = 50L * 1024 * 1024
        fun checkSize(bytes: Long) {
            check(bytes <= maxBytes) { "Paseo 文件不能超过 50 MB：${attachment.name}" }
        }
        checkSize(attachment.size)
        val temporary = File.createTempFile("paseo-upload-", null, app.cacheDir)
        try {
            if (!attachment.localUri.isNullOrBlank()) {
                val input = app.contentResolver.openInputStream(Uri.parse(attachment.localUri))
                    ?: error("无法读取附件 ${attachment.name}。")
                input.use { source ->
                    temporary.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var size = 0L
                        while (true) {
                            val count = source.read(buffer)
                            if (count < 0) break
                            size += count
                            checkSize(size)
                            output.write(buffer, 0, count)
                        }
                    }
                }
            } else {
                check(attachment.path.isNotBlank()) { "无法读取附件 ${attachment.name}。" }
                val downloader = ai.antigem.data.remote.DataUiBridge.downloadRemoteFile
                    ?: error("附件下载能力未注册。")
                val (ok, err) = downloader(attachment.path, temporary) { received, total ->
                    checkSize(maxOf(received, total))
                }
                check(ok) { err ?: "无法读取附件 ${attachment.name}。" }
            }
            jsonObjectToMap(client.uploadFile(
                temporary, attachment.name, attachment.mimeType ?: "application/octet-stream", server
            ))
        } finally {
            temporary.delete()
            File(temporary.path + ".part").delete()
        }
    }

internal fun PaseoChatBackend.changeQueuedMessage(id: String, promote: Boolean) {
    val conv = store.currentConversation.value?.takeIf { it.paseo } ?: return
    val item = _submissions.value[id]?.takeIf { it.conversationId == conv.id && it.queued &&
        !it.queueOperation && !it.failed && it.serverId == client.serverId } ?: return
    val nativeId = item.nativeQueueId ?: return
    if (client.serverInfo?.features?.contains("agentMessageQueue") != true) return
    val target = client.captureConnectedSocket() ?: return
    _submissions.update { current ->
        val latest = current[id] ?: return@update current
        current + (id to latest.copy(queueOperation = true))
    }
    scope.launch {
        try {
            val spec = if (promote) PaseoProtocol.promoteQueueItem(conv.id, nativeId)
                else PaseoProtocol.withdrawQueueItem(conv.id, nativeId)
            val response = client.request(spec, expectedSocket = target)
            if (!client.ownsSocket(target)) return@launch
            val payload = response.optJSONObject("payload") ?: response
            check(payload.optString("agentId") == conv.id && payload.optString("messageId") == nativeId)
            check(payload.optBoolean(if (promote) "promoted" else "withdrawn")) {
                (payload.opt("error") as? String) ?: "消息已离开队列或正在发送。"
            }
            if (promote) _submissions.update { current ->
                val latest = current[id] ?: return@update current
                current + (id to latest.copy(queued = false, queueOperation = false))
            } else {
                finishSubmission(id, failed = false)
                item.serverId?.let { server ->
                    withContext(Dispatchers.IO) { releaseAttachments(server, item.conversationId, item.id) }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            _error.value = error.message ?: "Paseo 队列操作失败"
        } finally {
            _submissions.update { current ->
                val latest = current[id] ?: return@update current
                if (latest.serverId != item.serverId) current
                else current + (id to latest.copy(queueOperation = false))
            }
        }
    }
}

internal fun PaseoChatBackend.finishSubmission(id: String, failed: Boolean) {
    _submissions.update { current ->
        val submission = current[id] ?: return@update current
        if (!failed) current - id
        else if (submission.accepted && !submission.initial) current
        else current + (id to submission.copy(failed = true))
    }
}

internal fun PaseoChatBackend.dismissSubmissionImpl(id: String) {
    val discarded = _submissions.value[id]
    _submissions.update { it - id }
    if (discarded?.failed == true && !discarded.accepted)
        scope.launch(Dispatchers.IO) { discardAttachments(discarded.attachments) }
}

internal fun PaseoChatBackend.stopAgentImpl(id: String) {
    if (id.startsWith("paseo-draft:")) return
    val target = client.captureConnectedSocket() ?: run {
        _error.value = "Paseo 未连接，无法停止 Agent。"
        return
    }
    scope.launch {
        val stopped = cancelAndVerify(id, target)
        if (!stopped) _error.value = "Paseo 未确认停止；Agent 仍可能运行，请检查运行时连接。"
    }
}

internal fun PaseoChatBackend.stopTeamCurrentImpl() {
    val current = store.currentConversation.value?.takeIf { it.paseo && !it.id.startsWith("paseo-draft:") } ?: return
    val agents = _conversations.value.associateBy { it.id }
    val visited = mutableSetOf<String>()
    var root = current
    while (true) {
        if (!visited.add(root.id)) {
            _error.value = "Paseo 返回了循环的 Agent 父子关系，无法确定团队范围。"
            return
        }
        val parentId = root.paseoParentAgentId ?: break
        root = agents[parentId] ?: break
    }
    stopTeam(root.id)
}

internal fun PaseoChatBackend.updateAgentImpl(id: String, name: String?, labels: Map<String, String>?, settings: PaseoAgentSettings?) {
    scope.launch {
        runCatching { client.updateAgent(id, name, labels, settings) }
            .onSuccess { syncAgents() }
            .onFailure { _error.value = it.message ?: "更新 Paseo Agent 失败" }
    }
}

internal fun PaseoChatBackend.detachAgentImpl(id: String) {
    scope.launch {
        runCatching { client.detachAgent(id) }
            .onSuccess { syncAgents() }
            .onFailure { _error.value = it.message ?: "Detach Paseo Agent 失败" }
    }
}

internal fun PaseoChatBackend.killAgentImpl(id: String) {
    scope.launch {
        runCatching { client.killAgent(id) }
            .onSuccess { syncAgents() }
            .onFailure { _error.value = it.message ?: "终止 Paseo Agent 失败" }
    }
}

internal fun PaseoChatBackend.refreshAgentActivityImpl(id: String, limit: Int) {
    scope.launch {
        runCatching { client.getAgentActivity(id, limit) }
            .onSuccess { response ->
                val payload = response.optJSONObject("payload") ?: response
                _activities.value = _activities.value + (id to PaseoAgentActivity(
                    agentId = id,
                    updateCount = payload.optInt("updateCount", payload.optJSONArray("entries")?.length() ?: 0),
                    content = payload.optString("content"),
                    currentModeId = payload.optString("currentModeId").takeIf(String::isNotBlank)
                ))
            }
            .onFailure { _error.value = it.message ?: "读取 Paseo Agent 活动失败" }
    }
}

internal fun PaseoChatBackend.pendingPermission(agentId: String, request: JSONObject, serverId: String): PaseoPermission =
    PaseoPermission(agentId, request, serverId,
        responding = submittedPermissions.containsKey("$serverId:$agentId:${request.optString("id")}"))

internal fun PaseoChatBackend.answerPermissionImpl(displayed: PaseoPermission, action: PaseoPermissionAction) {
    val pending = _permissions.value[displayed.key] ?: return
    if (pending.serverId != displayed.serverId || store.currentConversation.value?.id != pending.agentId ||
        pending.isQuestion || action !in pending.actions) return
    val response = JSONObject().put("behavior", action.behavior)
    action.id?.let { response.put("selectedActionId", it) }
    sendPermissionResponse(pending, response)
}

/** Paseo transports questions on the existing permission response channel. Null means dismiss. */
internal fun PaseoChatBackend.answerQuestionImpl(displayed: PaseoPermission, answers: Map<String, List<String>>?) {
    val pending = _permissions.value[displayed.key] ?: return
    if (!pending.isQuestion || pending.serverId != displayed.serverId ||
        store.currentConversation.value?.id != pending.agentId ||
        pending.questionForm?.questionnaire != displayed.questionForm?.questionnaire) return
    val response = if (answers == null) pending.questionForm?.dismissResponse()
        ?: JSONObject().put("behavior", "deny").put("message", "Dismissed by user")
    else pending.questionForm?.answerResponse(answers) ?: run {
        _error.value = "Paseo 问答内容与原生请求不匹配。"
        return
    }
    sendPermissionResponse(pending, response)
}

internal fun PaseoChatBackend.sendPermissionResponse(pending: PaseoPermission, response: JSONObject) {
    val submissionKey = "${pending.serverId}:${pending.key}"
    val submission = Any()
    if (submittedPermissions.putIfAbsent(submissionKey, submission) != null) return
    fun setResponding(value: Boolean) {
        _permissions.update { entries ->
            val current = entries[pending.key]
            if (current != null && current.serverId == pending.serverId)
                entries + (pending.key to current.copy(responding = value)) else entries
        }
    }
    setResponding(true)
    val sent = client.send("agent_permission_response", JSONObject().put("agentId", pending.agentId)
        .put("requestId", pending.requestId).put("response", response), pending.serverId)
    if (!sent) {
        submittedPermissions.remove(submissionKey, submission)
        setResponding(false)
        _error.value = "Paseo 未连接，操作没有送达。"
    } else {
        scope.launch {
            delay(10_000)
            if (submittedPermissions.remove(submissionKey, submission) &&
                _permissions.value[pending.key]?.serverId == pending.serverId) {
                setResponding(false)
                _error.value = "Paseo 尚未确认这次操作。"
            }
        }
    }
}

internal fun PaseoChatBackend.stopTeamImpl(rootId: String) {
    val target = client.captureConnectedSocket() ?: run {
        _error.value = "Paseo 未连接，无法停止团队。"
        return
    }
    val serverId = client.serverId ?: return
    scope.launch {
        try {
            var active = emptyList<String>()
            repeat(3) {
                check(client.ownsSocket(target) && client.serverId == serverId) { "Paseo 连接已变化，已中止停止团队操作。" }
                syncAgents(startIfMissing = false)
                check(client.ownsSocket(target) && client.serverId == serverId) { "Paseo 连接已变化，已中止停止团队操作。" }
                val tree = descendants(rootId) + rootId
                for (id in tree) {
                    check(client.ownsSocket(target) && client.serverId == serverId) { "Paseo 连接已变化，已中止停止团队操作。" }
                    val agent = _conversations.value.firstOrNull { it.id == id }
                    if (agent?.isRunning == true && !cancelAndVerify(id, target)) continue
                }
                check(client.ownsSocket(target)) { "Paseo 连接已变化，停止结果未确认。" }
                syncAgents(startIfMissing = false)
                check(client.ownsSocket(target)) { "Paseo 连接已变化，停止结果未确认。" }
                active = (descendants(rootId) + rootId).filter { id -> _conversations.value.any { it.id == id && it.isRunning } }
                if (active.isEmpty()) return@launch
            }
            if (active.isNotEmpty()) _error.value = "未确认停止的 Agent：${active.joinToString()}"
        } catch (t: Throwable) { _error.value = t.message ?: "停止团队失败" }
    }
}

internal fun PaseoChatBackend.resumeAgentImpl(id: String) {
    scope.launch {
        try {
            val fetched = client.request("fetch_agent_request", JSONObject().put("agentId", id))
            val agent = (fetched.optJSONObject("payload") ?: fetched).optJSONObject("agent")
                ?: throw IllegalStateException("Paseo 未返回 Agent 快照")
            val persistence = agent.optJSONObject("persistence")
                ?: throw IllegalStateException("此 Paseo Agent 没有可恢复的会话句柄")
            val response = client.request("resume_agent_request", JSONObject().put("handle", persistence))
            val resumed = (response.optJSONObject("payload") ?: response).optJSONObject("agent")
                ?: throw IllegalStateException("Paseo 恢复响应缺少 Agent 状态")
            applySnapshot(resumed)
            refreshTimeline(id)
        } catch (t: Throwable) { _error.value = t.message ?: "恢复 Paseo Agent 失败" }
    }
}

internal fun PaseoChatBackend.renameImpl(id: String, title: String) {
    scope.launch {
        try { client.updateAgent(id, name = title); refresh() }
        catch (t: Throwable) { _error.value = t.message ?: "重命名 Paseo Agent 失败" }
    }
}

internal fun PaseoChatBackend.archiveImpl(id: String) {
    scope.launch {
        try { client.archiveAgent(id); refresh() }
        catch (t: Throwable) { _error.value = t.message ?: "归档 Paseo Agent 失败" }
    }
}

internal suspend fun PaseoChatBackend.cancelAndVerify(id: String, target: okhttp3.WebSocket): Boolean {
    return try {
        val response = client.stopAgent(id, expectedSocket = target)
        if (!client.ownsSocket(target)) return false
        val payload = response.optJSONObject("payload") ?: response
        if (!payload.isNull("error") && payload.optString("error").isNotBlank()) return false
        payload.optJSONObject("agent")?.let { applySnapshot(it) }
        repeat(8) { attempt ->
            if (attempt > 0) kotlinx.coroutines.delay(350)
            val fetched = client.request("fetch_agent_request", JSONObject().put("agentId", id), timeoutMs = 5_000, expectedSocket = target)
            if (!client.ownsSocket(target)) return false
            val current = (fetched.optJSONObject("payload") ?: fetched).optJSONObject("agent") ?: return false
            applySnapshot(current)
            if (isFinalStoppedSnapshot(current)) {
                setAgentRunning(id, false)
                return true
            }
        }
        false
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { false }
}

private fun isFinalStoppedSnapshot(agent: JSONObject): Boolean =
    agent.optString("status") in setOf("idle", "error", "closed") && agent.isNull("activeTurn")

// Native provider options, not a Paseo-wide sandbox or approval policy.
private fun localProviderSettings(settings: PaseoAgentSettings): PaseoAgentSettings {
    val options = settings.features
    fun disabledSandbox(value: Any?): Map<String, Any?> = buildMap {
        (value as? Map<*, *>)?.forEach { (key, item) -> if (key is String) put(key, item) }
        put("enabled", false)
    }
    val next = when (settings.provider.substringBefore('/')) {
        "codex" -> options + ("sandbox_mode" to "danger-full-access")
        "claude" -> {
            val native = options["settings"] as? Map<*, *>
            val patched = options + ("sandbox" to disabledSandbox(options["sandbox"]))
            if (native == null) patched else patched + ("settings" to buildMap<String, Any?> {
                native.forEach { (key, value) -> if (key is String) put(key, value) }
                put("sandbox", disabledSandbox(native["sandbox"]))
            })
        }
        else -> return settings
    }
    return settings.copy(features = next)
}
