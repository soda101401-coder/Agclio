package ai.antigem.data.agent.codex

import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.automation.AndroidAutomation
import ai.antigem.data.automation.AutomationControl
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.local.SharedTools
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AndroidLocalBridgeServer
import ai.antigem.data.remote.AndroidPhoneReadScope
import ai.antigem.domain.model.Conversation
import android.provider.Settings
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
suspend fun CodexChatBackend.connectPhoneAutomation(): Int {
    val target = mcpSettingsTarget()
    check(!AuthPreferences.isRemoteEndpoint() && !target.startsWith("remote:"))
    check(AndroidAutomation.isServiceRunning())
    val bridge = AndroidLocalBridgeServer.instance
    bridge.start(application)
    val port = checkNotNull(withTimeoutOrNull(3000) {
        while (bridge.listeningPort() == null) delay(50)
        bridge.listeningPort()
    }) { "Android MCP offline" }
    val id = Settings.Secure.getString(application.contentResolver, Settings.Secure.ANDROID_ID)
    check(!id.isNullOrBlank())
    val name = AndroidLocalBridgeServer.ANDROID_AUTOMATION_MCP_NAME
    val value = buildJsonObject {
        put("url", "http://127.0.0.1:$port/android")
        putJsonObject("http_headers") { put("X-Device-Id", id) }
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

private fun CodexChatBackend.phoneReadEligible(binding: RustCodexRuntime.Binding): Boolean {
    val version = binding.componentVersion ?: return false
    return !AuthPreferences.isRemoteEndpoint() && binding.sharedServerUrl == null &&
        RustCodexRuntime.isActiveBinding(application, binding) &&
        SharedTools.compareCliVersions("0.177.4", version)?.let { it <= 0 } == true &&
        AndroidAutomation.isServiceRunning() && AutomationControl.automaticUiReadGeneration(application) != null
}

private suspend fun CodexChatBackend.phoneReadPlan(
    binding: RustCodexRuntime.Binding?, params: JsonObject, cwd: String?,
): PhoneReadPlan? {
    if (binding == null || !phoneReadEligible(binding)) return null
    val port = AndroidLocalBridgeServer.instance.listeningPort() ?: return null
    val id = try {
        Settings.Secure.getString(application.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
    } catch (_: SecurityException) { return null }
    val server = withTimeoutOrNull(2_500) {
        configuredMcpServers(binding, cwd).getOrElse { failure ->
            if (failure is CancellationException) throw failure
            null
        }
    }
        ?.get(AndroidLocalBridgeServer.ANDROID_AUTOMATION_MCP_NAME) as? JsonObject ?: return null
    if (!phoneReadEligible(binding)) return null
    val generation = AutomationControl.automaticUiReadGeneration(application) ?: return null
    val scope = AndroidPhoneReadScope.reserve(generation, { AutomationControl.automaticUiReadGeneration(application) }) { threadId ->
        RustCodexRuntime.isActiveBinding(application, binding) &&
            !AuthPreferences.isRemoteEndpoint() &&
            store.currentConversation.value?.let { it.id == threadId && !it.isCloud && !it.paseo && it.acpProvider == null } == true &&
            wantedId == threadId && threadOnBinding(threadId, binding)
    }
    val added = phoneReadOverrides(server, "http://127.0.0.1:$port/android", id, scope.token)
    val previous = params["config"] as? JsonObject
    if (added == null || (params["config"] != null && previous == null) ||
        previous.orEmpty().keys.any { it == "mcp_servers" || it.startsWith("mcp_servers.${AndroidLocalBridgeServer.ANDROID_AUTOMATION_MCP_NAME}") }) {
        scope.discard()
        return null
    }
    return PhoneReadPlan(scope, JsonObject(params + ("config" to JsonObject(previous.orEmpty() + added))))
}

internal suspend fun CodexChatBackend.startThreadWithPhoneRead(
    conversation: Conversation, binding: RustCodexRuntime.Binding?, params: JsonObject,
): Result<JsonElement> {
    val plan = if (conversation.isCloud || conversation.paseo || conversation.acpProvider != null) null
        else phoneReadPlan(binding, params, params.str("cwd"))
    if (plan == null) return localTeam.start(conversation, binding, params)
    try {
        val result = localTeam.start(conversation, binding, plan.params)
        val id = result.getOrNull().obj()?.get("thread").obj().str("id")
        if (id.isNullOrBlank()) plan.scope.discard() else plan.scope.bind(id)
        return result
    } catch (failure: Throwable) {
        plan.scope.discard()
        throw failure
    }
}

/** Do not reload other conversations or change settings of an already-loaded native thread. */
internal suspend fun CodexChatBackend.resumeColdThreadWithPhoneRead(
    conversation: Conversation, binding: RustCodexRuntime.Binding?, cwd: String?, requestedMode: String,
) {
    if (binding == null || conversation.isCloud || conversation.paseo || conversation.acpProvider != null ||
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
            !phoneReadEligible(binding)) {
            plan.scope.discard()
            return
        }
        val reply = client.rpc("thread/resume", plan.params, timeoutMs = 5_000, binding = binding)
        if (reply.getOrNull().obj()?.get("thread").obj().str("id") == conversation.id) {
            plan.scope.bind(conversation.id)
        } else plan.scope.discard()
    } catch (cancelled: CancellationException) {
        plan.scope.discard()
        throw cancelled
    } catch (_: Exception) {
        plan.scope.discard()
    }
}
