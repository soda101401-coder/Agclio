package ai.antigem.data.remote.services

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.McpServerSpec
import ai.antigem.domain.model.McpServerState
import ai.antigem.domain.model.McpToolInfo
import exa.language_server_pb.GetMcpServerStatesRequest
import exa.language_server_pb.RefreshMcpServersRequest
import exa.language_server_pb.ToggleMcpServerRequest
import exa.language_server_pb.SubscribeToMcpServerStatesRequest
import exa.language_server_pb.CompleteMcpOAuthRequest
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.remote.AgyAccounts
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Dedicated RPC service for Model Context Protocol (MCP) server states, refreshing, and toggling.
 * Uses typed Square Wire AgyLanguageService gRPC client.
 */
class AgyMcpService {
    companion object {
        private const val TAG = "AgyMcpService"
        val instance by lazy { AgyMcpService() }
    }

    suspend fun getMcpServerStates(hubUrl: String = AuthPreferences.currentHubUrl): Result<List<McpServerState>> = withAgyHubAccount(hubUrl) { client ->
        val res = client.GetMcpServerStates().execute(GetMcpServerStatesRequest())
        mapStates(res.states)
    }

    private fun mapStates(states: List<exa.language_server_pb.McpServerState>): List<McpServerState> =
        states.mapNotNull { state ->
                val spec = state.spec
                val name = spec?.server_name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val envMap = spec?.env ?: emptyMap()
                val headersMap = spec?.headers ?: emptyMap()
                val disabled = spec?.disabled ?: false

                val domainSpec = McpServerSpec(
                    serverName = name,
                    command = spec?.command ?: "",
                    args = spec?.args ?: emptyList(),
                    env = envMap,
                    serverUrl = spec?.server_url ?: "",
                    headers = headersMap,
                    disabled = disabled,
                    cwd = spec?.cwd ?: ""
                )

                val toolsList = state.tools.map { t ->
                    McpToolInfo(
                        name = t.name,
                        description = t.description,
                        inputSchema = t.json_schema_string
                    )
                }

                McpServerState(
                    name = name,
                    spec = domainSpec,
                    status = state.status.name,
                    error = state.error.takeIf { it.isNotBlank() },
                    tools = toolsList,
                    instructions = state.instructions.takeIf { it.isNotBlank() },
                    isEnabled = !disabled,
                    oauthAvailable = safeAuthUrl(state.auth_url) != null,
                    hasAuthToken = state.has_auth_token,
                    needsPluginSignIn = state.needs_plugin_sign_in,
                    toolErrors = state.tool_errors,
                    serverVersion = state.server_info?.version?.takeIf { it.isNotBlank() }
                )
            }

    data class Snapshot(val servers: List<McpServerState>, val loading: Boolean)

    fun subscribe(hubUrl: String = AuthPreferences.currentHubUrl): Flow<Snapshot> =
        boundAgyHubStream(hubUrl, SubscribeToMcpServerStatesRequest()) { it.SubscribeToMcpServerStates() }
            .map { Snapshot(mapStates(it.states), it.is_loading) }

    private fun safeAuthUrl(value: String): String? {
        if (value.length !in 1..8192) return null
        val uri = value.toHttpUrlOrNull() ?: return null
        return value.takeIf { uri.isHttps && uri.username.isEmpty() && uri.password.isEmpty() }
    }

    // The code belongs to a specific native authorization challenge and
    // current account. No generated toString containing URL/CSRF information.
    private data class Origin(val hub: String, val bridge: String, val rust: Boolean,
        val hostGeneration: String?, val generation: Long?, val accountRevision: Long,
        val executionRevision: Long, val framedHeader: String)
    private fun origin(hubUrl: String): Origin {
        check(hubUrl == AuthPreferences.currentHubUrl)
        val rust = LocalServerManager.ownsAgyHub()
        val binding = LocalServerManager.currentAgyHubRpcBinding()
        check(!rust || binding != null)
        return Origin(hubUrl, AuthPreferences.currentBridgeHttpUrl, rust,
            binding?.hostGeneration, binding?.generation, LocalServerManager.agyHubPreviewStatus.value.accountRevision,
            AgyAccounts.executionGeneration, AuthPreferences.currentFramedHeader)
    }

    class OAuthAttempt internal constructor(val serverName: String, val authUrl: String,
        internal val stillCurrent: () -> Boolean, internal val hubUrl: String)

    suspend fun prepareOAuth(serverName: String, hubUrl: String = AuthPreferences.currentHubUrl): Result<OAuthAttempt> =
        withAgyHubAccount(hubUrl) { client ->
            val before = origin(hubUrl)
            val native = client.GetMcpServerStates().execute(GetMcpServerStatesRequest()).states
                .singleOrNull { it.spec?.server_name == serverName }
                ?: error("无法确认 MCP 服务器")
            val url = safeAuthUrl(native.auth_url) ?: error("原生服务没有提供安全授权地址")
            check(!native.needs_plugin_sign_in) { "此插件需通过原生插件登录入口认证" }
            check(origin(hubUrl) == before)
            OAuthAttempt(serverName, url, { runCatching { origin(hubUrl) == before }.getOrDefault(false) }, hubUrl)
        }

    suspend fun completeOAuth(attempt: OAuthAttempt, code: String): Result<Unit> =
        withAgyHubAccount(attempt.hubUrl) { client ->
            val trimmed = code.trim()
            require(trimmed.length in 1..4096 && trimmed.none { it.isWhitespace() || it.isISOControl() } &&
                !trimmed.contains("://")) { "请粘贴官方页面提供的授权码" }
            check(attempt.stillCurrent()) { "授权连接已变化，请重新授权" }
            val state = client.GetMcpServerStates().execute(GetMcpServerStatesRequest()).states
                .singleOrNull { it.spec?.server_name == attempt.serverName }
                ?: error("MCP 服务器已变化")
            check(safeAuthUrl(state.auth_url) == attempt.authUrl && !state.needs_plugin_sign_in &&
                attempt.stillCurrent()) { "原生授权请求已变化，请重新授权" }
            client.CompleteMcpOAuth().execute(CompleteMcpOAuthRequest(
                server_name = attempt.serverName, authorization_code = trimmed))
            check(attempt.stillCurrent())
            Unit
        }

    suspend fun refreshMcpServers(hubUrl: String = AuthPreferences.currentHubUrl): Result<Unit> = withAgyHubAccount(hubUrl) { client ->
        client.RefreshMcpServers().execute(RefreshMcpServersRequest())
        Unit
    }

    suspend fun toggleMcpServer(serverName: String, enabled: Boolean, hubUrl: String = AuthPreferences.currentHubUrl): Result<Unit> = withAgyHubAccount(hubUrl) { client ->
        val req = ToggleMcpServerRequest(
            server_name = serverName,
            enabled = enabled
        )
        client.ToggleMcpServer().execute(req)
        Unit
    }
}
