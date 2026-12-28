package com.agclio.data.session

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement

/** A historical transfer uses the selected session's runtime, not the currently opened chat. */
suspend fun RustAgentChatBackend.openCodeTransfer(
    id: String,
    action: String,
    params: JsonElement,
    runtimeId: String?,
    generation: String?,
    mayDispatch: () -> Boolean,
): Result<JsonElement> = runCatching {
    check(provider == ProviderId.OPENCODE)
    val route = currentRoute()
    val key = SessionKey(route.profile, provider, id)
    val headers = sessionCommandHeaders(id, start = false) +
        generation?.let { mapOf("x-agclio-opencode-generation" to it) }.orEmpty()
    fun current() = isCurrentRoute(route) && mayDispatch() &&
        (runtimeId == null || sessionRuntimeId(id) == runtimeId)
    check(current()) { "OpenCode 会话归属已变化。" }
    client.nativeAction(key, action, params, headers, mayDispatch = ::current, runtimeId = runtimeId,
        prepareHostTransport = false).getOrThrow().also {
        check(current()) { "OpenCode 会话归属已变化。" }
    }
}.onFailure { if (it is CancellationException) throw it }
