package com.agclio.data.agent.extensions

import com.agclio.data.json.str
import com.agclio.data.daemon.IdeApiClient
import com.agclio.data.remote.services.AgyHubPinnedOperation
import com.agclio.data.remote.services.AgyMcpService
import com.agclio.data.remote.AndroidAutomationMcpPreset
import com.agclio.domain.model.AgentKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.json.JSONObject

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

/** The cold-launch preset has a canonical name and exactly these two fields.
 * It is not a registry assignment; never rotate another name or user overrides. */
internal fun canRotateCanonicalPhone(name: String, config: JsonObject, expected: SharedMcpDefinition): Boolean {
    if (name != AndroidAutomationMcpPreset.SERVER || config.keys != setOf("serverUrl", "headers")) return false
    val url = config.string("serverUrl") ?: return false
    val headers = (config["headers"] as? JsonObject)?.mapValues { (_, value) ->
        (value as? JsonPrimitive)?.contentOrNull ?: return false
    } ?: return false
    return url != expected.url && AndroidAutomationMcpPreset.isAppPreset(url, headers) &&
        expected.headers.entries.all { (key, value) -> headers.entries.any { it.key.equals(key, true) && it.value == value } }
}

/**
 * Compatibility only: keep the app-owned device transport for native sessions where a scoped
 * registration has not been confirmed (native AGY Hub only). The other local adapters
 * own their session registration; never advertise a second app-owned disk fallback.
 * Never touch custom definitions.
 * A failed native write is left to the next real lifecycle event, not a retry timer.
 */
