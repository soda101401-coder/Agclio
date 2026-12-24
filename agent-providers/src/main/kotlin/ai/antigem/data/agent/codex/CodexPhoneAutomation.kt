package ai.antigem.data.agent.codex

import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.automation.AndroidAutomation
import ai.antigem.data.automation.AutomationControl
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.local.SharedTools
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AndroidAutomationMcpPreset
import ai.antigem.data.remote.AndroidLocalBridgeServer
import ai.antigem.data.remote.AndroidPhoneReadScope
import ai.antigem.data.remote.PhoneAgentMcp
import ai.antigem.domain.model.AgentKind
import ai.antigem.data.agent.extensions.hasPhoneMcpBinding
import ai.antigem.data.agent.extensions.phoneMcpDirectLoopback
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Explicit user action for the local Codex settings target only. */
suspend fun CodexSessionFacade.connectPhoneAutomation(): Int {
    val target = mcpSettingsTarget()
    check(!AuthPreferences.isRemoteEndpoint() && !target.startsWith("remote:"))
    check(AndroidAutomation.isServiceRunning())
    val bridge = AndroidLocalBridgeServer.instance
    bridge.start(application)
    val preset = checkNotNull(withTimeoutOrNull(3000) {
        while (bridge.listeningPort() == null) delay(50)
        bridge.androidAutomationPreset()
    }) { "Android MCP offline" }
    val name = preset.name
    val value = buildJsonObject {
        put("url", preset.url)
        putJsonObject("http_headers") { preset.headers.forEach { (key, value) -> put(key, value) } }
        put("enabled", true)
    }
    writeMcp(name, value, target, null, phonePreset = true).getOrThrow()
    repeat(3) { attempt ->
        if (attempt > 0) delay(800)
        val live = mcpList(expectedTarget = target).getOrThrow().firstOrNull { it.name == name }
        if (live?.status == "connected" && live.toolCount > 0 &&
            live.config["url"] == value["url"] && live.config["enabled"] != JsonPrimitive(false)) return live.toolCount
    }
    return 0
}

private class PhoneReadPlan(val scope: AndroidPhoneReadScope.Scope, val params: JsonObject)

private fun CodexSessionFacade.phoneReadEligible(binding: RustCodexRuntime.Binding): Boolean {
    val version = binding.componentVersion ?: return false
    return !AuthPreferences.isRemoteEndpoint() && binding.sharedServerUrl == null &&
        RustCodexRuntime.isActiveBinding(application, binding) &&
        SharedTools.compareCliVersions("0.177.4", version)?.let { it <= 0 } == true &&
        AndroidAutomation.isServiceRunning() && AutomationControl.automaticUiReadGeneration(application) != null
}

private suspend fun CodexSessionFacade.phoneReadPlan(
    binding: RustCodexRuntime.Binding?, params: JsonObject, cwd: String?,
): PhoneReadPlan? {
    if (binding == null || !phoneReadEligible(binding)) return null
    val bridge = AndroidLocalBridgeServer.instance
    val preset = bridge.androidAutomationPreset() ?: return null
    val server = withTimeoutOrNull(2_500) {
        configuredMcpServers(binding, cwd).getOrElse { failure ->
            if (failure is CancellationException) throw failure
            null
        }
    }
        ?.get(preset.name) as? JsonObject ?: return null
    if (!phoneReadEligible(binding) || bridge.androidAutomationPreset()?.url != preset.url) return null
    val generation = AutomationControl.automaticUiReadGeneration(application) ?: return null
    val scope = AndroidPhoneReadScope.reserve(generation, { AutomationControl.automaticUiReadGeneration(application) }) { threadId ->
        RustCodexRuntime.isActiveBinding(application, binding) &&
            !AuthPreferences.isRemoteEndpoint() &&
            store.currentConversation.value?.let { it.id == threadId && !it.isCloud && !it.paseo && it.acpProvider == null } == true &&
            wantedId == threadId && threadOnBinding(threadId, binding)
    }
    val id = preset.headers.getValue(AndroidAutomationMcpPreset.DEVICE_HEADER)
    val added = phoneReadOverrides(server, preset.url, id, scope.token)
    val previous = params["config"] as? JsonObject
    if (added == null || (params["config"] != null && previous == null) ||
        previous.orEmpty().keys.any { it == "mcp_servers" || it.startsWith("mcp_servers.${preset.name}") }) {
        scope.discard()
        return null
    }
    return PhoneReadPlan(scope, JsonObject(params + ("config" to JsonObject(previous.orEmpty() + added))))
}

