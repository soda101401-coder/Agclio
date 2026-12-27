package ai.antigem.data.remote.services

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyAccounts
import ai.antigem.domain.model.McpServerSpec
import ai.antigem.domain.model.McpServerState
import ai.antigem.domain.model.McpToolInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject

/**
 * Native MCP settings use Rust unary actions. Streaming state and the Android
 * challenge/browser authorization run over framed gRPC-Web JSON without generated protobuf stubs.
 */
class AgyMcpService {
    companion object {
        val instance by lazy { AgyMcpService() }

        private val MCP_STATUS_BY_NUMBER = mapOf(
            0 to "MCP_SERVER_STATUS_UNSPECIFIED",
            1 to "MCP_SERVER_STATUS_PENDING",
            2 to "MCP_SERVER_STATUS_READY",
            3 to "MCP_SERVER_STATUS_ERROR",
            4 to "MCP_SERVER_STATUS_DISABLED_BY_ADMIN",
        )
    }

    suspend fun getMcpServerStates(hubUrl: String = AuthPreferences.currentHubUrl): Result<List<McpServerState>> =
        agyMcpAction(hubUrl, "GetMcpServerStates").mapCatching(::decodeAgyMcpStates)

    private fun mapJsonStates(states: JSONArray?): List<McpServerState> =
        states.mapObjects { it }.mapNotNull { state ->
            val spec = state.optJSONObject("spec") ?: return@mapNotNull null
            val name = spec.protoString("serverName").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val disabled = spec.protoBool("disabled")

            val domainSpec = McpServerSpec(
                serverName = name,
                command = spec.protoString("command"),
                args = spec.protoStringList("args"),
                env = spec.protoStringMap("env"),
                serverUrl = spec.protoString("serverUrl"),
                headers = spec.protoStringMap("headers"),
                disabled = disabled,
                cwd = spec.protoString("cwd"),
            )

            val toolsList = state.optJSONArray("tools").mapObjects { t ->
                McpToolInfo(
                    name = t.protoString("name"),
                    description = t.protoString("description"),
                    inputSchema = t.protoString("jsonSchemaString"),
                )
            }

            McpServerState(
                name = name,
                spec = domainSpec,
                status = state.protoEnumName("status", MCP_STATUS_BY_NUMBER, "MCP_SERVER_STATUS_UNSPECIFIED"),
                error = state.protoString("error").takeIf { it.isNotBlank() },
                tools = toolsList,
                instructions = state.protoString("instructions").takeIf { it.isNotBlank() },
                isEnabled = !disabled,
                oauthAvailable = safeMcpAuthUrl(state.protoString("authUrl")) != null,
                hasAuthToken = state.protoBool("hasAuthToken"),
                needsPluginSignIn = state.protoBool("needsPluginSignIn"),
                toolErrors = state.protoStringList("toolErrors"),
                serverVersion = state.optJSONObject("serverInfo")?.protoString("version")?.takeIf { it.isNotBlank() },
            )
        }

    data class Snapshot(val servers: List<McpServerState>, val loading: Boolean)

    fun subscribe(hubUrl: String = AuthPreferences.currentHubUrl): Flow<Snapshot> =
        boundAgyHubJsonStream(hubUrl, "SubscribeToMcpServerStates", JSONObject())
            .map { Snapshot(mapJsonStates(it.optJSONArray("states")), it.protoBool("isLoading")) }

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
        withAgyHubJsonAccount(hubUrl) { client ->
            val before = origin(hubUrl)
            val native = client.unary("GetMcpServerStates", JSONObject(), requireBody = true)
                .optJSONArray("states").mapObjects { it }
                .singleOrNull { it.optJSONObject("spec")?.protoString("serverName") == serverName }
                ?: error("无法确认 MCP 服务器")
            val url = safeMcpAuthUrl(native.protoString("authUrl")) ?: error("原生服务没有提供安全授权地址")
            check(!native.protoBool("needsPluginSignIn")) { "此插件需通过原生插件登录入口认证" }
            check(origin(hubUrl) == before)
            OAuthAttempt(serverName, url, { runCatching { origin(hubUrl) == before }.getOrDefault(false) }, hubUrl)
        }

    suspend fun completeOAuth(attempt: OAuthAttempt, code: String): Result<Unit> =
        withAgyHubJsonAccount(attempt.hubUrl) { client ->
            val trimmed = code.trim()
            require(trimmed.length in 1..4096 && trimmed.none { it.isWhitespace() || it.isISOControl() } &&
                !trimmed.contains("://")) { "请粘贴官方页面提供的授权码" }
            check(attempt.stillCurrent()) { "授权连接已变化，请重新授权" }
            val state = client.unary("GetMcpServerStates", JSONObject(), requireBody = true)
                .optJSONArray("states").mapObjects { it }
                .singleOrNull { it.optJSONObject("spec")?.protoString("serverName") == attempt.serverName }
                ?: error("MCP 服务器已变化")
            check(safeMcpAuthUrl(state.protoString("authUrl")) == attempt.authUrl &&
                !state.protoBool("needsPluginSignIn") &&
                attempt.stillCurrent()) { "原生授权请求已变化，请重新授权" }
            client.unary(
                method = "CompleteMcpOAuth",
                body = JSONObject()
                    .put("serverName", attempt.serverName)
                    .put("authorizationCode", trimmed),
            )
            check(attempt.stillCurrent())
            Unit
        }

    suspend fun refreshMcpServers(
        hubUrl: String = AuthPreferences.currentHubUrl,
        serverName: String? = null,
        stillCurrent: () -> Boolean = { true },
    ): Result<Unit> = agyMcpAction(hubUrl, "RefreshMcpServers", stillCurrent) {
        serverName?.let { put("serverName", it) }
    }.map { Unit }

    suspend fun toggleMcpServer(
        serverName: String,
        enabled: Boolean,
        hubUrl: String = AuthPreferences.currentHubUrl,
        stillCurrent: () -> Boolean = { true },
    ): Result<Unit> = agyMcpAction(hubUrl, "ToggleMcpServer", stillCurrent) {
        put("serverName", serverName)
        put("enabled", enabled)
    }.map { Unit }
}
