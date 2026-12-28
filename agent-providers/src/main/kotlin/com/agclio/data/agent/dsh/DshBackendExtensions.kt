package com.agclio.data.agent.dsh

import com.agclio.core.resources.R
import com.agclio.data.local.ComponentTasks
import com.agclio.data.local.DshLocalRuntime
import com.agclio.domain.model.AgentKind
import com.agclio.protocol.dsh.DshAccountNotification
import com.agclio.protocol.dsh.DshConfigurableProvider
import com.agclio.protocol.dsh.DshConnectorAccount
import com.agclio.protocol.dsh.DshCredentialInfo
import com.agclio.protocol.dsh.DshDiscoveredModel
import com.agclio.protocol.dsh.DshExtensionsProtocol
import com.agclio.protocol.dsh.DshMarketIndexSummary
import com.agclio.protocol.dsh.DshMarketPlugin
import com.agclio.protocol.dsh.DshMcpProbeResult
import com.agclio.protocol.dsh.DshPluginBundle
import com.agclio.protocol.dsh.DshPluginEntry
import com.agclio.protocol.dsh.DshPluginOperationResult
import com.agclio.protocol.dsh.DshPluginRegistries
import com.agclio.protocol.dsh.DshProtocolException
import com.agclio.protocol.dsh.DshProviderInfo
import com.agclio.protocol.dsh.DshSettingsNamespace
import com.agclio.protocol.dsh.DshSettingsOp
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import com.agclio.data.agent.dsh.DshBackendService.Companion.MCP_MANAGER_NAMESPACE
import com.agclio.data.agent.dsh.DshBackendService.Companion.TAG

// Plugins, marketplace, settings, providers, credentials, MCP servers, slash commands/skills, goals, jobs, and connectors.
// Single-track through Rust DshNativeChat / AgclioSessionClient.nativeAction.

private suspend fun <T> DshBackendService.withExtensions(
    write: Boolean = false,
    block: suspend (DshSettingsCall) -> T,
): Result<T> = withSettingsCall("extensions", write, block = block).recoverCatching { failure ->
    if (failure is CancellationException) throw failure
    val bridge = failure as? com.agclio.data.session.BridgeApiException
    if (write && ((bridge != null && bridge.outcome != "notDispatched") ||
            (bridge == null && (failure is IOException || failure is DshProtocolException || failure is SerializationException)))) {
        throw IllegalStateException(context.getString(R.string.agclio_dsh_plugins_write_unconfirmed), failure)
    }
    throw failure
}

private fun DshBackendService.refreshExtensionCommands() {
    settingsOwner(false)?.refresh()
}

internal suspend fun DshBackendService.listPluginBundlesImpl(): Result<List<DshPluginBundle>> =
    withExtensions { DshExtensionsProtocol.decodePluginBundles(it("plugin_bundles", buildJsonObject {})) }

internal suspend fun DshBackendService.listPluginEntriesImpl(): Result<List<DshPluginEntry>> =
    withExtensions { DshExtensionsProtocol.decodePluginEntries(it("plugin_entries", buildJsonObject {})) }

private suspend fun DshBackendService.mutatePlugin(action: String, args: JsonObject): Result<DshPluginOperationResult> =
    withExtensions(true) { call ->
        val receipt = DshExtensionsProtocol.decodePluginOperationResult(call(action, args))
        if (receipt.applied) refreshExtensionCommands()
        receipt
    }

internal suspend fun DshBackendService.setPluginEntryEnabledImpl(entryId: String, enabled: Boolean) =
    mutatePlugin("plugin_set_enabled", buildJsonObject { put("id", entryId); put("enabled", enabled) })

internal suspend fun DshBackendService.setPluginBundleEnabledImpl(name: String, enabled: Boolean) =
    mutatePlugin("plugin_set_enabled", buildJsonObject { put("name", name); put("enabled", enabled) })

internal suspend fun DshBackendService.removePluginBundleImpl(name: String) =
    mutatePlugin("plugin_remove", buildJsonObject { put("name", name) })

