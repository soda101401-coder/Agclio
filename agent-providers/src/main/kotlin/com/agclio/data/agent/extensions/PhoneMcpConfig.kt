package com.agclio.data.agent.extensions

import com.agclio.data.json.str
import com.agclio.data.remote.AndroidAutomationMcpPreset
import com.agclio.domain.model.AgentKind
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal fun hasPhoneMcpBinding(config: JsonObject, expected: SharedMcpDefinition? = null): Boolean {
    if ((config["enabled"] as? JsonPrimitive)?.contentOrNull == "false") return false
    val url = listOf("serverUrl", "url", "httpUrl").firstNotNullOfOrNull { config.string(it) } ?: return false
    val fields = listOf("headers", "http_headers", "httpHeaders").firstNotNullOfOrNull { config[it] as? JsonObject } ?: return false
    val headers = fields.mapValues { (_, value) -> (value as? JsonPrimitive)?.contentOrNull ?: return false }
    if (!AndroidAutomationMcpPreset.isAppPreset(url, headers)) return false
    return expected == null || (expected.url == url &&
        expected.headers.entries.all { (key, value) -> headers.entries.any { it.key.equals(key, true) && it.value == value } })
}

private fun JsonObject.string(key: String): String? = str(key)

/**
 * Compatibility only: keep the app-owned device transport for native sessions where a scoped
 * registration has not been confirmed. Session-owned Rust adapters handle the native tool
 * lifetime; local Codex no longer needs a persisted fallback. Never touch custom definitions.
 * A failed native write is left to the next real lifecycle event, not a retry timer.
 */
suspend fun SharedMcpManager.syncPhoneAutomation(
    enabled: Boolean,
    preset: AndroidAutomationMcpPreset?,
    targetAgents: Set<AgentKind>,
): Boolean {
    val snap = snapshot(definitionName = AndroidAutomationMcpPreset.SERVER)
    val existing = snap.definitions.firstOrNull()
    if (existing != null && !AndroidAutomationMcpPreset.isAppPreset(existing.url, existing.headers)) return true
    if (!enabled) {
        if (existing == null) return true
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
        currentSnap = snapshot(definitionName = AndroidAutomationMcpPreset.SERVER)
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
        currentSnap = snapshot(definitionName = AndroidAutomationMcpPreset.SERVER)
    }
    val activeDef = checkNotNull(def)
    val diskTargets = buildSet {
        addAll(targetAgents)
        remove(AgentKind.CODEX)
        if (currentSnap.nativeAgyScope) remove(AgentKind.AGY)
    }
    val currentStates = currentSnap.states[activeDef.id].orEmpty()
    // Retire only the app-owned legacy Codex assignment. Never rewrite custom servers.
    if (currentStates[AgentKind.CODEX] in setOf(SharedMcpState.ASSIGNED, SharedMcpState.PENDING_SESSION, SharedMcpState.MISSING) &&
        AndroidAutomationMcpPreset.isAppPreset(activeDef.url, activeDef.headers)) {
        try {
            assign(activeDef.id, AgentKind.CODEX, false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        }
    }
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
    val after = snapshot(definitionName = AndroidAutomationMcpPreset.SERVER)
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
