package ai.antigem.data.agent.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.local.ComponentTasks
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.protocol.dsh.DshAccountNotification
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
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import ai.antigem.data.agent.dsh.DshBackendService.*
import ai.antigem.data.agent.dsh.DshBackendService.Companion.TAG
import ai.antigem.data.agent.dsh.DshBackendService.Companion.MCP_MANAGER_NAMESPACE

// Plugins, marketplace, settings, providers, credentials, MCP servers, slash commands/skills, goals, jobs, connectors, and schedules.

private fun extensionWire(action:String,args:JsonObject):Pair<String,JsonObject> = (when(action){
    "plugin_bundles"->"pluginManager/listBundles";"plugin_entries"->"pluginManager/listPlugins"
    "plugin_set_enabled"->if(args.containsKey("id"))"pluginManager/setPluginEnabled" else "pluginManager/setBundleEnabled"
    "plugin_install"->"pluginManager/installBundle";"plugin_cancel_install"->"pluginManager/cancelInstall"
    "plugin_remove"->"pluginManager/removeBundle";"plugin_update"->"pluginManager/updateBundle"
    "plugin_registries"->"pluginManager/registries";"plugin_market_indexes"->"pluginMarket/listIndexes";"plugin_market_search"->"pluginMarket/search"
    "connector_start"->"connectorAccounts/start";"connector_cancel"->"connectorAccounts/cancel"
    else->error("Unknown DSH extension operation")
}) to args
private suspend fun <T>DshBackendService.withExtensions(write:Boolean=false,block:suspend(DshSettingsCall)->T):Result<T> =
    withSettingsCall("extensions",write,::extensionWire,block=block).recoverCatching{failure->
        if(failure is CancellationException)throw failure
        val bridge=failure as? ai.antigem.data.session.BridgeApiException
        if(write&&((bridge!=null&&bridge.outcome!="notDispatched")||(bridge==null&&(failure is IOException||failure is DshProtocolException||failure is SerializationException))))throw IllegalStateException(context.getString(R.string.agclio_dsh_plugins_write_unconfirmed),failure)
        throw failure
    }
