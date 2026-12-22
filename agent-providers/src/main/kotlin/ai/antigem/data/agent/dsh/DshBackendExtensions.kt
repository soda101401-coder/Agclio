package ai.antigem.data.agent.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.local.ComponentTasks
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.protocol.dsh.DshAccountNotification
import ai.antigem.protocol.dsh.DshScheduleDelivery
import ai.antigem.protocol.dsh.DshScheduleEntry
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.protocol.dsh.DshMarketIndexSummary
import ai.antigem.protocol.dsh.DshMarketPlugin
import ai.antigem.protocol.dsh.DshMcpProbeResult
import ai.antigem.protocol.dsh.DshPluginBundle
import ai.antigem.protocol.dsh.DshPluginEntry
import ai.antigem.protocol.dsh.DshPluginOperationResult
import ai.antigem.protocol.dsh.DshPluginRegistries
import ai.antigem.protocol.dsh.DshProtocolException
import ai.antigem.protocol.dsh.DshConfigurableProvider
import ai.antigem.protocol.dsh.DshCredentialInfo
import ai.antigem.protocol.dsh.DshDiscoveredModel
import ai.antigem.protocol.dsh.DshExtensionsProtocol
import ai.antigem.protocol.dsh.DshAgentTeamState
import ai.antigem.protocol.dsh.DshConnectorAccount
import ai.antigem.protocol.dsh.DshGoalState
import ai.antigem.protocol.dsh.DshJobOutputFrame
import ai.antigem.protocol.dsh.DshProviderInfo
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.io.IOException
import ai.antigem.data.agent.dsh.DshBackendService.*
import ai.antigem.data.agent.dsh.DshBackendService.Companion.TAG
import ai.antigem.data.agent.dsh.DshBackendService.Companion.MCP_MANAGER_NAMESPACE

// Plugins, marketplace, settings, providers, credentials, MCP servers, slash commands/skills, goals, jobs, connectors, and schedules.

internal suspend fun DshBackendService.listPluginBundlesImpl(): Result<List<DshPluginBundle>> = withRpc { it.listPluginBundles() }

internal suspend fun DshBackendService.listPluginEntriesImpl(): Result<List<DshPluginEntry>> = withRpc { it.listPluginEntries() }

internal suspend fun DshBackendService.setPluginEntryEnabledImpl(entryId: String, enabled: Boolean): Result<DshPluginOperationResult> = withPluginMutation { client ->
    val res = client.setPluginEntryEnabled(entryId, enabled)
    refreshSlashCommandsAndSkills()
    res
}

internal suspend fun DshBackendService.setPluginBundleEnabledImpl(name: String, enabled: Boolean): Result<DshPluginOperationResult> = withPluginMutation { client ->
    val res = client.setPluginBundleEnabled(name, enabled)
    refreshSlashCommandsAndSkills()
    res
}

internal suspend fun DshBackendService.installPluginBundleImpl(
    spec: String,
    enabled: Boolean = true,
    registry: String? = null
): Result<DshPluginOperationResult> = withOwnedPluginDownload { client ->
    val requestId = java.util.UUID.randomUUID().toString()
    _pluginInstallRequestId.value = requestId
    try {
        client.installPluginBundle(spec = spec, enabled = enabled, registry = registry, requestId = requestId)
    } finally {
        _pluginInstallRequestId.compareAndSet(requestId, null)
    }
}

