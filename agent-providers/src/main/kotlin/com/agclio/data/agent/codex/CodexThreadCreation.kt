package com.agclio.data.agent.codex

import com.agclio.data.agent.codex.CodexSessionFacade.Companion.TAG
import com.agclio.data.agent.opencode.o
import com.agclio.data.agent.opencode.obj
import com.agclio.data.agent.opencode.str
import com.agclio.data.local.RustCodexRuntime
import com.agclio.domain.model.Conversation
import android.content.Context
import android.util.Log
import com.agclio.data.agent.extensions.AGCLIO_VIDEO_MCP_NAME
import com.agclio.data.agent.extensions.reconcileLocalVideoMcp
import com.agclio.data.agent.extensions.videoMcpConfig
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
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
    val dotProfile = com.agclio.data.context.DotSessionProfileRegistry.resolve(conv)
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
        ensureNovelMemoryMcpAttached(newSessionBinding).onFailure {
            Log.w("CodexSessionFacade", "Unable to attach novel memory MCP", it)
        }
        ensureVideoMcpAttached(newSessionBinding, cwd).onFailure {
            Log.w("CodexSessionFacade", "Unable to attach video studio MCP", it)
        }
        null
    }
    val r = localTeam.start(conv, newSessionBinding, buildJsonObject {
        if (!pureChat && !conv.isCloud && !conv.readOnly && conv.acpProvider == null &&
            newSessionBinding != null && newSessionBinding.sharedServerUrl == null &&
            com.agclio.data.automation.AndroidAutomation.phoneControlReady()) put("agclioPhone", true)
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
    if (dotProfile != null) com.agclio.data.context.DotSessionProfileRegistry.bind(conv, tid, dotProfile)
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
    val unavailable = application.getString(com.agclio.core.resources.R.string.agent_working_directory_unavailable)
    return runCatching {
        val draftRuntime = if (conversation.id.startsWith("codex-new-")) {
            client.runtimeIdForThread(conversation.id)?.let {
                com.agclio.data.local.RuntimeEnvironments.byId(application, it)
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
    if (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()) return@runCatching false
    val configured = configuredMcpServers(binding).getOrThrow()
    val existing = configured[com.agclio.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME] as? kotlinx.serialization.json.JsonObject
    val runtimeId = binding?.runtime?.id
        ?: com.agclio.data.local.RuntimeEnvironments.current(application).id
    com.agclio.data.agent.extensions.reconcileLocalMemoryMcp(
        context = application,
        agent = com.agclio.domain.model.AgentKind.CODEX,
        runtimeId = runtimeId,
        existingPresent = existing != null,
        existingConfig = existing,
        onRemove = {
            removeMcp(
                com.agclio.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
                expectedTarget = mcpSettingsTarget(),
            ).getOrThrow()
        },
        onUpsert = { endpoint, replacing ->
            addRemoteMcp(
                com.agclio.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME,
                endpoint.url,
                endpoint.headers,
                expectedTarget = mcpSettingsTarget(),
                editing = replacing,
            ).getOrThrow()
        },
    )
}

internal suspend fun CodexSessionFacade.ensureNovelMemoryMcpAttached(binding: RustCodexRuntime.Binding?): Result<Boolean> = runCatching {
    if (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()) return@runCatching false
    val configured = configuredMcpServers(binding).getOrThrow()
    val existing = configured[com.agclio.data.agent.extensions.AGCLIO_NOVEL_MEMORY_MCP_NAME] as? kotlinx.serialization.json.JsonObject
    com.agclio.data.agent.extensions.reconcileLocalNovelMemoryMcp(
        context = application,
        agent = com.agclio.domain.model.AgentKind.CODEX,
        existingPresent = existing != null,
        existingConfig = existing,
        onRemove = {
            removeMcp(
                com.agclio.data.agent.extensions.AGCLIO_NOVEL_MEMORY_MCP_NAME,
                expectedTarget = mcpSettingsTarget(),
            ).getOrThrow()
        },
        onUpsert = { endpoint, replacing ->
            addRemoteMcp(
                com.agclio.data.agent.extensions.AGCLIO_NOVEL_MEMORY_MCP_NAME,
                endpoint.url,
                endpoint.headers,
                expectedTarget = mcpSettingsTarget(),
                editing = replacing,
            ).getOrThrow()
        },
    )
}

internal suspend fun CodexSessionFacade.ensureVideoMcpAttached(
    binding: RustCodexRuntime.Binding?,
    cwd: String? = null,
): Result<Boolean> = if (binding == null) Result.success(false)
else client.ensureVideoMcpAttached(application, binding, cwd)

/** Ordinary chat and a cold Dot WORK session reconcile the same native video MCP. */
internal suspend fun CodexBridgeClient.ensureVideoMcpAttached(
    context: Context,
    binding: RustCodexRuntime.Binding,
    cwd: String?,
): Result<Boolean> = runCatching {
    if (AuthPreferences.isRemoteEndpoint()) return@runCatching false
    val verify = {
        check(RustCodexRuntime.isActiveBinding(context, binding)) { "Codex MCP owner changed" }
    }
    val serverName = AGCLIO_VIDEO_MCP_NAME
    val config = nativeMcpConfig(binding, "mcp/config/read", buildJsonObject {
        cwd?.let { put("cwd", it) }
        put("includeUser", true)
    }, verify).obj()
    val effective = config.o("effective") ?: error("Codex returned no MCP configuration")
    val existing = effective[serverName] as? JsonObject
    val saved = config.o("user")?.get(serverName) as? JsonObject
    // Do not replace a server that this user's config layer does not own.
    if (serverName in effective && saved == null) return@runCatching false
    reconcileLocalVideoMcp(
        context = context,
        agent = AgentKind.CODEX,
        existingPresent = serverName in effective,
        existingConfig = existing,
        onRemove = {
            writeMcpAtBinding(
                this, binding, serverName, JsonNull, expectedExisting = checkNotNull(saved), verify = verify,
            ).getOrThrow()
        },
        onUpsert = { endpoint, replacing ->
            writeMcpAtBinding(
                this, binding, serverName, videoMcpConfig(endpoint, AgentKind.CODEX),
                editing = replacing, requireAbsent = !replacing, expectedExisting = saved, verify = verify,
            ).getOrThrow()
        },
    )
}.onFailure { if (it is CancellationException) throw it }
