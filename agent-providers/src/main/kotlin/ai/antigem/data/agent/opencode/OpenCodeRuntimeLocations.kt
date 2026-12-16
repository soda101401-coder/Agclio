package ai.antigem.data.agent.opencode

import ai.antigem.data.agent.opencode.OpenCodeBridgeClient.McpLocation
import ai.antigem.data.local.RustOpenCodeRuntime
import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A passive observer must not wake a CLI or claim the lifetime of an unused prewarm. */
internal suspend fun OpenCodeBridgeClient.resolveTargetRuntimeId(context: Context, recordedId: String, sessionId: String? = null): String {
    if (RustOpenCodeRuntime.activeConnection(context, recordedId) != null) return recordedId
    val currentId = ai.antigem.data.local.RuntimeEnvironments.current(context).id
    if (recordedId != currentId &&
        ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(recordedId, currentId)) {
        if (sessionId != null) rememberSessionRuntime(sessionId, currentId)
        return currentId
    }
    return recordedId
}

internal suspend fun OpenCodeBridgeClient.activeLocations(): List<McpLocation> =
    if (usesRustRuntime()) RustOpenCodeRuntime.activeChatConnections(nativeContext()).map {
        McpLocation(null, it.host.baseUrl, true, it.runtimeId, it)
    } else listOf(mcpLocation(null))

internal suspend fun OpenCodeBridgeClient.resolveMcpLocation(directory: String?, sessionId: String?,
    existingObservedOnly: Boolean): McpLocation = withContext(Dispatchers.IO) {
    require(directory == null || (directory.startsWith("/") && '\u0000' !in directory))
    val native = usesRustRuntime()
    val context = if (native) nativeContext() else null
    val runtimeId = sessionRuntimeId(sessionId)
    check(!native || sessionId == null || runtimeId != null) {
        "OpenCode 会话所属运行环境尚未确认，请刷新原生会话列表后重试。"
    }
    val targetRuntimeId = if (context != null && runtimeId != null) {
        resolveTargetRuntimeId(context, runtimeId, sessionId)
    } else runtimeId
    val connection = context?.let {
        if (existingObservedOnly) {
            val id = targetRuntimeId ?: ai.antigem.data.local.RuntimeEnvironments.current(it).id
            RustOpenCodeRuntime.activeChatConnections(it).firstOrNull { connection -> connection.runtimeId == id }
        } else if (targetRuntimeId != null) RustOpenCodeRuntime.bindForRuntime(it, targetRuntimeId)
        else RustOpenCodeRuntime.activeConnection(it)
    }
    McpLocation(directory, connection?.host?.baseUrl ?: AuthPreferences.currentBridgeHttpUrl.trimEnd('/'), native,
        connection?.runtimeId ?: runtimeId ?: context?.let { ai.antigem.data.local.RuntimeEnvironments.current(it).id },
        connection)
}

/** Pin the full catalogue query to one authenticated generation, including cold start.
 * A caller may capture the selected runtime before scheduling the read. */
internal suspend fun OpenCodeBridgeClient.catalogLocation(sessionId: String? = null, expectedRuntimeId: String? = null, existingOnly: Boolean = false): McpLocation =
    withContext(Dispatchers.IO) {
        if (!usesRustRuntime()) {
            check(expectedRuntimeId == null) { "OpenCode 连接已切换。" }
            return@withContext mcpLocation(null)
        }
        val context = nativeContext()
        val owner = sessionRuntimeId(sessionId)
        check(sessionId == null || owner != null) { "OpenCode 会话所属运行环境尚未确认。" }
        check(owner == null || expectedRuntimeId == null ||
            ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(owner, expectedRuntimeId)) {
            "OpenCode 会话所属运行环境已变化。"
        }
        val id = when {
            expectedRuntimeId != null -> expectedRuntimeId.also {
                if (sessionId != null && owner != null && owner != it) rememberSessionRuntime(sessionId, it)
            }
            owner != null -> resolveTargetRuntimeId(context, owner, sessionId)
            else -> ai.antigem.data.local.RuntimeEnvironments.current(context).id
        }
        val binding = if (existingOnly) RustOpenCodeRuntime.activeChatConnections(context).firstOrNull { it.runtimeId == id }
            ?: error("OpenCode 服务未启动。") else RustOpenCodeRuntime.bindForRuntime(context, id)
        McpLocation(null, binding.host.baseUrl, true, binding.runtimeId, binding)
    }