private suspend fun <T> DshBackendService.withOwnedPluginDownload(
    block: suspend (DshRpcClient) -> T
): Result<T> {
    val target = rpc ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
    val origin = currentCacheOrigin()
    val generation = connectionTransitions.generation
    val host = preferences.remoteHostHeader.value
    val account = accountState.value.let { it.phase to it.profile?.id }
    fun sameTarget() = rpc === target && connected.value && connectionTransitions.isCurrent(generation) &&
        currentCacheOrigin() == origin && preferences.remoteHostHeader.value == host &&
        accountState.value.let { (it.phase to it.profile?.id) == account }
    return try {
        ComponentTasks.awaitOwned("dsh:plugin-install", context.getString(R.string.shared_tools_working)) {
            check(sameTarget()) { context.getString(R.string.agclio_dsh_plugins_write_unconfirmed) }
            _pluginDownloadActive.value = true
            try {
                withPluginMutation { client ->
                    check(client === target && sameTarget()) { context.getString(R.string.agclio_dsh_plugins_write_unconfirmed) }
                    val result = block(client)
                    if (sameTarget()) refreshSlashCommandsAndSkills()
                    result
                }
            } finally {
                _pluginDownloadActive.value = false
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
}

internal suspend fun DshBackendService.cancelPluginInstallImpl(): Result<Unit> {
    val requestId = _pluginInstallRequestId.value
        ?: return Result.failure(IllegalStateException(context.getString(R.string.agclio_dsh_plugins_cancel_not_running)))
    return withPluginMutation { client ->
        when (client.cancelPluginInstall(requestId)) {
            "cancelled" -> Unit
            "too-late" -> error(context.getString(R.string.agclio_dsh_plugins_cancel_too_late))
            "not-running" -> error(context.getString(R.string.agclio_dsh_plugins_cancel_not_running))
            else -> error(context.getString(R.string.agclio_dsh_plugins_write_unconfirmed))
        }
    }
}

internal suspend fun DshBackendService.removePluginBundleImpl(name: String): Result<DshPluginOperationResult> = withPluginMutation { client ->
    val res = client.removePluginBundle(name)
    refreshSlashCommandsAndSkills()
    res
}

internal suspend fun DshBackendService.updatePluginBundleImpl(name: String, version: String): Result<DshPluginOperationResult> = withOwnedPluginDownload { client ->
    client.updatePluginBundle(name, version)
}

// The host may have already changed the profile when the response is lost.
private suspend fun <T> DshBackendService.withPluginMutation(
    block: suspend (DshRpcClient) -> T
): Result<T> = withRpc(replaySafe = false) { client ->
    try {
        block(client)
    } catch (failure: Exception) {
        val unconfirmed = when (failure) {
            is DshConnection.HttpStatusException -> failure.statusCode == 408 || failure.statusCode >= 500
            is IOException, is DshProtocolException, is SerializationException -> true
            else -> false
        }
        if (!unconfirmed) throw failure
        throw IllegalStateException(context.getString(R.string.agclio_dsh_plugins_write_unconfirmed), failure)
    }
}

internal suspend fun DshBackendService.pluginRegistriesImpl(): Result<DshPluginRegistries> = withRpc { it.pluginRegistries() }

internal suspend fun DshBackendService.listMarketIndexesImpl(): Result<List<DshMarketIndexSummary>> = withRpc { it.listMarketIndexes() }

internal suspend fun DshBackendService.searchMarketImpl(
    url: String,
    text: String = "",
    offset: Int = 0,
    limit: Int = 50
): Result<List<DshMarketPlugin>> = withRpc { it.searchMarket(url, text, offset, limit) }

internal suspend fun DshBackendService.describeSettingsImpl(): Result<List<DshSettingsNamespace>> = withRpc { it.describeSettings() }

internal suspend fun DshBackendService.mutateSettingsImpl(
    ns: String,
    ops: List<DshSettingsOp>,
    expectedRevision: Int? = null
): Result<DshSettingsNamespace> = withRpc(replaySafe = false) { client ->
    mutateDshSettingsWithReceipt(client, ns, ops, expectedRevision)
}

private suspend fun DshBackendService.mutateDshSettingsWithReceipt(
    client: DshRpcClient,
    ns: String,
    ops: List<DshSettingsOp>,
    expectedRevision: Int?,
): DshSettingsNamespace {
    val result = try {
        client.mutateSettings(ns = ns, ops = ops, expectedRevision = expectedRevision)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (!isRecoverableLocalTransportFailure(failure)) throw failure
        throw IllegalStateException(context.getString(R.string.agclio_dsh_settings_write_unconfirmed), failure)
    }
    val receipt = (result as? JsonObject)?.takeIf { it["value"] is JsonObject }
        ?.let(DshExtensionsProtocol::decodeSettingsNamespace)
        ?.takeIf { it.ns == ns && it.revision != null }
    if (receipt != null) return receipt

    // An older daemon may acknowledge the write without returning its effective settings.
    val readbackMessage = context.getString(R.string.agclio_dsh_settings_readback_unconfirmed)
    val confirmed = try {
        client.describeSettings().firstOrNull { it.ns == ns }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw IllegalStateException(readbackMessage, failure)
    }
    return confirmed ?: error(readbackMessage)
}

internal suspend fun DshBackendService.listProvidersImpl(): Result<List<DshProviderInfo>> = withRpc { it.listProviders() }

internal suspend fun DshBackendService.listConfigurableProvidersImpl(): Result<List<DshConfigurableProvider>> =
    withRpc { it.listConfigurableProviders() }

internal suspend fun DshBackendService.discoverModelsImpl(
    settingsNs: String,
    provider: String? = null,
    baseURL: String? = null,
    api: String? = null,
    apiKey: String? = null
): Result<List<DshDiscoveredModel>> = withRpc { client ->
    client.discoverModels(
        settingsNs = settingsNs,
        provider = provider,
        baseURL = baseURL,
        api = api,
        apiKey = apiKey
    )
}

internal suspend fun DshBackendService.describeCredentialsImpl(refs: List<String>): Result<Map<String, DshCredentialInfo>> =
    withRpc { it.describeCredentials(refs) }

internal suspend fun DshBackendService.setCredentialImpl(ref: String, value: String): Result<Unit> =
    withRpc { it.setProviderKey(apiKey = value, ref = ref) }

internal suspend fun DshBackendService.unsetCredentialImpl(ref: String): Result<Unit> =
    withRpc { it.clearProviderKey(ref = ref) }

internal suspend fun DshBackendService.editGoalImpl(objective: String): Result<DshGoalState?> = withRpc { client ->
    val sid = _currentConversation.value?.id ?: error("没有活跃会话")
    val cur = _goalState.value ?: client.goalGet(sid) ?: error("当前会话没有活跃目标")
    val next = client.goalEdit(sid, cur.id, cur.revision, objective)
    if (next != null) _goalState.value = next
    next
}

internal suspend fun DshBackendService.pauseGoalImpl(): Result<DshGoalState?> = withRpc { client ->
    val sid = _currentConversation.value?.id ?: error("没有活跃会话")
    val cur = _goalState.value ?: client.goalGet(sid) ?: error("当前会话没有活跃目标")
    val next = client.goalPause(sid, cur.id, cur.revision)
    if (next != null) _goalState.value = next
    next
}

internal suspend fun DshBackendService.resumeGoalImpl(): Result<DshGoalState?> = withRpc { client ->
    val sid = _currentConversation.value?.id ?: error("没有活跃会话")
    val cur = _goalState.value ?: client.goalGet(sid) ?: error("当前会话没有活跃目标")
    val next = client.goalResume(sid, cur.id, cur.revision)
    if (next != null) _goalState.value = next
    next
}

internal suspend fun DshBackendService.clearGoalImpl(): Result<Unit> = withRpc { client ->
    val sid = _currentConversation.value?.id ?: error("没有活跃会话")
    val cur = _goalState.value ?: client.goalGet(sid) ?: error("当前会话没有活跃目标")
    client.goalClear(sid, cur.id, cur.revision)
    _goalState.value = null
}

internal suspend fun DshBackendService.setAgentTeamEnabledImpl(enabled: Boolean): Result<Unit> = withRpc { client ->
    val sid = _currentConversation.value?.id ?: error("没有活跃会话")
    client.setAgentTeamEnabled(sid, enabled)
    _agentTeamState.value = (_agentTeamState.value ?: DshAgentTeamState()).copy(enabled = enabled)
}

internal fun DshBackendService.followJobOutputImpl(jobId: String, from: Long? = null): Flow<DshJobOutputFrame>? {
    val c = rpc ?: return null
    return c.followJobOutput(_currentConversation.value?.id, jobId, from)
}

internal suspend fun DshBackendService.killJobImpl(jobId: String): Result<String> = withRpc { client ->
    val sid = _currentConversation.value?.id ?: error("没有活跃会话")
    client.killJob(sid, jobId)
}

internal fun DshBackendService.watchConnectorAccountsImpl(): Flow<List<DshConnectorAccount>>? = rpc?.watchConnectorAccounts()

internal suspend fun DshBackendService.startConnectorOperationImpl(key: String, operation: String): Result<String> =
    withRpc { it.startConnectorOperation(key, operation) }

internal suspend fun DshBackendService.cancelConnectorOperationImpl(key: String, id: String): Result<Unit> =
    withRpc { it.cancelConnectorOperation(key, id) }

internal suspend fun DshBackendService.configuredMcpServersImpl(): Result<Map<String, JsonObject>> = withRpc { client ->
    val ns = client.describeSettings().firstOrNull { it.ns == MCP_MANAGER_NAMESPACE }
    val serversObj = ns?.value?.get("servers") as? JsonObject ?: return@withRpc emptyMap()
    serversObj.entries.mapNotNull { (k, v) ->
        (v as? JsonObject)?.let { k to it }
    }.toMap()
}

internal suspend fun DshBackendService.upsertMcpServerImpl(
    name: String,
    config: JsonObject,
    replaceExisting: Boolean,
): Result<Unit> = withRpc(replaySafe = false) { client ->
    val readFailed = context.getString(R.string.agclio_dsh_mcp_read_failed)
    val before = client.describeSettings().firstOrNull { it.ns == MCP_MANAGER_NAMESPACE } ?: error(readFailed)
    val revision = before.revision ?: error(readFailed)
    val servers = before.value["servers"] as? JsonObject ?: error(readFailed)
    if (replaceExisting) {
        check(servers[name] is JsonObject) { context.getString(R.string.agclio_dsh_mcp_rename_source_missing) }
    } else {
        check(name !in servers) { context.getString(R.string.agclio_dsh_mcp_rename_name_in_use) }
    }
    val after = mutateDshSettingsWithReceipt(
        client, MCP_MANAGER_NAMESPACE, listOf(DshSettingsOp.Set(listOf("servers", name), config)), revision,
    )
    val effective = (after.value["servers"] as? JsonObject)?.get(name) as? JsonObject
    // The raw user layer retains declarations whose effective values may be resolved by DSH.
    val saved = (after.user?.get("servers") as? JsonObject)?.get(name) as? JsonObject ?: effective
    check(effective != null && saved != null && config.all { (key, value) -> saved[key] == value }) {
        context.getString(R.string.agclio_dsh_settings_readback_unconfirmed)
    }
}

internal suspend fun DshBackendService.renameMcpServerImpl(
    previousName: String,
    name: String,
    config: JsonObject,
): Result<Unit> = withRpc(replaySafe = false) { client ->
    val before = client.describeSettings().firstOrNull { it.ns == MCP_MANAGER_NAMESPACE }
        ?: error(context.getString(R.string.agclio_dsh_mcp_read_failed))
    val revision = before.revision ?: error(context.getString(R.string.agclio_dsh_mcp_read_failed))
    val servers = before.value["servers"] as? JsonObject
        ?: error(context.getString(R.string.agclio_dsh_mcp_read_failed))
    val base = before.base ?: error(context.getString(R.string.agclio_dsh_mcp_read_failed))
    check(servers[previousName] is JsonObject) {
        context.getString(R.string.agclio_dsh_mcp_rename_source_missing)
    }
    check(name !in servers) { context.getString(R.string.agclio_dsh_mcp_rename_name_in_use) }
    // Upstream Unset restores a profile's inherited value instead of deleting it.
    check((base["servers"] as? JsonObject)?.containsKey(previousName) != true) {
        context.getString(R.string.agclio_dsh_mcp_rename_inherited)
    }
    val after = mutateDshSettingsWithReceipt(client, MCP_MANAGER_NAMESPACE, listOf(
        DshSettingsOp.Set(listOf("servers", name), config),
        DshSettingsOp.Unset(listOf("servers", previousName)),
    ), revision).value["servers"] as? JsonObject
    check(after != null && after[name] is JsonObject && previousName !in after) {
        context.getString(R.string.agclio_dsh_settings_readback_unconfirmed)
    }
}

internal suspend fun DshBackendService.removeMcpServerImpl(name: String): Result<Unit> = withRpc(replaySafe = false) { client ->
    val readFailed = context.getString(R.string.agclio_dsh_mcp_read_failed)
    val before = client.describeSettings().firstOrNull { it.ns == MCP_MANAGER_NAMESPACE } ?: error(readFailed)
    val servers = before.value["servers"] as? JsonObject ?: error(readFailed)
    if (name !in servers) return@withRpc
    val revision = before.revision ?: error(readFailed)
    val base = before.base ?: error(readFailed)
    // Unset would reset an inherited server's override and could re-enable the base entry.
    check((base["servers"] as? JsonObject)?.containsKey(name) != true) {
        context.getString(R.string.agclio_dsh_mcp_remove_inherited)
    }
    val after = mutateDshSettingsWithReceipt(
        client, MCP_MANAGER_NAMESPACE, listOf(DshSettingsOp.Unset(listOf("servers", name))), revision,
    ).value["servers"] as? JsonObject
    check(after != null && name !in after) {
        context.getString(R.string.agclio_dsh_settings_readback_unconfirmed)
    }
}

internal suspend fun DshBackendService.setMcpServerEnabledImpl(name: String, enabled: Boolean): Result<Unit> =
    withRpc(replaySafe = false) { client ->
        val readFailed = context.getString(R.string.agclio_dsh_mcp_read_failed)
        val before = client.describeSettings().firstOrNull { it.ns == MCP_MANAGER_NAMESPACE } ?: error(readFailed)
        val revision = before.revision ?: error(readFailed)
        val servers = before.value["servers"] as? JsonObject ?: error(readFailed)
        check(servers[name] is JsonObject) {
            context.getString(R.string.agclio_dsh_mcp_rename_source_missing)
        }
        val expected = JsonPrimitive(enabled)
        val after = mutateDshSettingsWithReceipt(
            client, MCP_MANAGER_NAMESPACE, listOf(DshSettingsOp.Set(listOf("servers", name, "enabled"), expected)), revision,
        )
        val saved = (after.value["servers"] as? JsonObject)?.get(name) as? JsonObject
        check(after.revision != null && saved?.get("enabled") == expected) {
            context.getString(R.string.agclio_dsh_settings_readback_unconfirmed)
        }
    }

/**
 * Ensures the built-in local Agclio shared memory MCP (`agclio-memory`) is registered in DSH's
 * `mcp-manager` settings. When [force] is false, only attaches if the global auto-attach toggle
 * is enabled and the server is not already configured.
 */
internal suspend fun DshBackendService.ensureMemoryMcpAttachedImpl(force: Boolean = false): Result<Boolean> {
    if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() || DshLocalRuntime.usesRemoteEndpoint(context)) {
        return if (force) Result.failure(IllegalStateException("远程模式下不可挂载本机共享记忆 MCP"))
        else Result.success(false)
    }
    return withRpc { client ->
        val ns = client.describeSettings().firstOrNull { it.ns == MCP_MANAGER_NAMESPACE }
            ?: throw IllegalStateException("当前 DSH 引擎未启用 mcp-manager 设置命名空间")
        val existingServers = ns.value["servers"] as? JsonObject
        val existing = existingServers?.get(ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME) as? JsonObject
        val existingEnabled = (existing?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: true
        ai.antigem.data.agent.extensions.reconcileLocalMemoryMcp(
            context = context,
            agent = AgentKind.DSH,
            runtimeId = DshLocalRuntime.currentSession()?.runtimeId,
            force = force,
            existingPresent = existing != null,
            existingConfig = existing,
            isExistingEnabled = existingEnabled,
            onMissingEndpoint = if (force) ({ throw IllegalStateException("本地共享记忆 MCP 服务当前不可用") }) else null,
            onRemove = { current ->
                val disabledCfg = JsonObject(current + ("enabled" to JsonPrimitive(false)))
                client.mutateSettings(
                    ns = MCP_MANAGER_NAMESPACE,
                    ops = listOf(
                        DshSettingsOp.Set(
                            listOf("servers", ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME),
                            disabledCfg,
                        )
                    ),
                    expectedRevision = ns.revision,
                )
            },
            onUpsert = { endpoint, _ ->
                val cfg = JsonObject(
                    ai.antigem.data.agent.extensions.memoryMcpConfig(endpoint, AgentKind.DSH) +
                        ("enabled" to JsonPrimitive(true))
                )
                client.mutateSettings(
                    ns = MCP_MANAGER_NAMESPACE,
                    ops = listOf(
                        DshSettingsOp.Set(
                            listOf("servers", ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME),
                            cfg,
                        )
                    ),
                    expectedRevision = ns.revision,
                )
            },
        )
    }
}

/** Synchronizes the local Web Dev Preview MCP in DSH's `mcp-manager` settings. */
internal suspend fun DshBackendService.ensureWebPreviewMcpAttachedImpl(): Result<Boolean> {
    if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() || DshLocalRuntime.usesRemoteEndpoint(context)) {
        return Result.success(false)
    }
    return withRpc { client ->
        val ns = client.describeSettings().firstOrNull { it.ns == MCP_MANAGER_NAMESPACE }
            ?: return@withRpc false
        val existingServers = ns.value["servers"] as? JsonObject
        val existing = existingServers?.get(ai.antigem.data.agent.extensions.WEB_PREVIEW_MCP_NAME) as? JsonObject
        val existingEnabled = (existing?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: true
        ai.antigem.data.agent.extensions.reconcileLocalWebPreviewMcp(
            context = context,
            agent = AgentKind.DSH,
            existingPresent = existing != null,
            existingConfig = existing,
            isExistingEnabled = existingEnabled,
            onRemove = { current ->
                val disabledCfg = JsonObject(current + ("enabled" to JsonPrimitive(false)))
                client.mutateSettings(
                    ns = MCP_MANAGER_NAMESPACE,
                    ops = listOf(
                        DshSettingsOp.Set(
                            listOf("servers", ai.antigem.data.agent.extensions.WEB_PREVIEW_MCP_NAME),
                            disabledCfg,
                        )
                    ),
                    expectedRevision = ns.revision,
                )
            },
            onUpsert = { endpoint, _ ->
                val cfg = JsonObject(
                    ai.antigem.data.agent.extensions.webPreviewMcpConfig(endpoint, AgentKind.DSH) +
                        ("enabled" to JsonPrimitive(true))
                )
                client.mutateSettings(
                    ns = MCP_MANAGER_NAMESPACE,
                    ops = listOf(
                        DshSettingsOp.Set(
                            listOf("servers", ai.antigem.data.agent.extensions.WEB_PREVIEW_MCP_NAME),
                            cfg,
                        )
                    ),
                    expectedRevision = ns.revision,
                )
            },
        )
    }
}

internal suspend fun DshBackendService.probeMcpServerImpl(name: String): Result<DshMcpProbeResult> = withRpc { client ->
    if (name == ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME &&
        !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() &&
        !DshLocalRuntime.usesRemoteEndpoint(context)
    ) {
        runCatching { ensureMemoryMcpAttached(force = false) }
    }
    client.probeMcpServer(name)
}

internal suspend fun DshBackendService.restartMcpServerImpl(name: String): Result<Unit> = withRpc(replaySafe = false) { client ->
    if (name == ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME &&
        !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() &&
        !DshLocalRuntime.usesRemoteEndpoint(context)
    ) {
        runCatching { ensureMemoryMcpAttached(force = false) }
    }
    client.restartMcpServer(name)
}

internal suspend fun DshBackendService.refreshSlashCommandsAndSkillsImpl(sessionId: String? = _currentConversation.value?.sessionId) {
    val client = rpc ?: return
    val effectiveSessionId = sessionId?.takeIf { it.isNotBlank() }
        ?: _conversations.value.firstOrNull()?.sessionId
    val hostCommands = runCatching { client.listCommands(effectiveSessionId) }
        .onFailure { Log.w(TAG, "commands/list failed: ${it.message}") }
        .getOrDefault(emptyList())
    val skills = if (!effectiveSessionId.isNullOrBlank()) {
        runCatching { client.listSkills(effectiveSessionId) }
            .onFailure { Log.w(TAG, "skills/list failed: ${it.message}") }
            .getOrDefault(emptyList())
    } else emptyList()
    _runtimeSkills.value = skills

    val items = ArrayList<SlashCommandItem>(hostCommands.size + skills.size)
    val seen = HashSet<String>()
    for (cmd in hostCommands) {
        if (cmd.name.equals("export", ignoreCase = true)) continue
        val key = cmd.name.lowercase()
        if (!seen.add(key)) continue
        items += SlashCommandItem(
            name = cmd.name,
            command = "/${cmd.name}",
            description = cmd.description,
            type = "command",
            argumentHint = cmd.inputHint.orEmpty()
        )
    }
    if (seen.add("compact")) {
        items += SlashCommandItem(
            name = "compact",
            command = "/compact",
            description = context.getString(ai.antigem.core.resources.R.string.slash_compact_description),
            type = "command"
        )
    }
    for (skill in skills) {
        val key = skill.name.lowercase()
        if (!seen.add(key)) continue
        items += SlashCommandItem(
            name = skill.name,
            command = "/${skill.name}",
            description = skill.description.ifBlank { skill.whenToUse.orEmpty() },
            type = "skill",
            path = skill.path.orEmpty()
        )
    }
    _slashCommands.value = items
}

internal fun DshBackendService.slashCommandUnavailableReasonImpl(commandLine: String): String? {
    val command = commandLine.trim().substringBefore(' ').substringBefore('\n')
    if (!command.equals("/compact", ignoreCase = true)) return null
    if (!_currentConversation.value?.sessionId.isNullOrBlank() && _messages.value.isNotEmpty()) return null
    return context.getString(ai.antigem.core.resources.R.string.slash_compact_empty_history)
}

internal suspend fun DshBackendService.executeSlashCommandImpl(commandLine: String, expectedId: String?): Result<JsonElement> =
    withRpc(replaySafe = !isDshSessionControlCommand(commandLine)) { client ->
    _error.value = null
    slashCommandUnavailableReason(commandLine)?.let { throw IllegalStateException(it) }
    val sid = _currentConversation.value?.sessionId?.takeIf { it.isNotBlank() }
        ?: createAndSelectSession().getOrThrow()
    val conversationId = expectedId ?: _currentConversation.value?.id
    check(conversationId == _currentConversation.value?.id) { "SESSION_CHANGED" }
    if (isDshSessionControlCommand(commandLine)) {
        val target = dshSessionTarget(conversationId)
        check(target != null && target.client === client && target.nativeId == sid) { "SESSION_CHANGED" }
        return@withRpc executeDshSessionControl(target, commandLine)
    }
    val isCompact = commandLine.trim().substringBefore(' ').substringBefore('\n')
        .equals("/compact", ignoreCase = true)
    if (!isCompact) {
        return@withRpc client.executeCommand(sid, commandLine)
    }
    withContext(transcriptWorker) {
        localCompactingSessionId = sid
        refreshRunState(sid)
        updateTelemetry(sid, _messages.value)
    }
    try {
        client.executeCommand(sid, commandLine)
    } finally {
        withContext(NonCancellable + transcriptWorker) {
            if (localCompactingSessionId == sid) {
                localCompactingSessionId = null
                refreshRunState(sid)
                updateTelemetry(sid, _messages.value)
            }
        }
    }
}

internal fun DshBackendService.dismissAccountAlertImpl() {
    _accountAlert.value = null
}

internal fun DshBackendService.dismissAccountNotificationImpl(id: String) {
    dismissedNotificationIds.add(id)
    _accountNotifications.value = _accountNotifications.value.filterNot { it.id == id }
}

internal suspend fun DshBackendService.refreshAccountNotificationsImpl(): Result<List<DshAccountNotification>> = withRpc { client ->
    val list = client.getAccountNotifications().filterNot { it.id in dismissedNotificationIds }
    _accountNotifications.value = list
    list
}.onFailure { Log.w(TAG, "account/getNotifications failed: ${it.message}") }

internal suspend fun DshBackendService.refreshSchedulesImpl(): Result<List<DshScheduleEntry>> = withRpc { client ->
    val list = client.listSchedules()
    _schedules.value = list
    list
}.onFailure { Log.w(TAG, "schedule/catalog failed: ${it.message}") }

internal suspend fun DshBackendService.createScheduleImpl(
    title: String,
    prompt: String,
    timing: JsonObject,
    targetSessionId: String? = null
): Result<DshScheduleEntry?> = withRpc { client ->
    val entry = client.createSchedule(title = title, prompt = prompt, timing = timing, targetSessionId = targetSessionId)
    refreshSchedules()
    entry
}

internal suspend fun DshBackendService.setScheduleActiveImpl(
    id: String,
    active: Boolean,
    expectedUpdatedAt: String? = null
): Result<DshScheduleEntry?> = withRpc { client ->
    val entry = client.setScheduleActive(id = id, active = active, expectedUpdatedAt = expectedUpdatedAt)
    refreshSchedules()
    entry
}

internal suspend fun DshBackendService.deleteScheduleImpl(id: String, expectedUpdatedAt: String? = null): Result<Unit> = withRpc { client ->
    client.deleteSchedule(id = id, expectedUpdatedAt = expectedUpdatedAt)
    refreshSchedules()
}

internal suspend fun DshBackendService.runScheduleNowImpl(id: String): Result<Unit> = withRpc { client ->
    val receipt = client.runScheduleNow(id) as? JsonObject
    refreshSchedules()
    // Native pending and not-found results are returned in a successful RPC envelope.
    check(receipt != null && receipt.str("id") == id && "code" !in receipt) {
        context.getString(R.string.agclio_dsh_schedule_trigger_failed)
    }
}

internal suspend fun DshBackendService.deleteInactiveSchedulesImpl(): Result<Int> = withRpc { client ->
    val count = client.deleteInactiveSchedules()
    refreshSchedules()
    count
}

internal suspend fun DshBackendService.scheduleHistoryImpl(id: String, limit: Int = 15): Result<List<DshScheduleDelivery>> =
    withRpc { it.scheduleHistory(id = id, limit = limit) }