internal suspend fun DshBackendService.installPluginBundleImpl(
    spec: String,
    enabled: Boolean = true,
    registry: String? = null,
): Result<DshPluginOperationResult> = withOwnedPluginDownload { call ->
    val id = java.util.UUID.randomUUID().toString()
    val owner = id to call
    pluginCancelOwner = owner
    _pluginInstallRequestId.value = id
    try {
        DshExtensionsProtocol.decodePluginOperationResult(call("plugin_install", buildJsonObject {
            put("spec", spec.trim())
            put("options", buildJsonObject {
                put("enabled", enabled)
                put("requestId", id)
                registry?.takeIf { it.isNotBlank() }?.let { put("registry", it) }
            })
        }))
    } finally {
        if (pluginCancelOwner === owner) pluginCancelOwner = null
        _pluginInstallRequestId.compareAndSet(id, null)
    }
}

private suspend fun <T> DshBackendService.withOwnedPluginDownload(block: suspend (DshSettingsCall) -> T): Result<T> =
    withExtensions(true) { call ->
        ComponentTasks.awaitOwned("dsh:plugin-install", context.getString(R.string.shared_tools_working)) {
            _pluginDownloadActive.value = true
            try {
                val result = block(call)
                refreshExtensionCommands()
                result
            } finally {
                _pluginDownloadActive.value = false
            }
        }
    }

