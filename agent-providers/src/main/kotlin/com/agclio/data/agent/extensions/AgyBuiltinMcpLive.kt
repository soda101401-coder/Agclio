package com.agclio.data.agent.extensions

import com.agclio.domain.model.McpServerState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI

/** One real native read, and a targeted reload only if no matching server has
 * published its tools. Never turn an unconfirmed disk write into success. */
internal suspend fun confirmAgyBuiltinMcpTools(
    names: Set<String>, url: String, current: () -> Boolean,
    read: suspend () -> List<McpServerState>, refresh: (suspend (String) -> Unit)?,
): Boolean {
    if (names.isEmpty() || !current()) return false
    fun McpServerState.ready() = name in names && spec?.serverUrl == url && isEnabled &&
        status == "MCP_SERVER_STATUS_READY" && tools.isNotEmpty()
    val first = read()
    if (!current()) return false
    if (first.any { it.ready() }) return true
    if (refresh == null) return false // A just-completed native write already refreshed.
    var refreshed = false
    for (name in names) {
        // A user/admin disabled server is not a transport failure to repair.
        if (first.any { it.name == name && (!it.isEnabled || it.status == "MCP_SERVER_STATUS_DISABLED_BY_ADMIN") }) continue
        if (!current()) return false
        refresh(name)
        refreshed = true
    }
    return refreshed && current() && read().any { it.ready() } && current()
}

/** Cold Hub launch creates this exact canonical device-owned transport.
 * Match the entire shape and device credential, not an arbitrary same-name server. */
internal fun canRotateCanonicalBrowser(actual: JsonObject?, expected: JsonObject): Boolean {
    if (actual == null || actual.keys != setOf("serverUrl", "headers") ||
        expected.keys != actual.keys || actual["headers"] != expected["headers"]) return false
    val headers = actual["headers"] as? JsonObject ?: return false
    if (headers.keys != setOf("X-Device-Id") ||
        (headers["X-Device-Id"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()) return false
    fun endpoint(row: JsonObject): URI? {
        val raw = (row["serverUrl"] as? JsonPrimitive)?.contentOrNull ?: return null
        return runCatching { URI(raw) }.getOrNull()?.takeIf {
            it.scheme == "http" && it.host == "127.0.0.1" && it.port in 1..65535 &&
                it.rawPath == "/web-preview" && it.rawUserInfo == null &&
                it.rawQuery == null && it.rawFragment == null
        }
    }
    val old = endpoint(actual) ?: return false
    val live = endpoint(expected) ?: return false
    return old.port != live.port
}
