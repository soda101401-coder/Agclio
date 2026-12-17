package ai.antigem.data.agent.acp

import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigTarget
import ai.antigem.data.agent.agy.validateNativeAgyConfig
import ai.antigem.data.agent.extensions.hasPhoneMcpBinding
import ai.antigem.data.agent.extensions.phoneMcpDirectLoopback
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.remote.PhoneAgentMcp
import ai.antigem.domain.model.AgentKind
import ai.antigem.protocol.acp.AcpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

/** One app capability; the existing provider transport owns session setup and its approvals. */
internal suspend fun AcpChatBackend.attachPhoneMcp(
    provider: AcpProvider, agent: AgentKind, client: AcpClient, runtimeId: String,
    workspace: String?, servers: JsonArray,
): JsonArray {
    if (workspace.isNullOrBlank() || !client.supportsHttpMcp ||
        !PhoneAgentMcp.canOffer(app, agent) || servers.any { (it as? JsonObject)?.let { entry -> hasPhoneMcpBinding(entry) } == true }) return servers
    val builtIn = AcpPreferences.builtIn(agent)
    fun eligibleProvider(): Boolean = phoneMcpLocalProvider(provider, builtIn, AcpPreferences.get(app).registered(provider.id))
    if (!eligibleProvider() || RuntimeEnvironments.byId(app, runtimeId)?.supportsStdio != true) return servers

    // Keep existing AGY config authoritative, including disabled servers and per-tool filters.
    if (provider.id == "agy" && withTimeoutOrNull(2_000) { agyHasNoPhoneMcp(runtimeId, workspace) } != true) return servers
    val discovery = PhoneAgentMcp.Client(runtimeId, "acp:${provider.id}", provider.name)
    val entry = PhoneAgentMcp.offer(app, agent, client, discovery) { client.isOpen && eligibleProvider() } ?: return servers
    return JsonArray(servers + buildJsonObject {
        put("type", "http")
        put("name", entry.name)
        put("url", entry.url)
        put("headers", JsonArray(entry.headers.map { (key, value) ->
            buildJsonObject { put("name", key); put("value", value) }
        }))
    })
}

private suspend fun AcpChatBackend.agyHasNoPhoneMcp(runtimeId: String, workspace: String): Boolean = try {
    val manager = AgyNativeConfigManager(app)
    listOf(null, workspace).all { scope ->
        val target = AgyNativeConfigTarget(AgyNativeConfigKind.MCP, workspace = scope)
        val snapshot = manager.inspectForRuntime(target, runtimeId)
        val servers = validateNativeAgyConfig(snapshot.kind, snapshot.text)["mcpServers"] as? JsonObject
        servers.orEmpty().none { (name, value) -> hasPhoneMcpBinding(value as JsonObject, name) }
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}

/** HTTP support alone cannot make a user-defined e.g. SSH command a trusted local transport. */
internal fun phoneMcpLocalProvider(provider: AcpProvider, builtIn: AcpProvider?, registered: AcpProvider?): Boolean {
    if (!provider.enabled || !phoneMcpDirectLoopback(provider.environment)) return false
    if (builtIn != null && provider.id == builtIn.id) return provider.command == builtIn.command && provider.environment.isEmpty()
    val base = provider.managedInstallDir?.trimEnd('/')?.takeIf { it.startsWith("/") } ?: return false
    val executable = provider.command.firstOrNull() ?: return false
    return registered?.enabled == true && registered.command == provider.command &&
        registered.environment == provider.environment &&
        registered.managedInstallDir == provider.managedInstallDir &&
        executable.startsWith("$base/") && executable.split('/').none { it == ".." || it == "." }
}