internal suspend fun CodexSessionFacade.startThreadWithPhoneRead(
    conversation: Conversation, binding: RustCodexRuntime.Binding?, params: JsonObject,
    validatePermission: () -> String? = { null },
): Result<JsonElement> {
    if (ai.antigem.data.context.DotSessionProfileRegistry.resolve(conversation)?.disableTools == true) {
        validatePermission()?.let { return Result.failure(IllegalStateException(it)) }
        return localTeam.start(conversation,binding,params,validatePermission,allowTeam=false)
    }
    val plan = if (conversation.isCloud || conversation.paseo || conversation.acpProvider != null) null
        else phoneReadPlan(binding, params, params.str("cwd"))
    if (plan == null) return localTeam.start(conversation, binding, withManagedPhoneMcp(conversation, binding, params), validatePermission)
    try {
        val result = localTeam.start(conversation, binding, plan.params, validatePermission)
        val id = result.getOrNull().obj()?.get("thread").obj().str("id")
        if (id.isNullOrBlank()) plan.scope.discard() else plan.scope.bind(id)
        return result
    } catch (failure: Throwable) {
        plan.scope.discard()
        throw failure
    }
}

/** Do not reload other conversations or change settings of an already-loaded native thread. */
internal suspend fun CodexSessionFacade.resumeColdThreadWithPhoneRead(
    conversation: Conversation, binding: RustCodexRuntime.Binding?, cwd: String?, requestedMode: String,
    validatePermission: () -> String? = { null },
) {
    if (binding == null || conversation.isCloud || conversation.paseo || conversation.acpProvider != null ||
        ai.antigem.data.context.DotSessionProfileRegistry.resolve(conversation)?.disableTools == true ||
        AndroidPhoneReadScope.hasActiveScope(conversation.id) || !phoneReadEligible(binding) || !threadOnBinding(conversation.id, binding)) return
    val scope = resolveRustPermissionParams(requestedMode, forTurn = false).getOrNull()?.first ?: return
    val loaded = client.rpc("thread/loaded/list", buildJsonObject { put("limit", 100) },
        timeoutMs = 2_000, binding = binding).getOrNull().obj() ?: return
    val entries = loaded["data"] as? JsonArray ?: return
    if (entries.any { it == JsonPrimitive(conversation.id) } ||
        (loaded["nextCursor"] != null && loaded["nextCursor"] != JsonNull)) return
    val params = buildJsonObject {
        put("threadId", conversation.id)
        put("excludeTurns", true)
        scope.forEach { (key, value) -> put(key, value) }
    }
    val plan = phoneReadPlan(binding, params, cwd) ?: return
    try {
        if (wantedId != conversation.id || store.currentConversation.value?.id != conversation.id ||
            !phoneReadEligible(binding) || validatePermission() != null) {
            plan.scope.discard()
            return
        }
        val reply = localTeam.resume(conversation, binding, plan.params, cwd, timeoutMs = 5_000)
        if (reply.getOrNull().obj()?.get("thread").obj().str("id") == conversation.id) {
            rememberCodexSessionControls(conversation.id, reply.getOrNull().obj(), binding)
            plan.scope.bind(conversation.id)
        } else plan.scope.discard()
    } catch (cancelled: CancellationException) {
        plan.scope.discard()
        throw cancelled
    } catch (_: Exception) {
        plan.scope.discard()
    }
}

/** Non-persistent thread config; never reload the server, touch native settings, or alter tool approvals. */
private suspend fun CodexSessionFacade.withManagedPhoneMcp(
    conversation: Conversation, binding: RustCodexRuntime.Binding?, params: JsonObject,
): JsonObject {
    if (binding == null || conversation.isCloud || conversation.paseo || conversation.readOnly ||
        conversation.acpProvider != null || binding.sharedServerUrl != null ||
        !phoneMcpDirectLoopback(binding.environment) || !PhoneAgentMcp.canOffer(application, AgentKind.CODEX)) return params
    val version = binding.componentVersion ?: return params
    if (SharedTools.compareCliVersions("0.177.4", version)?.let { it <= 0 } != true) return params
    val config = params["config"] as? JsonObject
    if (params["config"] != null && config == null ||
        config.orEmpty().keys.any { it == "mcp_servers" || it.startsWith("mcp_servers.") }) return params
    val configured = withTimeoutOrNull(2_500) {
        configuredMcpServers(binding, params.str("cwd")).getOrElse {
            if (it is CancellationException) throw it
            null
        }
    } ?: return params
    if (configured.any { (name, value) -> value !is JsonObject || hasPhoneMcpBinding(value, name) }) return params
    val discovery = PhoneAgentMcp.Client(binding.runtime.id, "codex-native", "Codex")
    val preset = PhoneAgentMcp.offer(application, AgentKind.CODEX, binding, discovery) {
        RustCodexRuntime.isActiveBinding(application, binding)
    } ?: return params
    val server = buildJsonObject {
        put("url", preset.url)
        putJsonObject("http_headers") { preset.headers.forEach { (key, value) -> put(key, value) } }
    }
    return JsonObject(params + ("config" to JsonObject(config.orEmpty() + ("mcp_servers.${preset.name}" to server))))
}
