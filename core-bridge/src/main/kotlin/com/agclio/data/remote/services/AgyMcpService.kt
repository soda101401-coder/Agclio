package com.agclio.data.remote.services

import com.agclio.data.local.LocalServerManager
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AgyAccounts
import com.agclio.domain.model.McpServerSpec
import com.agclio.domain.model.McpServerState
import com.agclio.domain.model.McpToolInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject

/**
 * Native MCP settings and managed OAuth challenge/receipt use Rust. The APP opens the authorized browser URL;
 * native live streaming and explicitly unmanaged remote Hubs retain their original transport.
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

    suspend fun getMcpServerStates(
        hubUrl: String = AuthPreferences.currentHubUrl,
        stillCurrent: () -> Boolean = { true },
    ): Result<List<McpServerState>> =
        agyMcpAction(hubUrl, "GetMcpServerStates", stillCurrent).mapCatching(::decodeAgyMcpStates)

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
        internal val stillCurrent: () -> Boolean, internal val hubUrl: String, internal val owner: AgyMcpOwner? = null)

    suspend fun prepareOAuth(serverName: String, hubUrl: String = AuthPreferences.currentHubUrl): Result<OAuthAttempt> =
        if (AuthPreferences.isRemoteEndpoint() && !com.agclio.data.remote.RemoteServerManager.usesManagedRustAgy())
            legacyPrepareOAuth(serverName, hubUrl)
        else try {
            val owner = captureAgyMcpOwner(hubUrl) { true }
            val receipt = agyMcpOwnedAction(owner, "PrepareMcpOAuth") { put("serverName", serverName) }.getOrThrow()
            val url = safeMcpAuthUrl((receipt["authUrl"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty())
                ?: error("原生服务没有提供安全授权地址")
            Result.success(OAuthAttempt(serverName, url, { runCatching { owner.requireCurrent() }.isSuccess }, hubUrl, owner))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { Result.failure(failure) }

    private suspend fun legacyPrepareOAuth(serverName: String, hubUrl: String): Result<OAuthAttempt> =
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

    suspend fun completeOAuth(attempt: OAuthAttempt, code: String): Result<Unit> {
        val owner = attempt.owner ?: return legacyCompleteOAuth(attempt, code)
        return try {
            val trimmed = code.trim()
            require(trimmed.length in 1..4096 && trimmed.none { it.isWhitespace() || it.isISOControl() } &&
                !trimmed.contains("://")) { "请粘贴官方页面提供的授权码" }
            owner.requireCurrent()
            agyMcpOwnedAction(owner, "CompleteMcpOAuth") {
                put("serverName", attempt.serverName)
                put("expectedAuthUrl", attempt.authUrl)
                put("authorizationCode", trimmed)
            }.getOrThrow()
            owner.requireCurrent()
            Result.success(Unit)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { Result.failure(failure) }
    }

    private suspend fun legacyCompleteOAuth(attempt: OAuthAttempt, code: String): Result<Unit> =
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

    /** Unified native edit: one Rust-owned storage and reload transaction.
     * Explicit legacy remote Hubs retain the original raw-file protocol. */
    suspend fun editConfig(
        operation: String,
        serverName: String,
        value: JSONObject? = null,
        expectedContent: String? = null,
        enabled: Boolean? = null,
        hubUrl: String = AuthPreferences.currentHubUrl,
        stillCurrent: () -> Boolean = { true },
        requireLiveOwner: Boolean = false,
    ): Result<Unit> = try {
        check(stillCurrent() && hubUrl == AuthPreferences.currentHubUrl)
        if (AuthPreferences.isRemoteEndpoint() &&
            !com.agclio.data.remote.RemoteServerManager.usesManagedRustAgy()) {
            // Legacy raw configuration writers have no typed-edit route.
            if (operation == "toggle") {
                toggleMcpServer(serverName, checkNotNull(enabled), hubUrl, stillCurrent).getOrThrow()
            } else {
                val raw = checkNotNull(com.agclio.data.daemon.IdeApiClient.getMcpConfig(stillCurrent))
                check(expectedContent == null || raw == expectedContent) { "原生 MCP 配置已变化，请刷新。" }
                val config = JSONObject(raw)
                val rows = config.optJSONObject("mcpServers") ?: JSONObject().also { config.put("mcpServers", it) }
                when (operation) {
                    "set" -> rows.put(serverName, checkNotNull(value))
                    "remove" -> { check(rows.has(serverName)); rows.remove(serverName) }
                    else -> error("未知原生 MCP 配置操作")
                }
                com.agclio.data.daemon.IdeApiClient.saveMcpConfig(config.toString(), raw, stillCurrent)
                refreshMcpServers(hubUrl, stillCurrent = stillCurrent).getOrThrow()
            }
        } else {
            val owner = try {
                captureAgyMcpOwner(hubUrl, stillCurrent)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (operation == "toggle" || requireLiveOwner) throw failure else null }
            val guard = { stillCurrent() && (owner == null || runCatching { owner.requireCurrent() }.isSuccess) }
            val intent = JSONObject().put("operation", operation).put("serverName", serverName)
            if (requireLiveOwner) intent.put("requireLiveOwner", true)
            value?.let { intent.put("value", it) }
            enabled?.let { intent.put("enabled", it) }
            expectedContent?.let { intent.put("expectedContent", it) }
            owner?.let { intent.put("hubOwner", it.asJson()) }
            com.agclio.data.daemon.IdeApiClient.editMcpConfig(intent, guard)
        }
        Result.success(Unit)
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (failure: Exception) { Result.failure(failure) }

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
