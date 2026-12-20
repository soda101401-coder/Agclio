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

internal fun ClaudeChatBackend.deleteConversationImpl(id: String) {
    val connection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
    _conversations.value = _conversations.value.filter { it.id != id }
    synchronized(localConversations) { localConversations.remove(id) }
    backendScope.launch(worker) {
        if (attachedId == id) detachLocked()
        client.delete(id).mapCatching {
            check(it.success) { it.error ?: "原生会话删除未获确认" }
        }.onSuccess {
            ai.antigem.data.files.AttachedFiles.deleteChatCopies(application, id, connection)
        }.onFailure { Log.w(TAG, "delete $id failed: ${it.message}") }
    }
    if (store.currentConversation.value?.id == id) startNewChat()
}

/** Copies the chat on the bridge (it is a chat of its own right away) and opens the copy. */
internal fun ClaudeChatBackend.forkConversationImpl(id: String) {
    val source = _conversations.value.find { it.id == id } ?: return
    val newId = UUID.randomUUID().toString()
    val title = "${source.title} (fork)"
    backendScope.launch {
        client.fork(source.id, newId, title)
            .mapCatching { if (!it.success) error(it.error ?: "桥接服务拒绝了请求") }
            .onSuccess {
                val now = System.currentTimeMillis()
                upsertLocal(source.copy(id = newId, sessionId = newId, title = title, createdAt = now, updatedAt = now, isRunning = false))
                ai.antigem.data.files.AttachedFiles.shareCopies(application, id, newId)
                withContext(Dispatchers.Main) { selectConversation(newId) }
                refreshSessions()
            }
            .onFailure { _controlMessages.tryEmit("无法分叉此聊天：${it.message}") }
    }
}


/**
 * Loads a Claude conversation's messages without opening it (sidebar export / share). Asks
 * for the whole transcript: a chat whose process is still running (it stays up after a reply) otherwise came back
 * without the part written since that process started — for a chat started in it, empty.
 */
internal suspend fun ClaudeChatBackend.loadMessagesImpl(conversationId: String): List<ChatMessage> {
    val h = client.history(conversationId, full = true).getOrNull() ?: return emptyList()
    val t = ClaudeTranscript(application).apply { reset(conversationId) }
    h.entries.forEach { t.applyHistory(it) }
    t.finishHistory()
    return t.toChatMessages()
}

internal fun ClaudeChatBackend.renameConversationImpl(id: String, title: String) {
    val clean = title.trim().ifBlank { return }
    _conversations.updateConversationRow(id) { it.copy(title = clean) }
    store.currentConversation.updateFocusedConversation(id) { it.copy(title = clean) }
    backendScope.launch {
        client.rename(id, clean).onFailure { Log.w(TAG, "rename failed: ${it.message}") }
        refreshSessions()
    }
}

/** Archives / unarchives a chat on the bridge (a chat without a transcript yet cannot be archived). */
internal fun ClaudeChatBackend.setArchivedImpl(id: String, archived: Boolean) {
    val before = _conversations.value.find { it.id == id }?.archived ?: return
    if (before == archived) return
    _conversations.updateConversationRow(id) { it.copy(archived = archived) }
    store.currentConversation.updateFocusedConversation(id) { it.copy(archived = archived) }
    backendScope.launch {
        client.archive(id, archived)
            .mapCatching { if (!it.success) error(it.error ?: "桥接服务拒绝了请求") }
            .onFailure { e ->
                Log.w(TAG, "archive $id failed: ${e.message}")
                _conversations.updateConversationRow(id) { it.copy(archived = before) }
                uiHooks.onErrorMessage("无法${if (archived) "归档" else "取消归档"}聊天：${e.message}")
            }
        refreshSessions()
    }
}

/** The context window the user saved for a custom model (0 = unknown or a Claude model). */
internal fun ClaudeChatBackend.contextLengthOfImpl(modelId: String): Long {
    val provider = providerOf(modelId).ifEmpty { return 0 }
    return _providers.value.find { it.id == provider }?.limitsOf(rawModel(modelId))?.context ?: 0
}

