package ai.antigem.data.agent.codex

import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.long
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.session.ProviderId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class CodexSessionMcpServer(
    val name: String,
    val runtimeStatus: String?,
    val toolCount: Int? = null,
)

data class CodexSessionMcpStatus(
    val connected: Int,
    val failed: Int,
    val disabled: Int,
    val unreported: Int,
    val servers: List<CodexSessionMcpServer> = emptyList(),
)

/** A no-wake operation must be backed by the current Rust session projection
 * and its exact native owner, not a Kotlin-created set or a last-used runtime. */
internal suspend fun CodexSessionFacade.existingNativeThreadBinding(threadId: String): RustCodexRuntime.Binding? {
    if (!client.usesRustRuntime() || !isCurrentNativeThreadIntent(threadId)) return null
    val snapshot = rustBackend.observeFocusedSnapshot(threadId).first() ?: return null
    if (snapshot.key.provider != ProviderId.CODEX || snapshot.key.conversationId != threadId) return null
    val owner = snapshot.nativeExt.obj().o("codexOwner")
    val runtimeId = owner.str("runtimeId") ?: return null
    val generation = owner.long("generation") ?: return null
    val binding = RustCodexRuntime.existingBinding(application, runtimeId) ?: return null
    return binding.takeIf {
        it.profile == snapshot.key.profile && it.generation == generation &&
            RustCodexRuntime.isActiveBinding(application, it) && isCurrentNativeThreadIntent(threadId)
    }
}

/** Reads only an existing local thread and generation; never starts a CLI or queries global configuration. */
suspend fun CodexSessionFacade.readSessionMcpStatus(threadId: String): CodexSessionMcpStatus? {
    val binding = existingNativeThreadBinding(threadId) ?: return null
    suspend fun currentThread() = existingNativeThreadBinding(threadId)?.bindingId == binding.bindingId
    return withTimeoutOrNull(10_000L) {
        try {
            val servers = linkedMapOf<String, CodexSessionMcpServer>()
            val seen = mutableSetOf<String>()
            var cursor: String? = null
            do {
                val page = client.readOnBinding(binding, "mcpServerStatus/list", buildJsonObject {
                    put("threadId", threadId)
                    put("detail", "toolsAndAuthOnly")
                    cursor?.let { put("cursor", it) }
                }, timeoutMs = 7_000L).obj() ?: return@withTimeoutOrNull null
                if (!currentThread()) return@withTimeoutOrNull null
                val rows = page.a("data") ?: return@withTimeoutOrNull null
                for (entry in rows) {
                    val row = entry.obj() ?: return@withTimeoutOrNull null
                    val name = row.str("name") ?: return@withTimeoutOrNull null
                    val toolCount = row["tools"].obj()?.size ?: row.a("tools")?.size
                    servers[name] = if (name in servers) {
                        CodexSessionMcpServer(name = name, runtimeStatus = null, toolCount = null)
                    } else {
                        CodexSessionMcpServer(
                            name = name,
                            runtimeStatus = row.str("runtimeStatus"),
                            toolCount = toolCount,
                        )
                    }
                }
                cursor = page.str("nextCursor")?.takeIf { it.isNotBlank() }
                if (cursor != null && (seen.size >= 9 || !seen.add(cursor))) return@withTimeoutOrNull null
            } while (cursor != null)
            summarizeMcpRuntimeServers(servers.values.toList())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
}

internal fun summarizeMcpRuntimeStates(states: Collection<String?>): CodexSessionMcpStatus {
    val connected = states.count { it == "connected" }
    val failed = states.count { it == "failed" }
    val disabled = states.count { it == "disabled" }
    return CodexSessionMcpStatus(connected, failed, disabled, states.size - connected - failed - disabled)
}

internal fun summarizeMcpRuntimeServers(servers: List<CodexSessionMcpServer>): CodexSessionMcpStatus {
    val base = summarizeMcpRuntimeStates(servers.map { it.runtimeStatus })
    return base.copy(servers = servers)
}