suspend fun SharedMcpManager.syncPhoneAutomation(
    enabled: Boolean,
    preset: AndroidAutomationMcpPreset?,
    targetAgents: Set<AgentKind>,
): Boolean {
    var snap = snapshot(definitionName = AndroidAutomationMcpPreset.SERVER)
    var existing = snap.definitions.firstOrNull()
    var retiredComplete = true
    if (existing != null && !AndroidAutomationMcpPreset.isAppPreset(existing.url, existing.headers)) return true
    // The native adapters own their session registrations. Remove only the exact app-managed
    // compatibility assignment in this profile/runtime, using the existing Rust batch receipts.
    if (existing != null) {
        val scope = activationScope()
        val retired = legacyPhoneRetirementTargets(activeTargets(existing, scope))
        if (retired.isNotEmpty()) {
            retiredComplete = try {
                val receipt = setEnabledForScope(existing.id, scope, false, retired)
                receipt.results.size == retired.size && receipt.results.all { it.state == "OFF" && it.error == null }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            snap = snapshot(definitionName = AndroidAutomationMcpPreset.SERVER)
            existing = snap.definitions.firstOrNull()
            if (existing != null && !AndroidAutomationMcpPreset.isAppPreset(existing.url, existing.headers)) return retiredComplete
        }
    }
    if (!enabled) {
        if (existing == null) return true
        val detached = detachPhoneDefinition(existing) ?: return false
        if (detached.name == AndroidAutomationMcpPreset.SERVER) {
            try {
                remove(detached.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return false
            }
        }
        return retiredComplete
    }
    // Only native AGY Hub still needs the legacy main-display transport. ACP, including
    // AGY's explicit ACP selection, gets its real MCP declaration from session setup.
    val agyAcp = readOwner().agyAcp
    if (legacyAgyPhoneTargets(targetAgents, agyAcp, snap.nativeAgyScope).isEmpty()) {
        // An entirely unassigned obsolete definition need not survive. Keep other profile/runtime
        // assignments and desired targets until their own actual lifecycle handles removal.
        if (retiredComplete && existing != null && existing.assignments.isEmpty() &&
            existing.targetScopes.none { it.enabled } && existing.id !in snap.acpAssigned) remove(existing.id)
        return retiredComplete
    }
    val live = preset ?: return false
    var def = existing
    var currentSnap = snap
    if (existing != null && (existing.url != live.url || existing.headers != live.headers)) {
        val detached = detachPhoneDefinition(existing) ?: return false
        val updated = detached.copy(url = live.url, headers = live.headers, assignments = emptySet())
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
    val diskTargets = legacyAgyPhoneTargets(targetAgents, readOwner().agyAcp, currentSnap.nativeAgyScope)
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
    val after = snapshot(definitionName = AndroidAutomationMcpPreset.SERVER)
    val states = after.states[activeDef.id].orEmpty()
    val pending = diskTargets.filterNot { it in skipped }.any { agent ->
        val state = states[agent]
        state != SharedMcpState.ASSIGNED && state != SharedMcpState.PENDING_SESSION
    }
    // A persisted assignment (including the canonical cold-launch registration)
    // is not proof that the current Hub has published its native tool catalog.
    // Do not create a second server just because the running Hub needs a reload.
    val liveConfirmed = diskTargets.isEmpty() || confirmNativeAgyPhone(activeDef)
    return retiredComplete && !failed && !pending && liveConfirmed && activeDef.id !in after.acpAssigned
}

/** Native session adapters (including generic ACP) no longer need the app's disk preset. */
internal fun legacyPhoneRetirementTargets(active: List<SharedMcpTarget>): List<SharedMcpTarget> =
    active.filter { it.provider != "agy" }.distinct()

internal fun legacyAgyPhoneTargets(
    targets: Set<AgentKind>, agyAcp: String?, nativeAgyScope: Boolean,
): Set<AgentKind> =
    if (AgentKind.AGY in targets && agyAcp == null && !nativeAgyScope) setOf(AgentKind.AGY) else emptySet()

private suspend fun SharedMcpManager.detachPhoneDefinition(def: SharedMcpDefinition): SharedMcpDefinition? {
    val scope = activationScope()
    val targets = activeTargets(def, scope)
    if (targets.isNotEmpty()) {
        val receipt = try {
            setEnabledForScope(def.id, scope, false, targets)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        if (receipt.results.size != targets.size || receipt.results.any { it.state != "OFF" || it.error != null }) return null
    }
    val after = snapshot(definitionName = AndroidAutomationMcpPreset.SERVER)
    val latest = after.definitions.firstOrNull { it.id == def.id }
    return latest?.takeIf { it.id == def.id && it.assignments.isEmpty() &&
        it.targetScopes.none { target -> target.enabled } && it.id !in after.acpAssigned &&
        AndroidAutomationMcpPreset.isAppPreset(it.url, it.headers) }
}

/** Read the existing configuration in the exact selected Hub scope, then verify
 * native tool publication. This uses the same real Hub RPCs as the MCP settings. */
private suspend fun SharedMcpManager.confirmNativeAgyPhone(def: SharedMcpDefinition): Boolean {
    return try {
        val owner = readOwner()
        if (owner.runtimeId == null || owner.agyAcp != null) return false
        val pinned = AgyHubPinnedOperation.capture(owner.runtimeId)
        val current = {
            readOwner() == owner && runCatching { pinned.verifyWorkspaceScope() }.isSuccess
        }
        withContext(pinned) {
            val raw = checkNotNull(IdeApiClient.getMcpConfig(current))
            val rows = (Json.parseToJsonElement(raw.ifBlank { "{}" }).jsonObject["mcpServers"] as? JsonObject).orEmpty()
            val names = rows.mapNotNull { (name, value) ->
                name.takeIf { (value as? JsonObject)?.let { hasPhoneMcpBinding(it, def) } == true }
            }.toMutableSet()
            val service = AgyMcpService.instance
            val canonical = AndroidAutomationMcpPreset.SERVER
            // The app can keep running while the listener changes address.
            // Rotate only its exact cold preset and use the existing native CAS/reload route.
            if (names.isEmpty() && (rows[canonical] as? JsonObject)?.let { canRotateCanonicalPhone(canonical, it, def) } == true) {
                service.editConfig("set", canonical, JSONObject(nativeMcpConfig(def, AgentKind.AGY).toString()),
                    expectedContent = raw, stillCurrent = current, requireLiveOwner = true).getOrThrow()
                names += canonical
            }
            confirmAgyBuiltinMcpTools(names, def.url, current,
                { service.getMcpServerStates(stillCurrent = current).getOrThrow() },
                { service.refreshMcpServers(serverName = it, stillCurrent = current).getOrThrow() })
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
}