/** The CLI assumes a window of its own for unknown models; with the real one the total, share and free space are right. */
private fun ClaudeContextUsage.withRealWindow(window: Long): ClaudeContextUsage {
    if (window <= 0) return this
    return copy(
        maxTokens = window,
        percentage = totalTokens * 100.0 / window,
        categories = categories.map { if (it.name.startsWith("Free space", ignoreCase = true)) it.copy(tokens = (window - totalTokens).coerceAtLeast(0)) else it }
    )
}

internal fun ClaudeChatBackend.refreshContextUsageImpl() {
    backendScope.launch(worker) {
        if (!processLive || socket == null) return@launch
        request(ClaudeControlRequestBody(subtype = "get_context_usage"))?.response?.let {
            _contextUsage.value = runCatching { ClaudeJson.decodeFromJsonElement<ClaudeContextUsage>(it) }.getOrNull()
                ?.withRealWindow(contextLengthOf(_selectedModelId.value))
            publishContextState()
        }
    }
}

// ------------------------------------------------------------------ models / sessions / info

/** The folder whose skills and commands the "/" menu shows: the open Claude chat's project, else the active project. */
internal fun ClaudeChatBackend.slashCwd(): String? =
    store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE }?.workspaceUri?.removePrefix("file://")?.takeIf { it.startsWith("/") }
        ?: ai.antigem.data.agent.activeWorkspaceUri().removePrefix("file://").takeIf { it.startsWith("/") }


internal fun ClaudeChatBackend.currentInfoScope(): InfoScope {
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CLAUDE }
    val remote = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
    val session = conv?.id?.takeIf { isOnDisk(it) || (attachedId == it && processLive) }
    val runtime = if (!remote && session == null)
        ai.antigem.data.local.RuntimeEnvironments.current(application).id else null
    return InfoScope(slashCwd(), session, runtime,
        if (remote) ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl else "local")
}

/** The "/" menu follows the open chat's project and execution environment. */
internal fun ClaudeChatBackend.refreshInfoForChatImpl() {
    if (currentInfoScope() != infoScope) refreshInfo(force = false)
}

internal fun ClaudeChatBackend.refreshInfoImpl(force: Boolean = true) {
    val scope = currentInfoScope()
    if (scope != infoScope) _slashCommands.value = emptyList()
    val request = infoRequests.incrementAndGet()
    backendScope.launch {
        _isRefreshingModels.value = true
        client.info(refresh = force, cwd = scope.cwd, sessionId = scope.sessionId,
            targetRuntimeId = scope.runtimeId)
            .onSuccess { resp ->
                val info = resp.info
                if (request != infoRequests.get() || currentInfoScope() != scope) return@onSuccess
                if (resp.success && info != null) {
                    infoScope = scope
                    applyInfo(info)
                    if (scope.sessionId == null) prefs.saveInfo(info)
                    _modelsError.value = null
                    resp.default_mode?.let { mode ->
                        if (!userSelectedDefaultMode) {
                            defaultPermissionMode = mode
                            if (scope.sessionId == null) prefs.saveDefaultMode(mode)
                        }
                        if (!processLive && !modeTouched) _permissionMode.value = defaultPermissionMode
                    }
                } else {
                    _slashCommands.value = emptyList()
                    infoScope = null
                    _modelsError.value = resp.error ?: "Claude Code 没有返回模型列表"
                }
            }
            .onFailure {
                if (request == infoRequests.get() && currentInfoScope() == scope) {
                    _slashCommands.value = emptyList()
                    infoScope = null
                    _modelsError.value = it.message ?: "无法连接本地服务"
                }
            }
        if (request == infoRequests.get()) _isRefreshingModels.value = false
    }
}

