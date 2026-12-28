package com.agclio.data.agent.agy

import com.agclio.data.agent.extensions.scopedTeamMcpName
import com.agclio.data.agent.extensions.teamMcpConfig
import com.agclio.data.agent.extensions.teamMcpLooksLikeAgclio
import com.agclio.data.agent.extensions.teamMcpMatches
import com.agclio.data.daemon.IdeApiClient
import com.agclio.data.local.RustPublicServices
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.services.AgyMcpService
import com.agclio.domain.model.AgentKind
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.json.JSONObject

private val agyTeamMcpMutex = Mutex()
private val agyTeamJson = Json { ignoreUnknownKeys = true }

internal fun parseAgyMcpConfigObject(raw: String?): JsonObject? {
    if (raw == null) return null
    val text = raw.trim()
    if (text.isEmpty()) return JsonObject(mapOf("mcpServers" to JsonObject(emptyMap())))
    val parsed = runCatching { agyTeamJson.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return null
    val servers = parsed["mcpServers"]
    if (servers != null && servers !is JsonObject) return null
    return parsed
}

internal fun agyMcpServersOf(root: JsonObject): JsonObject =
    (root["mcpServers"] as? JsonObject) ?: JsonObject(emptyMap())

internal fun agyMcpServerEnabled(entry: JsonObject?): Boolean =
    (entry?.get("disabled") as? JsonPrimitive)?.booleanOrNull != true

/** The scoped name is shortened; never replace a row owned by another actor. */
internal fun agyTeamRowBelongsToActor(entry: JsonObject, actor: String): Boolean =
    teamMcpLooksLikeAgclio(entry) &&
        (entry["headers"] as? JsonObject)?.get("X-Agclio-Team-Session") == JsonPrimitive(actor)

internal fun agyTeamRowMatches(endpoint: RustPublicServices.TeamMcpEndpoint, entry: JsonObject): Boolean =
    teamMcpMatches(endpoint, AgentKind.AGY, entry)

internal suspend fun upsertAgyTeamMcp(
    endpoint: RustPublicServices.TeamMcpEndpoint,
    hubUrl: String,
    stillCurrent: () -> Boolean,
): String? = agyTeamMcpMutex.withLock {
    val actor = endpoint.headers["X-Agclio-Team-Session"]?.takeIf { it.isNotBlank() }
        ?: return@withLock null
    endpoint.headers["X-Agclio-Team-Token"]?.takeIf { it.isNotBlank() }
        ?: return@withLock null
    val serverName = scopedTeamMcpName(actor)
    val raw = IdeApiClient.getMcpConfig(stillCurrent) ?: return@withLock null
    val root = parseAgyMcpConfigObject(raw) ?: return@withLock null
    val existing = agyMcpServersOf(root)[serverName]
    val row = existing as? JsonObject
    if (existing != null && (row == null || !agyTeamRowBelongsToActor(row, actor))) return@withLock null
    if (row != null && agyMcpServerEnabled(row) && agyTeamRowMatches(endpoint, row)) return@withLock serverName
    val value = JSONObject(teamMcpConfig(endpoint, AgentKind.AGY).toString())
    AgyMcpService.instance.editConfig("set", serverName, value, expectedContent = raw,
        hubUrl = hubUrl, stillCurrent = stillCurrent, requireLiveOwner = true).getOrThrow()
    serverName
}

internal suspend fun removeAgyTeamMcp(
    serverName: String,
    endpoint: RustPublicServices.TeamMcpEndpoint,
    hubUrl: String,
    stillCurrent: () -> Boolean,
) = agyTeamMcpMutex.withLock {
    if (AuthPreferences.isRemoteEndpoint()) return@withLock
    runCatching {
        val raw = IdeApiClient.getMcpConfig(stillCurrent) ?: return@withLock
        val root = parseAgyMcpConfigObject(raw) ?: return@withLock
        val existing = agyMcpServersOf(root)[serverName] as? JsonObject ?: return@withLock
        // A prior actor may have closed after a replacement token was attached.
        // Only remove the exact registration admitted for this Team session.
        if (!agyTeamRowMatches(endpoint, existing)) return@withLock
        AgyMcpService.instance.editConfig("remove", serverName, expectedContent = raw,
            hubUrl = hubUrl, stillCurrent = stillCurrent, requireLiveOwner = true).getOrThrow()
    }.onFailure {
        if (it is CancellationException) throw it
        // Do not log native configuration or credentials.
        Log.w("AgyLocalTeam", "AGY native Team MCP cleanup unconfirmed: ${it.javaClass.simpleName}")
    }
}
