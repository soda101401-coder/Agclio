package ai.antigem.data.agent.codex

import ai.antigem.data.agent.codex.CodexSessionFacade.Companion.TAG
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.domain.model.Conversation
import android.util.Log
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Creates the thread of the fresh chat [conv] now (on [worker]); its id, or null after a toast. */
internal suspend fun CodexSessionFacade.createThread(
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
    val dotProfile = ai.antigem.data.context.DotSessionProfileRegistry.resolve(conv)
    val pureChat = dotProfile?.disableTools == true
    val threadPermParams = resolveRustPermissionParams(if (pureChat) CodexPreferences.MODE_READ_ONLY else mode, forTurn = false).getOrElse { err ->
        Log.w(TAG, "Codex resolveRustPermissionParams failed: ${err.message}", err)
        _toasts.tryEmit("无法解析 Codex 权限参数：${conciseCodexError(err.message)}")
        return null
    }.first
    val cwd = executionDirectory(conv, newSessionBinding?.runtime)
    val dotConfig = if (pureChat) {
        client.dotPureChatConfig(newSessionBinding, cwd).getOrElse { failure ->
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            _toasts.tryEmit(conciseCodexError(failure.message, "无法读取 Codex 会话配置。"))
            return null
        }
    } else {
        ensureMemoryMcpAttached(newSessionBinding).onFailure {
            Log.w("CodexSessionFacade", "Unable to attach shared memory MCP", it)
        }
        ensureWebPreviewMcpAttached(newSessionBinding).onFailure {
            Log.w("CodexSessionFacade", "Unable to attach web preview MCP", it)
        }
        null
    }
    val r = localTeam.start(conv, newSessionBinding, buildJsonObject {
        if (!pureChat && !conv.isCloud && !conv.readOnly && conv.acpProvider == null &&
            newSessionBinding != null && newSessionBinding.sharedServerUrl == null &&
            ai.antigem.data.automation.AndroidAutomation.phoneControlReady()) put("agclioPhone", true)
        cwd?.let { put("cwd", it) }
        _selectedModelId.value.takeIf { it.isNotBlank() }?.let { put("model", it) }
        threadPermParams.forEach { (k, v) -> put(k, v) }
        put("serviceName", "Agclio")
        dotProfile?.systemPrompt?.takeIf { it.isNotBlank() }?.let { put("developerInstructions", it) }
        dotConfig?.let { put("config", it) }
    }, validatePermission = { permissionError() }, allowTeam = !pureChat)
    val tid = r.getOrNull().obj().o("thread").str("id")
    if (tid == null) {
        Log.w(TAG, "Codex startThread failed: ${r.exceptionOrNull()?.message}", r.exceptionOrNull())
        _toasts.tryEmit("无法启动 Codex 聊天：${conciseCodexError(r.exceptionOrNull()?.message)}")
        return null
    }
    client.rememberThreadBinding(tid, newSessionBinding)
    if (dotProfile != null) ai.antigem.data.context.DotSessionProfileRegistry.bind(conv, tid, dotProfile)
    onCreated(tid)
    promotePreparedCodexControls(conv.id, tid)
    val started = r.getOrNull().obj()
    rememberCodexSessionControls(tid, started, newSessionBinding)
    recordSessionSettings(tid, started, fromSettings = false, binding = newSessionBinding)
    return tid
}

internal fun conciseCodexError(raw: String?, fallback: String = "操作失败"): String =
    raw?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.take(180) ?: fallback

internal fun CodexSessionFacade.validateExecutionDirectory(conversation: Conversation): String? {
    if (!canChangeWorkingDirectory()) return null
    val unavailable = application.getString(ai.antigem.core.resources.R.string.agent_working_directory_unavailable)
    return runCatching {
        val draftRuntime = if (conversation.id.startsWith("codex-new-")) {
            client.runtimeIdForThread(conversation.id)?.let {
                ai.antigem.data.local.RuntimeEnvironments.byId(application, it)
            }
        } else null
        val path = executionDirectory(conversation, draftRuntime) ?: return null
        if (draftRuntime == null && !RustCodexRuntime.managesLocal(application)) {
            val directory = java.io.File(path)
            check(directory.isAbsolute && directory.isDirectory && directory.canExecute()) { "$unavailable $path" }
        }
        null
    }.getOrElse { it.message ?: unavailable }
}

internal suspend fun CodexSessionFacade.ensureMemoryMcpAttached(binding: RustCodexRuntime.Binding?): Result<Boolean> = runCatching {
    if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()) return@runCatching false
    val configured = configuredMcpServers(binding).getOrThrow()
    val existing = configured[ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME] as? kotlinx.serialization.json.JsonObject
    val runtimeId = binding?.runtime?.id
        ?: ai.antigem.data.local.RuntimeEnvironments.current(application).id
    ai.antigem.data.agent.extensions.reconcileLocalMemoryMcp(
        context = application,
        agent = ai.antigem.domain.model.AgentKind.CODEX,
        runtimeId = runtimeId,
        existingPresent = existing != null,
        existingConfig = existing,
        onRemove = {
            removeMcp(
                ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
                expectedTarget = mcpSettingsTarget(),
            ).getOrThrow()
        },
        onUpsert = { endpoint, replacing ->
            addRemoteMcp(
                ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
                endpoint.url,
                endpoint.headers,
                expectedTarget = mcpSettingsTarget(),
                editing = replacing,
            ).getOrThrow()
        },
    )
}