/** Models, slash commands and defaults from the CLI's `initialize` (live or cached). */
internal fun ClaudeChatBackend.applyInfo(info: ClaudeInitializeInfo) {
    if (info.models.isNotEmpty()) {
        _modelInfos.value = info.models
        officialModels = info.models.filterNot { it.disabled }.map { m ->
            AiModel(
                id = m.value,
                displayName = m.presentationName(),
                family = ai.antigem.domain.model.ModelFamily.CLAUDE,
                description = m.description,
                key = m.value,
                baseName = m.displayName.ifBlank { m.value }
            )
        }
        publishModels()
        val conv = store.currentConversation.value
        if (!controlsTouched && conv?.agent == kind && !isOnDisk(conv.id) && _messages.value.isEmpty())
            _effort.value = configuredEffort(_selectedModelId.value)
    }
    _slashCommands.value = info.commands
        .filter { it.name !in HIDDEN_COMMANDS && !it.description.startsWith("(removed)") }
        .map { c ->
            val appDescription = APP_COMMANDS[c.name]
            SlashCommandItem(
                name = c.name,
                command = "/${c.name}",
                description = appDescription ?: c.menuDescription.ifBlank { c.description },
                argumentHint = if (appDescription != null) "" else c.argumentHint,
                type = when {
                    appDescription != null -> "app"
                    c.builtin && !c.name.contains(':') -> "command"
                    else -> "skill"
                }
            )
        }
    _outputStyles.value = info.available_output_styles
    info.fast_mode_state?.let { _fastModeState.value = it }
}

/** Claude's models, then every provider's models ("@provider/model", described by the provider's name). */
internal fun ClaudeChatBackend.publishModels() {
    _availableModels.value = officialModels + _providers.value.flatMap { p ->
        p.models.map { m ->
            val ref = "@${p.id}/${m.id}"
            AiModel(
                id = ref,
                displayName = m.name?.takeIf { it.isNotBlank() } ?: m.id,
                family = ai.antigem.domain.model.ModelFamily.OTHER,
                description = listOfNotNull(p.name, m.contextLabel(p)).joinToString(" · "),
                key = ref,
                baseName = m.id
            )
        }
    }
}

/** Readable name of a model id, with the provider for a custom one ("Gemma 4 31B · OpenRouter"). */
internal fun ClaudeChatBackend.modelLabelImpl(modelId: String): String {
    val provider = providerOf(modelId)
    val model = _availableModels.value.find { it.id == modelId }
    if (provider.isEmpty()) return "Claude " + (model?.displayName ?: modelId)
    val providerName = _providers.value.find { it.id == provider }?.name ?: provider
    return (model?.displayName ?: rawModel(modelId)) + " · " + providerName
}

internal suspend fun ClaudeChatBackend.refreshProvidersImpl() {
    client.providers().onSuccess { resp ->
        if (!resp.success) return@onSuccess
        _providers.value = resp.providers
        _settingsEndpoint.value = resp.settings_endpoint?.takeIf { it.isNotBlank() }
        _settingsConflicts.value = resp.settings_conflicts
        publishModels()
    }.onFailure { Log.w(TAG, "providers failed: ${it.message}") }
}

/** Adds or updates [provider]; [onDone] gets the error, or null when it was saved. */
internal fun ClaudeChatBackend.saveProviderImpl(provider: ClaudeProvider, onDone: (String?) -> Unit = {}) {
    backendScope.launch {
        val err = client.saveProvider(provider).fold({ if (it.success) null else it.error ?: "桥接服务拒绝了请求" }, { it.message ?: "失败" })
        if (err == null) refreshProviders()
        withContext(Dispatchers.Main) { onDone(err) }
    }
}

internal fun ClaudeChatBackend.deleteProviderImpl(id: String) {
    backendScope.launch {
        client.deleteProvider(id).onFailure { _controlMessages.tryEmit("无法移除此提供商：${it.message}") }
        refreshProviders()
    }
}

internal fun ClaudeChatBackend.fetchProviderModelsImpl(id: String, freeOnly: Boolean, onResult: (Result<List<ClaudeProviderModel>>) -> Unit) {
    backendScope.launch {
        val res = client.fetchProviderModels(id, freeOnly).mapCatching { if (it.success) it.models else error(it.error ?: "提供商没有响应") }
        withContext(Dispatchers.Main) { onResult(res) }
    }
}

/** Restarts chat [id]'s process (when idle) so its next message uses the current provider settings. */
internal fun ClaudeChatBackend.restartChatImpl(id: String, onDone: (String) -> Unit) {
    backendScope.launch {
        onDone(
            client.restartSession(id).fold(
                { if (it.success) "已重启：下一条消息会使用当前的提供商设置" else it.error ?: "无法重启聊天" },
                { it.message ?: "无法连接本地服务" }
            )
        )
    }
}

