package ai.antigem.data.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

internal fun RustAgentChatBackend.deleteNativeConversation(id: String) {
    ProviderCapabilityGuard.unsupportedReason(
        provider,
        currentCapabilities(),
        ProviderCapabilityGuard.LifecycleOperation.DELETE,
    )?.let { reason ->
        store.conversationError.value = reason
        return
    }
    val route = currentRoute()
    val owner = focus
    val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
    scope.launch {
        if (!isCurrentRoute(route)) return@launch
        client.deleteSession(key, extraHeaders = extraHeadersProvider())
            .onSuccess {
                if (!isCurrentRoute(route)) return@onSuccess
                _conversations.value = _conversations.value.filterNot { it.id == id }
                if (focus === owner && activeKey == key) startNewChat()
            }
            .onFailure { err ->
                if (err is CancellationException) throw err
                if (isCurrentRoute(route) && focus === owner) store.conversationError.value = err.message
            }
    }
}

internal fun RustAgentChatBackend.forkNativeConversation(id: String) {
    ProviderCapabilityGuard.unsupportedReason(
        provider,
        currentCapabilities(),
        ProviderCapabilityGuard.LifecycleOperation.FORK,
    )?.let { reason ->
        store.conversationError.value = reason
        return
    }
    val route = currentRoute()
    val owner = focus
    val originalDraft = draftId
    val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
    scope.launch {
        if (!isCurrentRoute(route)) return@launch
        client.forkSession(key, extraHeaders = extraHeadersProvider())
            .onSuccess { forked ->
                if (!isCurrentRoute(route)) return@onSuccess
                if (focus === owner && draftId == originalDraft &&
                    forked.key.profile == route.profile && forked.key.provider == provider) {
                    val next = selectFocus(forked.key, route)
                    attachStream(next)
                    applySnapshot(forked)
                }
                refreshSessions()
            }
            .onFailure { err ->
                if (err is CancellationException) throw err
                if (isCurrentRoute(route) && focus === owner) store.conversationError.value = err.message
            }
    }
}

internal fun RustAgentChatBackend.renameNativeConversation(id: String, title: String) {
    ProviderCapabilityGuard.unsupportedReason(
        provider,
        currentCapabilities(),
        ProviderCapabilityGuard.LifecycleOperation.RENAME,
    )?.let { reason ->
        store.conversationError.value = reason
        return
    }
    val route = currentRoute()
    val owner = focus
    val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
    scope.launch {
        if (!isCurrentRoute(route)) return@launch
        client.renameSession(key, title = title, extraHeaders = extraHeadersProvider())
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
    ProviderCapabilityGuard.unsupportedReason(
        provider,
        currentCapabilities(),
        ProviderCapabilityGuard.LifecycleOperation.ARCHIVE,
    )?.let { reason ->
        store.conversationError.value = reason
        return
    }
    val route = currentRoute()
    val owner = focus
    val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
    scope.launch {
        if (!isCurrentRoute(route)) return@launch
        client.archiveSession(key, archived = archived, extraHeaders = extraHeadersProvider())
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
        client.compactSession(owner.key, params = params, extraHeaders = extraHeadersProvider())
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

internal fun RustAgentChatBackend.revertNativeConversation(id: String, params: JsonElement = JsonObject(emptyMap())) {
    ProviderCapabilityGuard.unsupportedReason(
        provider,
        currentCapabilities(),
        ProviderCapabilityGuard.LifecycleOperation.REVERT,
    )?.let { reason ->
        store.conversationError.value = reason
        return
    }
    val route = currentRoute()
    val owner = focus
    val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
    scope.launch {
        if (!isCurrentRoute(route)) return@launch
        client.revertSession(key, params = params, extraHeaders = extraHeadersProvider())
            .onFailure { err ->
                if (err is CancellationException) throw err
                if (isCurrentRoute(route) && focus === owner) store.conversationError.value = err.message
            }
    }
}

internal fun RustAgentChatBackend.dispatchNativeConversationAction(id: String, action: String, params: JsonElement = JsonObject(emptyMap())) {
    ProviderCapabilityGuard.unsupportedNativeActionReason(
        provider,
        currentCapabilities(),
        action,
    )?.let { reason ->
        store.conversationError.value = reason
        return
    }
    val route = currentRoute()
    val owner = focus
    val key = SessionKey(profile = route.profile, provider = provider, conversationId = id)
    scope.launch {
        if (!isCurrentRoute(route)) return@launch
        client.nativeAction(key, action = action, params = params, extraHeaders = extraHeadersProvider())
            .onFailure { err ->
                if (err is CancellationException) throw err
                if (isCurrentRoute(route) && focus === owner) store.conversationError.value = err.message
            }
    }
}

