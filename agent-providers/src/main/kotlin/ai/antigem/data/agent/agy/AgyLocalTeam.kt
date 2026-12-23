package ai.antigem.data.agent.agy

import ai.antigem.data.agent.extensions.reconcileLocalTeamMcp
import ai.antigem.data.agent.extensions.scopedTeamMcpName
import ai.antigem.data.agent.extensions.teamMcpConfig
import ai.antigem.data.agent.extensions.teamMcpLooksLikeAgclio
import ai.antigem.data.agent.extensions.teamMcpMatches
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.domain.model.AgentKind
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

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

internal fun withAgyMcpServer(root: JsonObject, name: String, config: JsonObject): JsonObject {
    val servers = agyMcpServersOf(root).toMutableMap()
    servers[name] = config
    return JsonObject(root + ("mcpServers" to JsonObject(servers)))
}

internal fun withoutAgyMcpServer(root: JsonObject, name: String): JsonObject {
    val servers = agyMcpServersOf(root).toMutableMap()
    servers.remove(name)
    return JsonObject(root + ("mcpServers" to JsonObject(servers)))
}

internal suspend fun upsertAgyTeamMcp(
    context: Context,
    endpoint: RustPublicServices.TeamMcpEndpoint,
    hubClient: AgyHubClient,
    hubUrl: String,
): String? = agyTeamMcpMutex.withLock {
    val actor = endpoint.headers["X-Agclio-Team-Session"]?.takeIf { it.isNotBlank() }
        ?: return@withLock null
    val callerToken = endpoint.headers["X-Agclio-Team-Token"]?.takeIf { it.isNotBlank() }
        ?: return@withLock null
    val serverName = scopedTeamMcpName(actor)
    val root = parseAgyMcpConfigObject(IdeApiClient.getMcpConfig()) ?: return@withLock null
    val servers = agyMcpServersOf(root)
    val existingElement = servers[serverName]
    val existingConfig = existingElement as? JsonObject
    if (existingElement != null && (existingConfig == null || !teamMcpLooksLikeAgclio(existingConfig))) {
        return@withLock null
    }
    val alreadyMatched = existingConfig != null &&
        agyMcpServerEnabled(existingConfig) &&
        teamMcpMatches(endpoint, AgentKind.AGY, existingConfig)
    var upserted = false
    val modified = reconcileLocalTeamMcp(
        context = context,
        agent = AgentKind.AGY,
        callerSessionId = actor,
        callerToken = callerToken,
        shouldAttach = true,
        existingPresent = existingElement != null,
        existingConfig = existingConfig,
        isExistingEnabled = agyMcpServerEnabled(existingConfig),
        onRemove = {
            val updated = withoutAgyMcpServer(root, serverName)
            check(IdeApiClient.saveMcpConfig(updated.toString())) { "AGY team MCP removal write failed" }
        },
        onUpsert = { resolved, _ ->
            val updated = withAgyMcpServer(root, serverName, teamMcpConfig(resolved, AgentKind.AGY))
            check(IdeApiClient.saveMcpConfig(updated.toString())) { "AGY team MCP write failed" }
            upserted = true
        },
    )
    if (modified) {
        hubClient.refreshMcpServers(hubUrl).onFailure {
            Log.w("AgyLocalTeam", "AGY Hub refreshMcpServers failed after attaching $serverName: ${it.message}")
        }
    }
    if (alreadyMatched || upserted) serverName else null
}

internal suspend fun removeAgyTeamMcp(
    context: Context,
    serverName: String,
    hubClient: AgyHubClient,
    hubUrl: String,
) = agyTeamMcpMutex.withLock {
    if (AuthPreferences.isRemoteEndpoint()) return@withLock
    runCatching {
        val root = parseAgyMcpConfigObject(IdeApiClient.getMcpConfig()) ?: return@withLock
        val servers = agyMcpServersOf(root)
        val existingElement = servers[serverName]
        val existingConfig = existingElement as? JsonObject
        val modified = reconcileLocalTeamMcp(
            context = context,
            agent = AgentKind.AGY,
            callerSessionId = null,
            callerToken = null,
            shouldAttach = false,
            existingPresent = existingElement != null,
            existingConfig = existingConfig,
            isExistingEnabled = agyMcpServerEnabled(existingConfig),
            onRemove = {
                val updated = withoutAgyMcpServer(root, serverName)
                check(IdeApiClient.saveMcpConfig(updated.toString())) { "AGY team MCP removal write failed" }
            },
            onUpsert = { _, _ -> },
        )
        if (modified) {
            hubClient.refreshMcpServers(hubUrl).onFailure {
                Log.w("AgyLocalTeam", "AGY Hub refreshMcpServers failed after removing $serverName: ${it.message}")
            }
        }
    }.onFailure {
        if (it is CancellationException) throw it
        Log.w("AgyLocalTeam", "Unable to remove AGY local team MCP $serverName: ${it.message}")
    }
}