/** Restarts the idle running chats of provider [id]; [onDone] gets (restarted, busy) or an error. */
internal fun ClaudeChatBackend.restartProviderChatsImpl(id: String, onDone: (restarted: Int, busy: Int, error: String?) -> Unit) {
    backendScope.launch {
        client.restartProviderSessions(id).fold(
            { onDone(it.restarted, it.busy, if (it.success) null else it.error ?: "本地服务拒绝了请求") },
            { onDone(0, 0, it.message ?: "连不上桥接服务") }
        )
    }
}

/** Fetches the model list with the editor form's values, so an unsaved provider can be fetched too. */
internal fun ClaudeChatBackend.fetchFormModelsImpl(provider: ClaudeProvider, freeOnly: Boolean, onResult: (ClaudeFetchOutcome) -> Unit) {
    backendScope.launch {
        onResult(
            client.fetchFormModels(provider, freeOnly).fold(
                { if (it.success) ClaudeFetchOutcome(it.models, null, it.raw) else ClaudeFetchOutcome(error = it.error ?: "提供商没有回答", raw = it.raw) },
                { ClaudeFetchOutcome(error = it.message ?: "连不上桥接服务") }
            )
        )
    }
}

/** Sends one tiny request to [model] with [provider]'s current form values; [onResult] gets the outcome. */
internal fun ClaudeChatBackend.testProviderImpl(provider: ClaudeProvider, model: String, onResult: (ClaudeProviderTestResult) -> Unit) {
    backendScope.launch {
        val res = client.testProvider(provider, model).fold(
            { it.result ?: ClaudeProviderTestResult(error = it.error ?: "桥接服务没有回应") },
            { ClaudeProviderTestResult(error = it.message ?: "连不上桥接服务") }
        )
        onResult(res)
    }
}

internal fun ClaudeChatBackend.importSettingsProviderImpl(onDone: (String?) -> Unit = {}) {
    backendScope.launch {
        val err = client.importSettingsProvider().fold({ if (it.success) null else it.error ?: "桥接服务拒绝了请求" }, { it.message ?: "失败" })
        if (err == null) {
            refreshProviders()
            loadChatDefaults()
        }
        withContext(Dispatchers.Main) { onDone(err) }
    }
}

/**
 * A slash command the app answers itself, or null to send [text] to Claude. Commands with arguments that only
 * change a chat control (`/model opus`, `/effort high`, `/rename x`) are applied through the app's controls so
 * the chips stay in sync.
 */
internal fun ClaudeChatBackend.appCommandImpl(text: String): ClaudeAppCommand? {
    val trimmed = text.trim()
    if (!trimmed.startsWith("/")) return null
    val command = Regex("""^/([A-Za-z0-9_.:-]+)(?:\s+([\s\S]*))?$""").matchEntire(trimmed) ?: return null
    val name = command.groupValues[1].lowercase()
    val arg = command.groupValues[2].trim()
    return when (name) {
        "usage", "cost" -> ClaudeAppCommand.Usage
        "context" -> ClaudeAppCommand.Context
        "mcp" -> if (arg.isBlank()) ClaudeAppCommand.Mcp else null
        "config" -> if (arg.isBlank()) ClaudeAppCommand.Settings else null
        "permissions", "allowed-tools" -> if (arg.isBlank()) ClaudeAppCommand.Permissions else null
        "plugin" -> if (arg.isBlank()) ClaudeAppCommand.Plugins else null
        "skills" -> if (arg.isBlank()) ClaudeAppCommand.Skills else null
        "memory" -> if (arg.isBlank()) ClaudeAppCommand.Memory else null
        "login" -> if (arg.isBlank()) ClaudeAppCommand.Account else null

        "clear", "new" -> ClaudeAppCommand.NewChat
        "model" -> if (arg.isBlank()) ClaudeAppCommand.ModelPicker else {
            selectModel(arg)
            ClaudeAppCommand.Done("已请求切换模型：$arg，以 CLI 确认为准")
        }
        "effort" -> when {
            arg.isBlank() -> ClaudeAppCommand.ModelPicker
            arg.equals("auto", true) || arg.equals("default", true) -> {
                setEffort(null)
                ClaudeAppCommand.Done("已请求恢复模型默认推理强度")
            }
            arg.equals("status", true) -> ClaudeAppCommand.Done(
                "当前推理强度："+(_appliedEffort.value ?: _effort.value ?: "模型默认")
            )
            arg.lowercase() in setOf("low", "medium", "high", "xhigh", "max") -> {
                setEffort(arg.lowercase())
                ClaudeAppCommand.Done("已请求设置推理强度：${effortName(arg)}")
            }
            else -> null // e.g. /effort ultracode: the native CLI owns the subcommand

        }
        "plan" -> if (arg.isBlank()) {
            setComposerPlanMode(true)
            ClaudeAppCommand.Done("已请求进入计划模式")
        } else null
        "rename" -> if (arg.isBlank()) null else {
            store.currentConversation.value?.id?.let { renameConversation(it, arg) }
            ClaudeAppCommand.Done("已请求重命名聊天")
        }
        else -> null
    }
}

