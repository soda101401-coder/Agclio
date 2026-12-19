package ai.antigem.data.agent.codex

import ai.antigem.data.agent.codex.CodexChatBackend.Companion.TAG
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.domain.model.Conversation
import android.util.Log
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Creates the thread of the fresh chat [conv] now (on [worker]); its id, or null after a toast. */
internal suspend fun CodexChatBackend.createThread(
    conv: Conversation,
    binding: RustCodexRuntime.Binding? = null,
    validateOrigin: () -> String? = { null },
    onCreated: (String) -> Unit = {},
): String? {
    val selected = sessionPermissionChoices[conv.id]
    val mode = selected?.mode ?: "inherit"
    val revision = permissionSelectionRevision.get()
    fun permissionError() = validateOrigin() ?: permissionDispatchError(conv.id, mode, selected?.scope, revision)
    val newSessionBinding = binding ?: try {
        client.bindForNewSession(conv.id)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Log.w(TAG, "Codex bindForNewSession failed: ${failure.message}", failure)
        _toasts.tryEmit(conciseCodexError(failure.message, "无法连接 Codex 服务。"))
        return null
    }
    validateExecutionDirectory(conv)?.let {
        _toasts.tryEmit(it)
        return null
    }
    permissionError()?.let {
        _toasts.tryEmit(it)
        return null
    }
    val threadPermParams = resolveRustPermissionParams(mode, forTurn = false).getOrElse { err ->
        Log.w(TAG, "Codex resolveRustPermissionParams failed: ${err.message}", err)
        _toasts.tryEmit("无法解析 Codex 权限参数：${conciseCodexError(err.message)}")
        return null
    }.first
    ensureMemoryMcpAttached(newSessionBinding).onFailure {
        Log.w("CodexChatBackend", "Unable to attach shared memory MCP", it)
    }
    val dotProfile = ai.antigem.data.context.DotSessionProfileRegistry.resolve(conv.id, ai.antigem.domain.model.AgentKind.CODEX)
    val r = startThreadWithPhoneRead(conv, newSessionBinding, buildJsonObject {
        executionDirectory(conv, newSessionBinding?.runtime)?.let { put("cwd", it) }
        _selectedModelId.value.takeIf { it.isNotBlank() }?.let { put("model", it) }
        threadPermParams.forEach { (k, v) -> put(k, v) }
        put("serviceName", "Agclio")
        dotProfile?.systemPrompt?.takeIf { it.isNotBlank() }?.let { put("developerInstructions", it) }
        if (dotProfile?.disableTools == true) {
            put("config", buildJsonObject {
                put("features.shell_tool", false)
                put("web_search", "disabled")
            })
        }
    }) { permissionError() }
    val tid = r.getOrNull().obj().o("thread").str("id")
    if (tid == null) {
        Log.w(TAG, "Codex startThread failed: ${r.exceptionOrNull()?.message}", r.exceptionOrNull())
        _toasts.tryEmit("无法启动 Codex 聊天：${conciseCodexError(r.exceptionOrNull()?.message)}")
        return null
    }
    conversationCatalog.localRows[conv.id] = conv
    client.rememberThreadBinding(tid, newSessionBinding)
    if (dotProfile != null) ai.antigem.data.context.DotSessionProfileRegistry.bind(tid, ai.antigem.domain.model.AgentKind.CODEX)
    onCreated(tid)
    remap(conv.id, tid)
    val started = r.getOrNull().obj()
    rememberCodexSessionControls(tid, started, newSessionBinding)
    recordSessionSettings(tid, started, fromSettings = false, binding = newSessionBinding)
    return tid
}
