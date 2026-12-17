package ai.antigem.data.agent.extensions

import ai.antigem.data.remote.AndroidAutomationMcpPreset
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI

internal fun hasPhoneMcpBinding(config: JsonObject, name: String? = config.string("name")): Boolean {
    if (name == AndroidAutomationMcpPreset.SERVER || name == "android" || name?.startsWith("agclio_android_") == true) return true
    return listOf("serverUrl", "url", "httpUrl").any { field ->
        val uri = config.string(field)?.let { runCatching { URI(it) }.getOrNull() }
        uri?.host in setOf("127.0.0.1", "localhost", "[::1]", "::1") && uri?.path?.trimEnd('/') == "/android"
    }
}

private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

/** Never offer phone connection headers to an environment that might proxy loopback. */
internal fun phoneMcpDirectLoopback(environment: Map<String, String>): Boolean {
    val exclusions = environment.filterKeys { it.equals("NO_PROXY", ignoreCase = true) }
    if (exclusions.values.any { value -> value.split(',').none { it.trim() in setOf("127.0.0.1", "*") } }) return false
    val proxies = environment.any { (key, value) ->
        key.uppercase() in setOf("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY") && value.isNotBlank()
    }
    return !proxies || exclusions.isNotEmpty()
}

/**
 * Syncs the built-in Android automation MCP entry across every enabled local native backend that
 * cannot receive process-only session grants (AGY Hub, Claude, OpenCode, DSH) plus generic ACP
 * providers. Codex and AGY ACP receive process-only credentials directly via `PhoneAgentMcp`.
 */
suspend fun SharedMcpManager.syncPhoneAutomation(
    enabled: Boolean,
    preset: AndroidAutomationMcpPreset?,
    targetAgents: Set<AgentKind>,
) {
    val snap = snapshot()
    val existing = snap.definitions.firstOrNull {
        AndroidAutomationMcpPreset.isAppPreset(it.url, it.headers) || it.name == AndroidAutomationMcpPreset.SERVER
    }
    if (!enabled) {
        if (existing == null || !AndroidAutomationMcpPreset.isAppPreset(existing.url, existing.headers)) return
        val assigned = snap.states[existing.id].orEmpty()
            .filterValues { it == SharedMcpState.ASSIGNED || it == SharedMcpState.PENDING_SESSION }
            .keys
        for (agent in assigned) {
            runCatching { assign(existing.id, agent, false) }
                .onFailure { if (it is CancellationException) throw it }
        }
        if (existing.id in snap.acpAssigned) {
            runCatching { assignGenericAcp(existing.id, false) }
                .onFailure { if (it is CancellationException) throw it }
        }
        if (existing.name == AndroidAutomationMcpPreset.SERVER) {
            runCatching { remove(existing.id) }
                .onFailure { if (it is CancellationException) throw it }
        }
        return
    }
    val live = preset ?: return
    val def = if (existing != null) existing else {
        val created = SharedMcpDefinition(
            name = AndroidAutomationMcpPreset.SERVER,
            url = live.url,
            headers = live.headers,
        )
        add(created)
        created
    }
    val diskTargets = buildSet {
        addAll(targetAgents)
        remove(AgentKind.CODEX)
        if (snap.nativeAgyScope) remove(AgentKind.AGY)
    }
    val currentStates = snap.states[def.id].orEmpty()
    for (agent in diskTargets) {
        if (currentStates[agent] == SharedMcpState.ASSIGNED || currentStates[agent] == SharedMcpState.PENDING_SESSION) continue
        runCatching { assign(def.id, agent, true) }
            .onFailure { if (it is CancellationException) throw it }
    }
    if (def.id !in snap.acpAssigned) {
        runCatching { assignGenericAcp(def.id, true) }
            .onFailure { if (it is CancellationException) throw it }
    }
}