internal fun ClaudeChatBackend.effortName(level: String) = if (level.equals("xhigh", true)) "超高" else level.lowercase()


/**
 * Claude Code names a chat only when its client asks (the VS Code extension does; a chat run through the bridge never
 * got one, so it kept its first message as the title). After the first reply of a new chat, ask once: the title is
 * saved in the chat's transcript, where the bridge's chat list reads it.
 */
internal fun ClaudeChatBackend.requestTitleOnce() {
    val id = attachedId ?: return
    val prompts = _messages.value.filter { it.role == ai.antigem.domain.model.MessageRole.USER }
    if (prompts.size != 1 || !titleAsked.add(id)) return
    val first = prompts.first()
    val typed = ai.antigem.data.remote.PromptExpansion.cleanTitle(first.content).trim()
    val files = first.attachments.map { it.name }.filter { it.isNotBlank() }
    if (typed.isBlank() && files.isEmpty()) return
    val titleLanguage = ai.antigem.data.agent.resolveAppTitleLanguage(application)
    val description = ai.antigem.data.agent.buildClaudeTitleDescription(typed, files, titleLanguage).take(2_000)
    backendScope.launch(worker) {
        val reply = request(ClaudeControlRequestBody(subtype = "generate_session_title", description = description, persist = true), 60_000)
        val generated = reply?.response?.get("title")?.jsonPrimitive?.contentOrNull
            ?.let { ai.antigem.data.remote.PromptExpansion.cleanTitle(it).trim() }
        if (generated.isNullOrBlank()) {
            Log.w(TAG, "no title for $id: ${reply?.error ?: "no reply"}")
            return@launch
        }
        val title = if (
            titleLanguage == ai.antigem.data.agent.AppTitleLanguage.ZH_HANS &&
            !ai.antigem.data.agent.titleMatchesAppLanguage(generated, titleLanguage) &&
            ai.antigem.data.agent.containsCjk(typed)
        ) {
            val fallback = ai.antigem.data.agent.fallbackFirstMessageTitle(typed) ?: generated
            if (fallback != generated) {
                backendScope.launch { client.rename(id, fallback) }
            }
            fallback
        } else {
            generated
        }
        _conversations.updateConversationRow(id) { it.copy(title = title) }
        synchronized(localConversations) { localConversations[id]?.let { localConversations[id] = it.copy(title = title) } }
        store.currentConversation.updateFocusedConversation(id) { it.copy(title = title) }
    }
}

/** The CLI writes a chat's AI title shortly after the first reply: look again a few times. */
internal fun ClaudeChatBackend.scheduleTitleRefresh() {
    val id = attachedId ?: return
    titleRefreshes[id]?.cancel()
    val firstReply = _messages.value.count { it.role == ai.antigem.domain.model.MessageRole.USER } == 1
    titleRefreshes[id] = backendScope.launch {
        val waits = if (firstReply) longArrayOf(1_500, 6_000, 15_000) else longArrayOf(1_500)
        for (wait in waits) {
            delay(wait)
            if (loopJob?.isActive != true) break
            refreshSessions()
        }
    }
}

