package com.agclio.data.session

import com.agclio.domain.model.ChatMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun RustAgentChatBackend.deleteNativeConversation(
    id: String, onDeleted: () -> Unit = {}, onFailure: ((String) -> Unit)? = null,
) {
    val route = currentRoute()
    val owner = focus
    val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
    scope.launch {
        if (!isCurrentRoute(route)) return@launch
        client.deleteSession(key, extraHeaders = headersForSession(key))
            .onSuccess {
                if (!isCurrentRoute(route)) return@onSuccess
                onDeleted()
                forgetLocalCatalogConversation(id)
                _conversations.value = _conversations.value.filterNot { it.id == id }
                if (activeKey == key && store.currentConversation.value?.let { it.id == id && it.toProviderId() == provider } == true) startNewChat()
            }
            .onFailure { err ->
                if (err is CancellationException) throw err
                if (isCurrentRoute(route)) {
                    if (onFailure != null) onFailure(err.message ?: "删除会话失败。")
                    else if (focus === owner) store.conversationError.value = err.message
                }
            }
    }
}

internal fun RustAgentChatBackend.forkNativeConversation(
    id: String, params: JsonElement = JsonObject(emptyMap()),
    maySelect: () -> Boolean = { true }, beforeSelect: () -> Unit = {},
    afterSelect: (String) -> Unit = {}, onFailure: ((String) -> Unit)? = null,
) {
    val route = currentRoute()
    val owner = focus
    val originalDraft = draftId
    val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
    scope.launch {
        if (!isCurrentRoute(route)) return@launch
        client.forkSession(key, params = params, extraHeaders = headersForSession(key))
            .onSuccess { forked ->
                if (!isCurrentRoute(route)) return@onSuccess
                if (forked.key.profile != route.profile || forked.key.provider != provider ||
                    forked.key.conversationId.isBlank() || forked.key == key) {
                    onFailure?.invoke("分叉返回的会话归属不一致。")
                    return@onSuccess
                }
                val forkedConversation = SessionSummary(
                    key = forked.key, title = forked.canonicalMeta.title.orEmpty(),
                    cwd = forked.canonicalMeta.cwd, updatedAtMs = forked.updatedAtMs,
                    phase = forked.runState.phase, pendingApprovalCount = forked.pendingApprovals.size,
                    canonicalMeta = forked.canonicalMeta, nativeExt = forked.nativeExt,
                ).toConversation()
                upsertCatalogConversation(forkedConversation, route, forked.canonicalMeta.runtimeId)
                if (focus === owner && draftId == originalDraft && maySelect()) {
                    beforeSelect()
                    draftId = null
                    val next = selectFocus(forked.key, route)
                    store.currentConversation.value = forkedConversation
                    attachStream(next)
                    applyFocusedSnapshot(next, forked)
                    if (isCurrentFocus(next)) afterSelect(forked.key.conversationId)
                }
                refreshSessions()
            }
            .onFailure { err ->
                if (err is CancellationException) throw err
                if (isCurrentRoute(route)) {
                    if (onFailure != null) onFailure(err.message ?: "分叉会话失败。")
                    else if (focus === owner) store.conversationError.value = err.message
                }
            }
    }
}

internal fun RustAgentChatBackend.renameNativeConversation(id: String, title: String) {
    val route = currentRoute()
    val owner = focus
    val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
    scope.launch {
        if (!isCurrentRoute(route)) return@launch
        client.renameSession(key, title = title, extraHeaders = headersForSession(key))
            .onSuccess {
                if (!isCurrentRoute(route)) return@onSuccess
                _conversations.value = _conversations.value.map { row ->
                    if (row.id == id) row.copy(title = title) else row
                }
                if (focus === owner && activeKey == key) {
                    store.currentConversation.value = store.currentConversation.value?.copy(title = title)
                }
            }
            .onFailure { err ->
                if (err is CancellationException) throw err
                if (isCurrentRoute(route) && focus === owner) store.conversationError.value = err.message
            }
    }
}

internal fun RustAgentChatBackend.archiveNativeConversation(id: String, archived: Boolean) {
    val route = currentRoute()
    val owner = focus
    val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
    scope.launch {
        if (!isCurrentRoute(route)) return@launch
        client.archiveSession(key, archived = archived, extraHeaders = headersForSession(key))
            .onSuccess {
                if (!isCurrentRoute(route)) return@onSuccess
                _conversations.value = _conversations.value.map { row ->
                    if (row.id == id) row.copy(archived = archived) else row
                }
            }
            .onFailure { err ->
                if (err is CancellationException) throw err
                if (isCurrentRoute(route) && focus === owner) store.conversationError.value = err.message
            }
    }
}

