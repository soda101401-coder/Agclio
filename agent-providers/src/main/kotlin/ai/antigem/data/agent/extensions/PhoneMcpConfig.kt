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
 *
 * @return true when every requested target is actually configured, false when a backend is still
 * unavailable or a write failed and the caller should retry.
 */
suspend fun SharedMcpManager.syncPhoneAutomation(
    enabled: Boolean,
    preset: AndroidAutomationMcpPreset?,
    targetAgents: Set<AgentKind>,
): Boolean {
    val snap = snapshot()
    val existing = snap.definitions.firstOrNull {
        AndroidAutomationMcpPreset.isAppPreset(it.url, it.headers) || it.name == AndroidAutomationMcpPreset.SERVER
    }
    if (!enabled) {
        if (existing == null || !AndroidAutomationMcpPreset.isAppPreset(existing.url, existing.headers)) return true
        if (!detachPhoneDefinition(existing, snap)) return false
        if (existing.name == AndroidAutomationMcpPreset.SERVER) {
            try {
                remove(existing.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return false
            }
        }
        return true
    }
    val live = preset ?: return false
    var def = existing
    var currentSnap = snap
    if (existing != null && (existing.url != live.url || existing.headers != live.headers)) {
        if (!detachPhoneDefinition(existing, currentSnap)) return false
        val updated = existing.copy(url = live.url, headers = live.headers, assignments = emptySet())
        try {
            replace(updated)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        def = updated
        currentSnap = snapshot()
    }
    if (def == null) {
        val created = SharedMcpDefinition(
            name = AndroidAutomationMcpPreset.SERVER,
            url = live.url,
            headers = live.headers,
        )
        try {
            add(created)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
        def = created
    }
    val activeDef = checkNotNull(def)
    val diskTargets = buildSet {
        addAll(targetAgents)
        remove(AgentKind.CODEX)
        if (currentSnap.nativeAgyScope) remove(AgentKind.AGY)
    }
    val currentStates = currentSnap.states[activeDef.id].orEmpty()
    val skipped = mutableSetOf<AgentKind>()
    var failed = false
    for (agent in diskTargets) {
        val state = currentStates[agent]
        if (state == SharedMcpState.ASSIGNED || state == SharedMcpState.PENDING_SESSION) continue
        if (hasOtherPhoneBinding(agent, activeDef)) {
            skipped += agent
            if (state == SharedMcpState.MISSING || state == SharedMcpState.ASSIGNED) {
                try {
                    assign(activeDef.id, agent, false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failed = true
                }
            }
            continue
        }
        try {
            assign(activeDef.id, agent, true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    if (activeDef.id !in currentSnap.acpAssigned) {
        try {
            assignGenericAcp(activeDef.id, true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    val after = snapshot()
    val states = after.states[activeDef.id].orEmpty()
    val pending = diskTargets.filterNot { it in skipped }.any { agent ->
        val state = states[agent]
        state != SharedMcpState.ASSIGNED && state != SharedMcpState.PENDING_SESSION
    }
    return !failed && !pending && activeDef.id in after.acpAssigned
}

private suspend fun SharedMcpManager.detachPhoneDefinition(
    def: SharedMcpDefinition,
    snap: SharedMcpSnapshot,
): Boolean {
    var complete = true
    for (agent in assignedAgents(def)) {
        try {
            assign(def.id, agent, false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            complete = false
        }
    }
    if (def.id in snap.acpAssigned) {
        try {
            assignGenericAcp(def.id, false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            complete = false
        }
    }
    val after = snapshot()
    val latest = after.definitions.firstOrNull { it.id == def.id }
    return complete && latest != null && latest.assignments.isEmpty() && def.id !in after.acpAssigned
}