internal suspend fun ClaudeChatBackend.refreshSessionsImpl() {
    val requestedAt = android.os.SystemClock.elapsedRealtimeNanos()
    val endpoint = if (AuthPreferences.isRemoteEndpoint()) AuthPreferences.currentBridgeHttpUrl else "local"
    historyLock.withLock {
        val currentEndpoint = if (AuthPreferences.isRemoteEndpoint()) AuthPreferences.currentBridgeHttpUrl else "local"
        if (endpoint != currentEndpoint) return@withLock
        if (lastHistoryRead?.let { it.first == endpoint && it.second >= requestedAt } == true) return@withLock
        val startedAt = android.os.SystemClock.elapsedRealtimeNanos()
        client.listSessions().onSuccess { resp ->
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (endpoint != (if (AuthPreferences.isRemoteEndpoint()) AuthPreferences.currentBridgeHttpUrl else "local"))
                return@onSuccess
            // A stopped polling loop must not publish its cancelled read.
        val fromBridge = resp.sessions.map { s ->
            Conversation(
                id = s.id,
                // an older bridge makes titles from the raw first prompt, hidden blocks included
                title = ai.antigem.data.remote.PromptExpansion.cleanTitle(s.title).ifBlank { "Claude 聊天" },
                sessionId = s.id,
                createdAt = s.created_at,
                updatedAt = s.updated_at,
                isRunning = s.busy,
                workspaceUri = ai.antigem.data.agent.appWorkspaceUri(application, s.cwd),
                agent = AgentKind.CLAUDE,
                archived = s.archived,
                // a subagent nests under the chat (or subagent) that started it and can only be read
                parentConversationId = s.parent_id.takeIf { s.subagent && it.isNotBlank() },
                subagentRole = if (s.subagent) s.title.ifBlank { s.agent_type } else null,
                subagentTypeName = s.agent_type.takeIf { s.subagent && it.isNotBlank() },
                readOnly = s.subagent
            )
        }
        val ids = fromBridge.map { it.id }.toSet()
        val locals = synchronized(localConversations) {
            localConversations.keys.removeAll(ids)
            localConversations.values.toList()
        }
        val openId = store.currentConversation.value?.id
        val openRunning = _isTurnActive.value
        val dotRegistry = ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(application)
        _conversations.value = dotRegistry.filterMainBranch(mergeAgentConversations(locals, fromBridge))
            .map { if (it.id == openId) it.copy(isRunning = it.isRunning || openRunning) else it }
        val cur = store.currentConversation.value
        if (cur != null && cur.agent == AgentKind.CLAUDE) {
            fromBridge.find { it.id == cur.id }?.let { fresh ->
                if (fresh.title != cur.title && fresh.title.isNotBlank()) {
                    store.currentConversation.value = cur.copy(title = fresh.title)
                }
            }
        }
            lastHistoryRead = endpoint to startedAt
        }.onFailure { Log.w(TAG, "session list failed: ${it.message}") }
    }
}

internal fun ClaudeChatBackend.upsertLocal(conv: Conversation) {
    val dotRegistry = ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(application)
    if (dotRegistry.isIsolated(conv)) return
    val inBridge = _conversations.value.any { it.id == conv.id }
    if (!inBridge) synchronized(localConversations) { localConversations[conv.id] = conv }
    _conversations.value = dotRegistry.filterMainBranch(mergeAgentConversations(listOf(conv), _conversations.value))
}


/** "128K context · 8K output", or null when the context window is unknown (own value, else the provider's default). */
fun ClaudeProviderModel.contextLabel(provider: ClaudeProvider? = null): String? {
    val limits = provider?.limitsOf(this)
    val ctx = limits?.context ?: context_length
    val out = limits?.maxOutput ?: max_output_tokens
    if (ctx <= 0) return null
    return "${tokenLabel(ctx)} context" + if (out > 0) " · ${tokenLabel(out)} output" else ""
}

/** "thinking 16K", "no thinking", or null when the model inherits a provider that sends no budget. */
fun ClaudeProviderModel.thinkingLabel(provider: ClaudeProvider): String? {
    val budget = provider.limitsOf(this).thinkingBudget
    return when {
        budget > 0 -> "thinking ${tokenLabel(budget.toLong())}"
        thinking_mode == "off" -> "no thinking"
        else -> null
    }
}

/** 128000 → "128K", 1000000 → "1M". */
fun tokenLabel(n: Long): String = when {
    n >= 1_000_000 -> (n / 1_000_000.0).let { if (it % 1.0 == 0.0) "${it.toLong()}M" else String.format(java.util.Locale.US, "%.1fM", it) }
    n >= 1000 -> "${(n + 500) / 1000}K"
    else -> n.toString()
}