internal fun RustAgentChatBackend.compactNativeConversation(
    id: String,
    params: JsonElement = JsonObject(emptyMap()),
    onFailure: (String) -> Unit = {},
): Boolean {
    val owner = focus?.takeIf { it.key.conversationId == id && isCurrentFocus(it) } ?: return false
    ProviderCapabilityGuard.unsupportedReason(
        provider,
        currentCapabilities(),
        ProviderCapabilityGuard.LifecycleOperation.COMPACT,
    )?.let { reason ->
        store.conversationError.value = reason
        onFailure(reason)
        return false
    }
    scope.launch {
        if (!isCurrentFocus(owner)) return@launch
        client.compactSession(owner.key, params = params, extraHeaders = headersForSession(owner.key))
            .onFailure { err ->
                if (err is CancellationException) throw err
                if (!isCurrentFocus(owner)) return@onFailure
                val message = err.message ?: "Failed to compact session"
                store.conversationError.value = message
                onFailure(message)
            }
    }
    return true
}

internal fun RustAgentChatBackend.dispatchNativeConversationAction(id: String, action: String, params: JsonElement = JsonObject(emptyMap())) {
    val route = currentRoute()
    val focusedOwner = focus?.takeIf { it.key.conversationId == id && isCurrentFocus(it) }
    val owner = focus
    val key = focusedOwner?.key ?: SessionKey(profile = route.profile, provider = provider, conversationId = id)
    fun stillValid(): Boolean = if (focusedOwner != null) isCurrentFocus(focusedOwner) else isCurrentRoute(route)
    scope.launch {
        if (!stillValid()) return@launch
        client.nativeAction(
            key = key,
            action = action,
            params = params,
            extraHeaders = headersForSession(key),
            mayDispatch = ::stillValid,
        ).onFailure { err ->
            if (err is CancellationException) throw err
            if (stillValid() && focus === owner) store.conversationError.value = err.message
        }
    }
}

suspend fun RustAgentChatBackend.editFocusedCodexUserMessage(id: String, messageId: String): Result<String> = runCatching {
    val owner = focus?.takeIf { provider == ProviderId.CODEX && it.key.conversationId == id && isCurrentFocus(it) }
        ?: error("Codex 会话已切换。")
    fun current() = isCurrentFocus(owner) && currentConversation.value?.id == id
    check(current()) { "Codex 会话已切换。" }
    val headers = sessionCommandHeaders(id)
    check(current()) { "Codex 会话已切换。" }

    val reply = client.nativeAction(owner.key, "thread/history/edit",
        buildJsonObject { put("messageId", messageId) }, headers, mayDispatch = ::current).getOrThrow() as? JsonObject
        ?: error("Codex 未返回原始消息。")
    val key = reply["key"] as? JsonObject
    fun field(name: String) = (key?.get(name) as? JsonPrimitive)?.contentOrNull
    check(field("provider") == "codex" && field("profile") == owner.key.profile &&
        field("conversationId") == id && current()) { "Codex 会话已切换。" }
    val text = (reply["text"] as? JsonPrimitive)?.contentOrNull ?: error("Codex 未返回原始消息。")

    // Rust already refreshed the rewound thread. A refresh error must not
    // prevent recovering the draft after a confirmed native edit.
    (reply["refreshError"] as? JsonPrimitive)?.contentOrNull?.let { store.conversationError.value = it }
    text
}.onFailure { if (it is CancellationException) throw it }

private suspend fun RustAgentChatBackend.withOpenCodeNativeOwner(
    id: String, runtimeId: String?, generation: String?, mayDispatch: () -> Boolean,
    keepFocus: Boolean = false,
    request: suspend (SessionKey, Map<String, String>, () -> Boolean) -> Result<JsonElement>,
): Result<JsonElement> = runCatching {
    check(provider == ProviderId.OPENCODE)
    val route = currentRoute()
    val owner = if (keepFocus) focus?.takeIf { it.key.conversationId == id && isCurrentFocus(it) }
        ?: error("OpenCode 会话已切换。") else null
    val key = owner?.key ?: SessionKey(route.profile, provider, id)
    val headers = sessionCommandHeaders(id, start = false) +
        (generation?.let { mapOf("x-agclio-opencode-generation" to it) }.orEmpty())
    // Opening the view need not wait for the async chat stream to bind.
    fun current() = isCurrentRoute(route) && currentConversation.value?.id == id && mayDispatch() &&
        (owner == null || isCurrentFocus(owner)) && (runtimeId == null || sessionRuntimeId(id) == runtimeId)
    check(current()) { "OpenCode 会话已切换。" }
    val response = request(key, headers, ::current).getOrThrow()
    check(current()) { "OpenCode 会话已切换。" }
    response
}.onFailure { if (it is CancellationException) throw it }

internal suspend fun RustAgentChatBackend.revertFocusedOpenCodeNative(
    id: String, params: JsonElement, runtimeId: String?, generation: String?, mayDispatch: () -> Boolean,
): Result<JsonElement> = withOpenCodeNativeOwner(id, runtimeId, generation, mayDispatch, keepFocus = true) { key, headers, current ->
    ProviderCapabilityGuard.unsupportedReason(provider, currentCapabilities(),
        ProviderCapabilityGuard.LifecycleOperation.REVERT)?.let { error(it) }
    client.revertSession(key, params, headers, current, runtimeId)
}