private suspend fun DshBackendService.refreshExtensionCommands(){
    val native=settingsOwner(false)
    if(native!=null)native.refresh()else refreshSlashCommandsAndSkills()
}
internal suspend fun DshBackendService.listPluginBundlesImpl():Result<List<DshPluginBundle>> = withExtensions {DshExtensionsProtocol.decodePluginBundles(it("plugin_bundles",buildJsonObject{}))}
internal suspend fun DshBackendService.listPluginEntriesImpl():Result<List<DshPluginEntry>> = withExtensions {DshExtensionsProtocol.decodePluginEntries(it("plugin_entries",buildJsonObject{}))}
private suspend fun DshBackendService.mutatePlugin(action:String,args:JsonObject):Result<DshPluginOperationResult> = withExtensions(true){call->
    val receipt=DshExtensionsProtocol.decodePluginOperationResult(call(action,args));if(receipt.applied)refreshExtensionCommands();receipt
}
internal suspend fun DshBackendService.setPluginEntryEnabledImpl(entryId:String,enabled:Boolean)=mutatePlugin("plugin_set_enabled",buildJsonObject{put("id",entryId);put("enabled",enabled)})
internal suspend fun DshBackendService.setPluginBundleEnabledImpl(name:String,enabled:Boolean)=mutatePlugin("plugin_set_enabled",buildJsonObject{put("name",name);put("enabled",enabled)})
internal suspend fun DshBackendService.removePluginBundleImpl(name:String)=mutatePlugin("plugin_remove",buildJsonObject{put("name",name)})
internal suspend fun DshBackendService.installPluginBundleImpl(spec:String,enabled:Boolean=true,registry:String?=null):Result<DshPluginOperationResult> = withOwnedPluginDownload {call->
    val id=java.util.UUID.randomUUID().toString();val owner=id to call
    pluginCancelOwner=owner;_pluginInstallRequestId.value=id
    try{DshExtensionsProtocol.decodePluginOperationResult(call("plugin_install",buildJsonObject{put("spec",spec.trim());put("options",buildJsonObject{put("enabled",enabled);put("requestId",id);registry?.takeIf{it.isNotBlank()}?.let{put("registry",it)}})}))}
    finally{if(pluginCancelOwner===owner)pluginCancelOwner=null;_pluginInstallRequestId.compareAndSet(id,null)}
}
private suspend fun <T>DshBackendService.withOwnedPluginDownload(block:suspend(DshSettingsCall)->T):Result<T> = withExtensions(true){call->
    ComponentTasks.awaitOwned("dsh:plugin-install",context.getString(R.string.shared_tools_working)){
        _pluginDownloadActive.value=true
        try{val result=block(call);refreshExtensionCommands();result}finally{_pluginDownloadActive.value=false}
    }
}
internal suspend fun DshBackendService.cancelPluginInstallImpl():Result<Unit>{
    val owner=pluginCancelOwner?:return Result.failure(IllegalStateException(context.getString(R.string.agclio_dsh_plugins_cancel_not_running)))
    return try{
        val status=(owner.second("plugin_cancel_install",buildJsonObject{put("requestId",owner.first)}) as? JsonObject)?.get("status") as? JsonPrimitive
        when(status?.content){"cancelled"->Unit;"too-late"->error(context.getString(R.string.agclio_dsh_plugins_cancel_too_late));"not-running"->error(context.getString(R.string.agclio_dsh_plugins_cancel_not_running));else->error(context.getString(R.string.agclio_dsh_plugins_write_unconfirmed))};Result.success(Unit)
    }catch(cancelled:CancellationException){throw cancelled}catch(failure:Exception){Result.failure(failure)}
}
internal suspend fun DshBackendService.updatePluginBundleImpl(name:String,version:String):Result<DshPluginOperationResult> = withOwnedPluginDownload { DshExtensionsProtocol.decodePluginOperationResult(it("plugin_update",buildJsonObject{put("name",name);put("version",version)})) }
internal suspend fun DshBackendService.pluginRegistriesImpl():Result<DshPluginRegistries> = withExtensions {DshExtensionsProtocol.decodePluginRegistries(it("plugin_registries",buildJsonObject{}))}
internal suspend fun DshBackendService.listMarketIndexesImpl():Result<List<DshMarketIndexSummary>> = withExtensions {DshExtensionsProtocol.decodeMarketIndexes(it("plugin_market_indexes",buildJsonObject{}))}
internal suspend fun DshBackendService.searchMarketImpl(url:String,text:String="",offset:Int=0,limit:Int=50):Result<List<DshMarketPlugin>> = withExtensions {DshExtensionsProtocol.decodeMarketSearchResults(it("plugin_market_search",buildJsonObject{put("url",url);put("query",buildJsonObject{if(text.isNotBlank())put("text",text.trim());put("offset",offset);put("limit",limit)})}))}

internal suspend fun DshBackendService.describeSettingsImpl(): Result<List<DshSettingsNamespace>> =
    withModelSettings { DshExtensionsProtocol.decodeSettingsNamespaces(it("settings_describe", buildJsonObject {})) }

