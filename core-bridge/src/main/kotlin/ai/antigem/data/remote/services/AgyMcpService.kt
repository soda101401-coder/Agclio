package ai.antigem.data.remote.services

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyBridgeService
import ai.antigem.data.remote.core.AgyOkHttpClient
import com.squareup.wire.GrpcClient
import exa.language_server_pb.GrpcLanguageServerServiceClient
import exa.language_server_pb.LanguageServerServiceClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Protocol
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import ai.antigem.domain.model.McpServerSpec
import ai.antigem.domain.model.McpServerState
import ai.antigem.domain.model.McpToolInfo
import exa.language_server_pb.GetMcpServerStatesRequest
import exa.language_server_pb.RefreshMcpServersRequest
import exa.language_server_pb.ToggleMcpServerRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Dedicated RPC service for Model Context Protocol (MCP) server states, refreshing, and toggling.
 * Uses typed Square Wire AgyLanguageService gRPC client.
 */
class AgyMcpService {
    companion object {
        private const val TAG = "AgyMcpService"
        val instance by lazy { AgyMcpService() }
    }

    private fun endpoint(value: String) =
        (if (value.contains("://")) value else "http://$value").trimEnd('/').toHttpUrl()

    /** MCP RPCs are for the selected Hub only, never for an ACP process.
     * Bind URL, bridge status token and headers per operation; the shared lazy
     * language service retains its original base URL after endpoint switches.
     */
    private suspend fun <T> withHub(hubUrl: String, block: (LanguageServerServiceClient) -> T): Result<T> =
        withContext(Dispatchers.IO) {
            try {
                val hub = endpoint(hubUrl)
                require(hub.username.isEmpty() && hub.password.isEmpty() && hub.query == null && hub.fragment == null)
                val bridge = AuthPreferences.currentBridgeHttpUrl
                val framed = AuthPreferences.currentFramedHeader
                val edge = AuthPreferences.edgeHeader()
                fun verify() {
                    check(endpoint(AuthPreferences.currentHubUrl) == hub &&
                        AuthPreferences.currentBridgeHttpUrl == bridge &&
                        AuthPreferences.currentFramedHeader == framed &&
                        AuthPreferences.edgeHeader() == edge) { "Hub 连接已改变，请重新读取。" }
                }
                verify()
                val status = AgyBridgeService.instance.fetchServerStatus(bridge)
                verify()
                val token = status?.csrfToken?.takeIf { it.isNotBlank() }
                    ?: error("无法确认当前 Hub 的认证状态。")
                val builder = AgyOkHttpClient.client.newBuilder()
                    .protocols(if (hub.isHttps) listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
                        else listOf(Protocol.H2_PRIOR_KNOWLEDGE))
                    .followRedirects(false).followSslRedirects(false)
                    .retryOnConnectionFailure(false).callTimeout(25, TimeUnit.SECONDS)
                builder.interceptors().clear()
                builder.addInterceptor { chain ->
                    verify()
                    val request = chain.request()
                    check(request.url.scheme == hub.scheme && request.url.host == hub.host &&
                        request.url.port == hub.port) { "Hub RPC 目标不一致。" }
                    val bound = request.newBuilder().header("User-Agent", "antiGem-Android-Native")
                        .header("X-Grpc-Web", "1").header(framed, token)
                    edge?.let { (name, value) -> bound.header(name, value) }
                    chain.proceed(bound.build())
                }
                val client = GrpcLanguageServerServiceClient(GrpcClient.Builder().client(builder.build())
                    .baseUrl(hub.toString().trimEnd('/')).build())
                val result = block(client)
                verify()
                Result.success(result)
            } catch (cancelled: CancellationException) { throw cancelled }
              catch (failure: Exception) { Result.failure(IllegalStateException("Hub MCP 请求未获确认。", failure)) }
        }

    suspend fun getMcpServerStates(hubUrl: String = AuthPreferences.currentHubUrl): Result<List<McpServerState>> = withHub(hubUrl) { client ->
        val res = client.GetMcpServerStates().execute(GetMcpServerStatesRequest())
            res.states.map { state ->
                val spec = state.spec
                val name = spec?.server_name?.takeIf { it.isNotBlank() } ?: "mcp_server"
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
                    isEnabled = !disabled
                )
            }
    }

    suspend fun refreshMcpServers(hubUrl: String = AuthPreferences.currentHubUrl): Result<Unit> = withHub(hubUrl) { client ->
        client.RefreshMcpServers().execute(RefreshMcpServersRequest())
        Unit
    }

    suspend fun toggleMcpServer(serverName: String, enabled: Boolean, hubUrl: String = AuthPreferences.currentHubUrl): Result<Unit> = withHub(hubUrl) { client ->
        val req = ToggleMcpServerRequest(
            server_name = serverName,
            enabled = enabled
        )
        client.ToggleMcpServer().execute(req)
        Unit
    }
}