internal suspend fun DshBackendService.cancelPluginInstallImpl(): Result<Unit> {
    val owner = pluginCancelOwner
        ?: return Result.failure(IllegalStateException(context.getString(R.string.agclio_dsh_plugins_cancel_not_running)))
    return try {
        val status = (owner.second("plugin_cancel_install", buildJsonObject { put("requestId", owner.first) }) as? JsonObject)
            ?.get("status") as? JsonPrimitive
        when (status?.content) {
            "cancelled" -> Unit
            "too-late" -> error(context.getString(R.string.agclio_dsh_plugins_cancel_too_late))
            "not-running" -> error(context.getString(R.string.agclio_dsh_plugins_cancel_not_running))
            else -> error(context.getString(R.string.agclio_dsh_plugins_write_unconfirmed))
        }
        Result.success(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
}

internal suspend fun DshBackendService.updatePluginBundleImpl(name: String, version: String): Result<DshPluginOperationResult> =
    withOwnedPluginDownload {
        DshExtensionsProtocol.decodePluginOperationResult(it("plugin_update", buildJsonObject { put("name", name); put("version", version) }))
    }

internal suspend fun DshBackendService.pluginRegistriesImpl(): Result<DshPluginRegistries> =
    withExtensions { DshExtensionsProtocol.decodePluginRegistries(it("plugin_registries", buildJsonObject {})) }

internal suspend fun DshBackendService.listMarketIndexesImpl(): Result<List<DshMarketIndexSummary>> =
    withExtensions { DshExtensionsProtocol.decodeMarketIndexes(it("plugin_market_indexes", buildJsonObject {})) }

internal suspend fun DshBackendService.searchMarketImpl(
    url: String,
    text: String = "",
    offset: Int = 0,
    limit: Int = 50,
): Result<List<DshMarketPlugin>> = withExtensions {
    DshExtensionsProtocol.decodeMarketSearchResults(it("plugin_market_search", buildJsonObject {
        put("url", url)
        put("query", buildJsonObject {
            if (text.isNotBlank()) put("text", text.trim())
            put("offset", offset)
            put("limit", limit)
        })
    }))
}

internal suspend fun DshBackendService.describeSettingsImpl(): Result<List<DshSettingsNamespace>> =
    withModelSettings { DshExtensionsProtocol.decodeSettingsNamespaces(it("settings_describe", buildJsonObject {})) }

internal suspend fun DshBackendService.mutateSettingsImpl(
    ns: String,
    ops: List<DshSettingsOp>,
    expectedRevision: Int? = null,
): Result<DshSettingsNamespace> {
    // Never deliver DSH provider credentials through an unrelated remote Bridge.
    val owner = settingsOwner(localBridgeOnly = true)
        ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
    return owner.withSettingsOwner("model-settings", localBridgeOnly = true) { call ->
        val receipt = call("settings_mutate", buildJsonObject {
            put("ns", ns)
            put("ops", buildJsonArray { ops.forEach { add(it.toJson()) } })
            expectedRevision?.let { put("expectedRevision", it) }
        })
        DshExtensionsProtocol.decodeSettingsNamespace(receipt)?.takeIf { it.ns == ns && it.revision != null }
            ?: error(context.getString(R.string.agclio_dsh_settings_readback_unconfirmed))
    }
}

private suspend fun <T> DshBackendService.withModelSettings(
    write: Boolean = false,
    block: suspend (DshSettingsCall) -> T,
): Result<T> = withSettingsCall("model-settings", write, localBridgeOnly = true, block = block)

internal suspend fun DshBackendService.listProvidersImpl(): Result<List<DshProviderInfo>> =
    withModelSettings { DshExtensionsProtocol.decodeProviderList(it("list_providers", buildJsonObject {})) }

internal suspend fun DshBackendService.listConfigurableProvidersImpl(): Result<List<DshConfigurableProvider>> =
    withModelSettings { DshExtensionsProtocol.decodeConfigurableProviders(it("list_configurable_providers", buildJsonObject {})) }

internal suspend fun DshBackendService.discoverModelsImpl(
    settingsNs: String,
    provider: String? = null,
    baseURL: String? = null,
    api: String? = null,
    apiKey: String? = null,
): Result<List<DshDiscoveredModel>> = withModelSettings { call ->
    DshExtensionsProtocol.decodeDiscoveredModels(call("discover_provider_models", buildJsonObject {
        put("settingsNs", settingsNs)
        put("request", buildJsonObject {
            provider?.takeIf { it.isNotBlank() }?.let { put("provider", it) }
            baseURL?.takeIf { it.isNotBlank() }?.let { put("baseURL", it) }
            api?.takeIf { it.isNotBlank() }?.let { put("api", it) }
            apiKey?.takeIf { it.isNotBlank() }?.let { put("apiKey", it) }
        })
    }))
}

internal suspend fun DshBackendService.describeCredentialsImpl(refs: List<String>): Result<Map<String, DshCredentialInfo>> =
    if (refs.isEmpty()) Result.success(emptyMap()) else withModelSettings { call ->
        DshExtensionsProtocol.decodeCredentialMap(call("describe_credentials", buildJsonObject {
            put("refs", buildJsonArray { refs.forEach { add(JsonPrimitive(it)) } })
        }))
    }

internal suspend fun DshBackendService.setCredentialImpl(ref: String, value: String): Result<Unit> =
    withModelSettings(write = true) { call ->
        require(value.isNotBlank()) { "API key must not be blank" }
        call("set_api_key", buildJsonObject { put("ref", ref); put("apiKey", value.trim()) })
        Unit
    }

internal suspend fun DshBackendService.unsetCredentialImpl(ref: String): Result<Unit> =
    withModelSettings(write = true) { call ->
        call("clear_api_key", buildJsonObject { put("ref", ref) })
        Unit
    }


internal fun DshBackendService.watchConnectorAccountsImpl(): Flow<List<DshConnectorAccount>>? =
    settingsOwner(false)?.connectorAccounts()

internal suspend fun DshBackendService.startConnectorOperationImpl(key: String, operation: String): Result<String> =
    withExtensions(true) {
        val response = it("connector_start", buildJsonObject { put("key", key); put("operation", operation) })
        (response as? JsonPrimitive)?.content
            ?: (response as? JsonObject)?.get("id")?.let { id -> (id as? JsonPrimitive)?.content }
            ?: error("DSH connector did not confirm an operation ID")
    }

internal suspend fun DshBackendService.cancelConnectorOperationImpl(key: String, id: String): Result<Unit> =
    withExtensions(true) { it("connector_cancel", buildJsonObject { put("key", key); put("id", id) }); Unit }

internal suspend fun DshBackendService.configuredMcpServersImpl(): Result<Map<String, JsonObject>> =
    settingsOwner(false)?.withSettingsOwner("extensions", false) { call ->
        val servers = call("mcp_configured", buildJsonObject {}) as? JsonObject
            ?: error(context.getString(R.string.agclio_dsh_mcp_read_failed))
        servers.mapNotNull { (name, value) -> (value as? JsonObject)?.let { name to it } }.toMap()
    } ?: Result.failure(IllegalStateException("DSH 尚未连接"))

internal suspend fun DshBackendService.upsertMcpServerImpl(
    name: String,
    config: JsonObject,
    replaceExisting: Boolean,
): Result<Unit> = settingsOwner(false)?.withSettingsOwner("extensions", false) { call ->
    val receipt = call("mcp_upsert", buildJsonObject {
        put("name", name)
        put("config", config)
        put("replaceExisting", replaceExisting)
    }) as? JsonObject
    check((receipt?.get("confirmed") as? JsonPrimitive)?.booleanOrNull == true) {
        context.getString(R.string.agclio_dsh_settings_readback_unconfirmed)
    }
} ?: Result.failure(IllegalStateException("DSH 尚未连接"))

internal suspend fun DshBackendService.renameMcpServerImpl(
    previousName: String,
    name: String,
    config: JsonObject,
): Result<Unit> = settingsOwner(false)?.withSettingsOwner("extensions", false) { call ->
    val receipt = call("mcp_rename", buildJsonObject {
        put("previousName", previousName)
        put("name", name)
        put("config", config)
    }) as? JsonObject
    check((receipt?.get("confirmed") as? JsonPrimitive)?.booleanOrNull == true) {
        context.getString(R.string.agclio_dsh_settings_readback_unconfirmed)
    }
} ?: Result.failure(IllegalStateException("DSH 尚未连接"))

internal suspend fun DshBackendService.removeMcpServerImpl(name: String): Result<Unit> =
    settingsOwner(false)?.withSettingsOwner("extensions", false) { call ->
        val receipt = call("mcp_remove", buildJsonObject { put("name", name) }) as? JsonObject
        check((receipt?.get("confirmed") as? JsonPrimitive)?.booleanOrNull == true) {
            context.getString(R.string.agclio_dsh_settings_readback_unconfirmed)
        }
    } ?: Result.failure(IllegalStateException("DSH 尚未连接"))

internal suspend fun DshBackendService.setMcpServerEnabledImpl(name: String, enabled: Boolean): Result<Unit> =
    settingsOwner(false)?.withSettingsOwner("extensions", false) { call ->
        val receipt = call("mcp_enabled", buildJsonObject { put("name", name); put("enabled", enabled) }) as? JsonObject
        check((receipt?.get("confirmed") as? JsonPrimitive)?.booleanOrNull == true) {
            context.getString(R.string.agclio_dsh_settings_readback_unconfirmed)
        }
    } ?: Result.failure(IllegalStateException("DSH 尚未连接"))

/**
 * Ensures the built-in local Agclio shared memory MCP (`agclio-memory`) is registered in DSH's
 * `mcp-manager` settings. When [force] is false, only attaches if the global auto-attach toggle
 * is enabled and the server is not already configured.
 */
internal suspend fun DshBackendService.ensureMemoryMcpAttachedImpl(force: Boolean = false): Result<Boolean> {
    if (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() || DshLocalRuntime.usesRemoteEndpoint(context)) {
        return if (force) Result.failure(IllegalStateException("远程模式下不可挂载本机共享记忆 MCP"))
        else Result.success(false)
    }
    val owner = settingsOwner(false) ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
    return owner.withSettingsOwner("extensions", false) { call ->
        val ns = DshExtensionsProtocol.decodeSettingsNamespaces(call("settings_describe", buildJsonObject {}))
            .firstOrNull { it.ns == MCP_MANAGER_NAMESPACE } ?: error("DSH MCP settings unavailable")
        val name = com.agclio.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME
        val existing = (ns.value["servers"] as? JsonObject)?.get(name) as? JsonObject
        suspend fun update(config: JsonObject) {
            val receipt = call("mcp_upsert", buildJsonObject {
                put("name", name)
                put("config", config)
                put("replaceExisting", existing != null)
                put("expectedRevision", checkNotNull(ns.revision))
            }) as? JsonObject
            check((receipt?.get("confirmed") as? JsonPrimitive)?.booleanOrNull == true) { "DSH MCP settings readback unconfirmed" }
        }
        com.agclio.data.agent.extensions.reconcileLocalMemoryMcp(
            context = context,
            agent = AgentKind.DSH,
            runtimeId = DshLocalRuntime.currentSession()?.runtimeId,
            force = force,
            onMissingEndpoint = if (force) ({ throw IllegalStateException("本地共享记忆 MCP 服务当前不可用") }) else null,
            existingPresent = existing != null,
            existingConfig = existing,
            isExistingEnabled = (existing?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: true,
            onRemove = { current -> update(JsonObject(current + ("enabled" to JsonPrimitive(false)))) },
            onUpsert = { endpoint, _ ->
                update(JsonObject(com.agclio.data.agent.extensions.memoryMcpConfig(endpoint, AgentKind.DSH) + ("enabled" to JsonPrimitive(true))))
            },
        )
    }
}

/** Synchronizes the local Web Dev Preview MCP in DSH's `mcp-manager` settings. */
internal suspend fun DshBackendService.ensureWebPreviewMcpAttachedImpl(): Result<Boolean> {
    if (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() || DshLocalRuntime.usesRemoteEndpoint(context)) {
        return Result.success(false)
    }
    val owner = settingsOwner(false) ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
    return owner.withSettingsOwner("extensions", false) { call ->
        val ns = DshExtensionsProtocol.decodeSettingsNamespaces(call("settings_describe", buildJsonObject {}))
            .firstOrNull { it.ns == MCP_MANAGER_NAMESPACE } ?: error("DSH MCP settings unavailable")
        val name = com.agclio.data.agent.extensions.WEB_PREVIEW_MCP_NAME
        val existing = (ns.value["servers"] as? JsonObject)?.get(name) as? JsonObject
        suspend fun update(config: JsonObject) {
            val receipt = call("mcp_upsert", buildJsonObject {
                put("name", name)
                put("config", config)
                put("replaceExisting", existing != null)
                put("expectedRevision", checkNotNull(ns.revision))
            }) as? JsonObject
            check((receipt?.get("confirmed") as? JsonPrimitive)?.booleanOrNull == true) { "DSH MCP settings readback unconfirmed" }
        }
        com.agclio.data.agent.extensions.reconcileLocalWebPreviewMcp(
            context = context,
            agent = AgentKind.DSH,
            existingPresent = existing != null,
            existingConfig = existing,
            isExistingEnabled = (existing?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: true,
            onRemove = { current -> update(JsonObject(current + ("enabled" to JsonPrimitive(false)))) },
            onUpsert = { endpoint, _ ->
                update(JsonObject(com.agclio.data.agent.extensions.webPreviewMcpConfig(endpoint, AgentKind.DSH) + ("enabled" to JsonPrimitive(true))))
            },
        )
    }
}

/** Synchronizes the built-in local novel memory MCP (`agclio-novel-memory`) in DSH's `mcp-manager` settings. */
internal suspend fun DshBackendService.ensureNovelMemoryMcpAttachedImpl(): Result<Boolean> {
    if (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() || DshLocalRuntime.usesRemoteEndpoint(context)) {
        return Result.success(false)
    }
    val owner = settingsOwner(false) ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
    return owner.withSettingsOwner("extensions", false) { call ->
        val ns = DshExtensionsProtocol.decodeSettingsNamespaces(call("settings_describe", buildJsonObject {}))
            .firstOrNull { it.ns == MCP_MANAGER_NAMESPACE } ?: error("DSH MCP settings unavailable")
        val name = com.agclio.data.agent.extensions.AGCLIO_NOVEL_MEMORY_MCP_NAME
        val existing = (ns.value["servers"] as? JsonObject)?.get(name) as? JsonObject
        suspend fun update(config: JsonObject) {
            val receipt = call("mcp_upsert", buildJsonObject {
                put("name", name)
                put("config", config)
                put("replaceExisting", existing != null)
                put("expectedRevision", checkNotNull(ns.revision))
            }) as? JsonObject
            check((receipt?.get("confirmed") as? JsonPrimitive)?.booleanOrNull == true) { "DSH MCP settings readback unconfirmed" }
        }
        com.agclio.data.agent.extensions.reconcileLocalNovelMemoryMcp(
            context = context,
            agent = AgentKind.DSH,
            existingPresent = existing != null,
            existingConfig = existing,
            isExistingEnabled = (existing?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: true,
            onRemove = { current -> update(JsonObject(current + ("enabled" to JsonPrimitive(false)))) },
            onUpsert = { endpoint, _ ->
                update(JsonObject(com.agclio.data.agent.extensions.novelMemoryMcpConfig(endpoint, AgentKind.DSH) + ("enabled" to JsonPrimitive(true))))
            },
        )
    }
}

/** Synchronizes the built-in local video studio MCP (`agclio-video`) in DSH's `mcp-manager` settings. */
internal suspend fun DshBackendService.ensureVideoMcpAttachedImpl(): Result<Boolean> {
    if (com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() || DshLocalRuntime.usesRemoteEndpoint(context)) {
        return Result.success(false)
    }
    val owner = settingsOwner(false) ?: return Result.failure(IllegalStateException("DSH 尚未连接"))
    return owner.withSettingsOwner("extensions", false) { call ->
        val ns = DshExtensionsProtocol.decodeSettingsNamespaces(call("settings_describe", buildJsonObject {}))
            .firstOrNull { it.ns == MCP_MANAGER_NAMESPACE } ?: error("DSH MCP settings unavailable")
        val name = com.agclio.data.agent.extensions.AGCLIO_VIDEO_MCP_NAME
        val existing = (ns.value["servers"] as? JsonObject)?.get(name) as? JsonObject
        suspend fun update(config: JsonObject) {
            val receipt = call("mcp_upsert", buildJsonObject {
                put("name", name)
                put("config", config)
                put("replaceExisting", existing != null)
                put("expectedRevision", checkNotNull(ns.revision))
            }) as? JsonObject
            check((receipt?.get("confirmed") as? JsonPrimitive)?.booleanOrNull == true) { "DSH MCP settings readback unconfirmed" }
        }
        com.agclio.data.agent.extensions.reconcileLocalVideoMcp(
            context = context,
            agent = AgentKind.DSH,
            existingPresent = existing != null,
            existingConfig = existing,
            isExistingEnabled = (existing?.get("enabled") as? JsonPrimitive)?.booleanOrNull ?: true,
            onRemove = { current -> update(JsonObject(current + ("enabled" to JsonPrimitive(false)))) },
            onUpsert = { endpoint, _ ->
                update(JsonObject(com.agclio.data.agent.extensions.videoMcpConfig(endpoint, AgentKind.DSH) + ("enabled" to JsonPrimitive(true))))
            },
        )
    }
}

internal suspend fun DshBackendService.probeMcpServerImpl(name: String): Result<DshMcpProbeResult> =
    settingsOwner(false)?.withSettingsOwner("extensions", false) { call ->
        if (name == com.agclio.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME &&
            !com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() &&
            !DshLocalRuntime.usesRemoteEndpoint(context)
        ) {
            ensureMemoryMcpAttached(false).onFailure { if (it is CancellationException) throw it }
        }
        DshExtensionsProtocol.decodeMcpProbeResult(call("mcp_probe", buildJsonObject { put("name", name) }))
    } ?: Result.failure(IllegalStateException("DSH 尚未连接"))

internal suspend fun DshBackendService.restartMcpServerImpl(name: String): Result<Unit> =
    settingsOwner(false)?.withSettingsOwner("extensions", false) { call ->
        if (name == com.agclio.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME &&
            !com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() &&
            !DshLocalRuntime.usesRemoteEndpoint(context)
        ) {
            ensureMemoryMcpAttached(false).onFailure { if (it is CancellationException) throw it }
        }
        call("mcp_restart", buildJsonObject { put("name", name) })
        Unit
    } ?: Result.failure(IllegalStateException("DSH 尚未连接"))

internal fun DshBackendService.dismissAccountAlertImpl() {
    _accountAlert.value = null
}

internal fun DshBackendService.dismissAccountNotificationImpl(id: String) {
    dismissedNotificationIds.add(id)
    _accountNotifications.value = _accountNotifications.value.filterNot { it.id == id }
}

internal suspend fun DshBackendService.refreshAccountNotificationsImpl(): Result<List<DshAccountNotification>> =
    (settingsOwner(false)?.withSettingsOwner("extensions", false) { call ->
        val list = DshExtensionsProtocol.decodeAccountNotifications(call("account_notifications", buildJsonObject {}))
            .filterNot { it.id in dismissedNotificationIds }
        _accountNotifications.value = list
        list
    } ?: Result.failure(IllegalStateException("DSH 尚未连接")))
        .onFailure { Log.w(TAG, "account/getNotifications failed: ${it.message}") }