internal suspend fun DshBackendService.mutateSettingsImpl(
    ns: String,
    ops: List<DshSettingsOp>,
    expectedRevision: Int? = null
): Result<DshSettingsNamespace> {
    // Never deliver DSH provider credentials through an unrelated remote Bridge.
    val owner = settingsOwner(localBridgeOnly = true)
        ?: return withRpc(replaySafe = false) { mutateDshSettingsWithReceipt(it, ns, ops, expectedRevision) }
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

private suspend fun <T> DshBackendService.withModelSettings(
    write: Boolean = false,
    block: suspend (DshSettingsCall) -> T,
): Result<T> = withSettingsCall("model-settings", write, ::legacyModelSettingsWire, localBridgeOnly = true, block = block)

private fun legacyModelSettingsWire(action: String, params: JsonObject): Pair<String, JsonObject> = when (action) {
    "settings_describe" -> "settings/describe" to params
    "list_providers" -> "llm/listProviders" to params
    "list_configurable_providers" -> "llm/listConfigurableProviders" to params
    "discover_provider_models" -> "llm/discoverModels" to params
    "describe_credentials" -> "credentials/describe" to params
    "set_api_key" -> "credentials/set" to buildJsonObject {
        put("ref", params.getValue("ref"))
        put("value", params.getValue("apiKey"))
    }
    "clear_api_key" -> "credentials/unset" to params
    else -> error("Unknown DSH model settings request")
}

internal suspend fun DshBackendService.listProvidersImpl(): Result<List<DshProviderInfo>> =
    withModelSettings { DshExtensionsProtocol.decodeProviderList(it("list_providers", buildJsonObject {})) }

internal suspend fun DshBackendService.listConfigurableProvidersImpl(): Result<List<DshConfigurableProvider>> =
    withModelSettings { DshExtensionsProtocol.decodeConfigurableProviders(it("list_configurable_providers", buildJsonObject {})) }

internal suspend fun DshBackendService.discoverModelsImpl(
    settingsNs: String,
    provider: String? = null,
    baseURL: String? = null,
    api: String? = null,
    apiKey: String? = null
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

internal fun DshBackendService.watchConnectorAccountsImpl(): Flow<List<DshConnectorAccount>>? = settingsOwner(false)?.connectorAccounts() ?: rpc?.watchConnectorAccounts()

internal suspend fun DshBackendService.startConnectorOperationImpl(key: String, operation: String): Result<String> =
    withExtensions(true){val response=it("connector_start",buildJsonObject{put("key",key);put("operation",operation)});(response as? JsonPrimitive)?.content?:(response as? JsonObject)?.get("id")?.let{(it as? JsonPrimitive)?.content}?:error("DSH connector did not confirm an operation ID")}

internal suspend fun DshBackendService.cancelConnectorOperationImpl(key: String, id: String): Result<Unit> =
    withExtensions(true){it("connector_cancel",buildJsonObject{put("key",key);put("id",id)});Unit}

internal suspend fun DshBackendService.configuredMcpServersImpl(): Result<Map<String, JsonObject>> = settingsOwner(false)?.withSettingsOwner("extensions",false){call->
    val servers=call("mcp_configured",buildJsonObject{}) as? JsonObject?:error(context.getString(R.string.agclio_dsh_mcp_read_failed))
    servers.mapNotNull{(name,value)->(value as? JsonObject)?.let{name to it}}.toMap()
} ?: withRpc { client ->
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
): Result<Unit> = settingsOwner(false)?.withSettingsOwner("extensions",false){call->
        val receipt=call("mcp_upsert",buildJsonObject{put("name",name);put("config",config);put("replaceExisting",replaceExisting)}) as? JsonObject
        check((receipt?.get("confirmed") as? JsonPrimitive)?.booleanOrNull==true){context.getString(R.string.agclio_dsh_settings_readback_unconfirmed)}
    } ?: withRpc(replaySafe = false) { client ->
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
): Result<Unit> = settingsOwner(false)?.withSettingsOwner("extensions",false){call->
        val receipt=call("mcp_rename",buildJsonObject{put("previousName",previousName);put("name",name);put("config",config)}) as? JsonObject
        check((receipt?.get("confirmed") as? JsonPrimitive)?.booleanOrNull==true){context.getString(R.string.agclio_dsh_settings_readback_unconfirmed)}
    } ?: withRpc(replaySafe = false) { client ->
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

internal suspend fun DshBackendService.removeMcpServerImpl(name: String): Result<Unit> = settingsOwner(false)?.withSettingsOwner("extensions",false){call->
        val receipt=call("mcp_remove",buildJsonObject{put("name",name)}) as? JsonObject
        check((receipt?.get("confirmed") as? JsonPrimitive)?.booleanOrNull==true){context.getString(R.string.agclio_dsh_settings_readback_unconfirmed)}
    } ?: withRpc(replaySafe = false) { client ->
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
    settingsOwner(false)?.withSettingsOwner("extensions",false){call->
        val receipt=call("mcp_enabled",buildJsonObject{put("name",name);put("enabled",enabled)}) as? JsonObject
        check((receipt?.get("confirmed") as? JsonPrimitive)?.booleanOrNull==true){context.getString(R.string.agclio_dsh_settings_readback_unconfirmed)}
    } ?: withRpc(replaySafe = false) { client ->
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
    settingsOwner(false)?.let{owner->return owner.withSettingsOwner("extensions",false){call->
        val ns=DshExtensionsProtocol.decodeSettingsNamespaces(call("settings_describe",buildJsonObject{})).firstOrNull{it.ns==MCP_MANAGER_NAMESPACE}?:error("DSH MCP settings unavailable")
        val name=ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME;val existing=(ns.value["servers"] as? JsonObject)?.get(name) as? JsonObject
        suspend fun update(config:JsonObject){val receipt=call("mcp_upsert",buildJsonObject{put("name",name);put("config",config);put("replaceExisting",existing!=null);put("expectedRevision",checkNotNull(ns.revision))}) as? JsonObject;check((receipt?.get("confirmed") as? JsonPrimitive)?.booleanOrNull==true){"DSH MCP settings readback unconfirmed"}}
        ai.antigem.data.agent.extensions.reconcileLocalMemoryMcp(context=context,agent=AgentKind.DSH,runtimeId = DshLocalRuntime.currentSession()?.runtimeId,force=force,onMissingEndpoint=if(force)({throw IllegalStateException("本地共享记忆 MCP 服务当前不可用")})else null,existingPresent=existing!=null,existingConfig=existing,isExistingEnabled=(existing?.get("enabled") as? JsonPrimitive)?.booleanOrNull?:true,
            onRemove={current->update(JsonObject(current+("enabled" to JsonPrimitive(false))))},onUpsert={endpoint,_->update(JsonObject(ai.antigem.data.agent.extensions.memoryMcpConfig(endpoint,AgentKind.DSH)+("enabled" to JsonPrimitive(true))))})
    }}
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
    settingsOwner(false)?.let{owner->return owner.withSettingsOwner("extensions",false){call->
        val ns=DshExtensionsProtocol.decodeSettingsNamespaces(call("settings_describe",buildJsonObject{})).firstOrNull{it.ns==MCP_MANAGER_NAMESPACE}?:error("DSH MCP settings unavailable")
        val name=ai.antigem.data.agent.extensions.WEB_PREVIEW_MCP_NAME;val existing=(ns.value["servers"] as? JsonObject)?.get(name) as? JsonObject
        suspend fun update(config:JsonObject){val receipt=call("mcp_upsert",buildJsonObject{put("name",name);put("config",config);put("replaceExisting",existing!=null);put("expectedRevision",checkNotNull(ns.revision))}) as? JsonObject;check((receipt?.get("confirmed") as? JsonPrimitive)?.booleanOrNull==true){"DSH MCP settings readback unconfirmed"}}
        ai.antigem.data.agent.extensions.reconcileLocalWebPreviewMcp(context=context,agent=AgentKind.DSH,existingPresent=existing!=null,existingConfig=existing,isExistingEnabled=(existing?.get("enabled") as? JsonPrimitive)?.booleanOrNull?:true,
            onRemove={current->update(JsonObject(current+("enabled" to JsonPrimitive(false))))},onUpsert={endpoint,_->update(JsonObject(ai.antigem.data.agent.extensions.webPreviewMcpConfig(endpoint,AgentKind.DSH)+("enabled" to JsonPrimitive(true))))})
    }}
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

internal suspend fun DshBackendService.probeMcpServerImpl(name: String): Result<DshMcpProbeResult> = settingsOwner(false)?.withSettingsOwner("extensions",false){call->
    if(name==ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME&&!ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()&&!DshLocalRuntime.usesRemoteEndpoint(context))ensureMemoryMcpAttached(false).onFailure{if(it is CancellationException)throw it}
    DshExtensionsProtocol.decodeMcpProbeResult(call("mcp_probe",buildJsonObject{put("name",name)}))
} ?: withRpc { client ->
    if (name == ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME &&
        !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() &&
        !DshLocalRuntime.usesRemoteEndpoint(context)
    ) {
        runCatching { ensureMemoryMcpAttached(force = false) }
    }
    client.probeMcpServer(name)
}

internal suspend fun DshBackendService.restartMcpServerImpl(name: String): Result<Unit> = settingsOwner(false)?.withSettingsOwner("extensions",false){call->
    if(name==ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME&&!ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()&&!DshLocalRuntime.usesRemoteEndpoint(context))ensureMemoryMcpAttached(false).onFailure{if(it is CancellationException)throw it}
    call("mcp_restart",buildJsonObject{put("name",name)});Unit
} ?: withRpc(replaySafe = false) { client ->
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
        ?: throw IllegalStateException("No active DSH session")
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
    localCompactingSessionId = sid
    try {
        client.executeCommand(sid, commandLine)
    } finally {
        if (localCompactingSessionId == sid) {
            localCompactingSessionId = null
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

internal suspend fun DshBackendService.refreshAccountNotificationsImpl(): Result<List<DshAccountNotification>> = (settingsOwner(false)?.withSettingsOwner("extensions",false){call->
    val list=DshExtensionsProtocol.decodeAccountNotifications(call("account_notifications",buildJsonObject{})).filterNot{it.id in dismissedNotificationIds};_accountNotifications.value=list;list
} ?: withRpc { client ->
    val list = client.getAccountNotifications().filterNot { it.id in dismissedNotificationIds }
    _accountNotifications.value = list
    list
}).onFailure { Log.w(TAG, "account/getNotifications failed: ${it.message}") }