suspend fun RustAgentChatBackend.readFocusedOpenCodeContext(
    id: String, runtimeId: String?, generation: String?, revert: Boolean, mayDispatch: () -> Boolean,
): Result<JsonElement> = withOpenCodeNativeOwner(id, runtimeId, generation, mayDispatch) { key, headers, current ->
    client.nativeAction(key, if (revert) "revert_status" else "context", extraHeaders = headers,
        mayDispatch = current, runtimeId = runtimeId, prepareHostTransport = false)
}

suspend fun RustAgentChatBackend.requestFocusedOpenCodeCompaction(
    id: String, runtimeId: String?, generation: String?, requestId: String, mayDispatch: () -> Boolean,
): Result<JsonElement> = withOpenCodeNativeOwner(id, runtimeId, generation, mayDispatch) { key, headers, current ->
    client.compactSession(key, buildJsonObject { put("id", requestId); put("requireIdle", true) },
        headers, current, runtimeId)
}

internal suspend fun RustAgentChatBackend.readNativeOpenCodeHistory(id: String): Result<List<ChatMessage>> = runCatching {
    check(provider == ProviderId.OPENCODE)
    val route = currentRoute()
    val key = SessionKey(route.profile, provider, id)
    val headers = sessionCommandHeaders(id)
    check(isCurrentRoute(route)) { "OpenCode 运行环境已切换。" }
    val snapshot = client.resumeSession(key, extraHeaders = headers).getOrThrow()
    check(snapshot.key == key && isCurrentRoute(route)) { "OpenCode 运行环境已切换。" }
    snapshot.projectChatMessages()
}.onFailure { if (it is CancellationException) throw it }

internal suspend fun RustAgentChatBackend.readNativeClaudeHistory(conversationId: String): List<ChatMessage> {
    if (provider != ProviderId.CLAUDE) return emptyList()
    val route = currentRoute()
    val key = SessionKey(profile = route.profile, provider = provider, conversationId = conversationId)
    if (!isCurrentRoute(route)) return emptyList()
    val result = client.resumeSession(key, params = buildJsonObject { put("full", true) },
        extraHeaders = headersForSession(key))
    result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
    val snap = result.getOrNull()?.takeIf { it.key == key && isCurrentRoute(route) } ?: return emptyList()
    return snap.projectChatMessages()
}

internal fun RustAgentChatBackend.dispatchFocusedAgyNativeAction(id: String, action: String, params: JsonElement, onResult: (JsonElement) -> Unit): Boolean {
    val owner = focus?.takeIf { provider == ProviderId.AGY && it.key.conversationId == id } ?: return false
    val isOwner = { isCurrentFocus(owner) && currentConversation.value?.id == id }
    if (!isOwner()) return false
    ProviderCapabilityGuard.unsupportedNativeActionReason(provider, currentCapabilities(), action)?.let {
        store.conversationError.value = it
        return false
    }
    scope.launchNativeSessionAction(client, owner.key, action, params, { headersForSession(owner.key) }, isOwner, isOwner, onResult) {
        store.conversationError.value = it
    }
    return true
}

internal fun RustAgentChatBackend.configureFocusedClaudeNative(ownerToken: Any, conversationId: String?, patch: JsonObject,
    onResult: (Result<JsonElement>) -> Unit) {
    val changed = Result.failure<JsonElement>(IllegalStateException("Claude conversation changed"))
    val owner = (ownerToken as? RustAgentChatBackend.Focus)?.takeIf { claudeInteractionOwner(conversationId) === it }
        ?: return onResult(changed)
    fun current() = claudeInteractionOwner(conversationId) === owner
    scope.launch {
        if (!current()) return@launch onResult(changed)
        val persistAsDefault = com.agclio.data.preferences.ChatDisplayPrefs.quickControlPersistence.value ==
            com.agclio.data.preferences.QuickControlPersistenceMode.PERSIST_DEFAULTS
        val result = client.setConfig(owner.key, patch, headersForSession(owner.key), persistDefault = persistAsDefault)
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        onResult(if (current()) result else changed)
    }
}

/** Settings writes keep their original bridge/profile and displayed runtime. */
suspend fun RustAgentChatBackend.saveScopedProviderDefault(
    runtimeId: String?, configId: String, value: JsonElement, mayDispatch: () -> Boolean,
): Result<Unit> = runCatching {
    val route = currentRoute()
    fun current() = isCurrentRoute(route) && mayDispatch()
    check(current()) { "Provider settings scope changed" }
    client.saveProviderDefault(route.profile, provider, runtimeId, configId, value,
        extraHeaders = extraHeadersProvider(), mayDispatch = ::current).getOrThrow()
    check(current()) { "Provider settings scope changed" }
}.onFailure { if (it is CancellationException) throw it }
