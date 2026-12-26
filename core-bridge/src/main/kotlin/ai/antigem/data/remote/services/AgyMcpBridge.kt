package ai.antigem.data.remote.services

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.agyMcpAccountIdentity
import ai.antigem.data.local.currentAgyMcpProfile
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyAccounts
import ai.antigem.data.remote.AgyBridgeService
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionKey
import ai.antigem.domain.model.McpServerSpec
import ai.antigem.domain.model.McpServerState
import ai.antigem.domain.model.McpToolInfo
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Settings transport only. Rust dispatches each unary operation to the bound native Hub. */
internal suspend fun agyMcpAction(
    hubUrl: String,
    action: String,
    stillCurrent: () -> Boolean = { true },
    request: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
): Result<JsonObject> = try {
    check(stillCurrent() && hubUrl == AuthPreferences.currentHubUrl) { "AGY Hub 已切换，请刷新。" }
    val bridge = AuthPreferences.currentBridgeHttpUrl
    val scope = RustPublicServices.sharedBridgeScope()
    val revision = AgyAccounts.executionGeneration
    val framedHeader = AuthPreferences.currentFramedHeader
    val edge = AuthPreferences.edgeHeader()
    val remote = AuthPreferences.isRemoteEndpoint()
    val pinned = if (remote) null else AgyHubPinnedOperation.capture()
    val local = pinned?.binding
    val remoteHub = if (remote) {
        check(RemoteServerManager.usesManagedRustAgy()) { "远端未提供 Rust AGY MCP 接口。" }
        checkNotNull(AgyBridgeService.instance.currentRemoteHubBinding()) { "远端 AGY Hub 尚未就绪。" }
    } else null
    val generation = checkNotNull(local?.generation ?: remoteHub?.generation)
    val runtime = local?.runtimeId
    val profile = if (runtime != null) checkNotNull(RustPublicServices.currentAgyMcpProfile(runtime)) else "default"
    val signedIn = local?.loggedIn ?: remoteHub?.auth?.loggedIn
    val account = when (signedIn) {
        false -> "signed-out"
        true -> checkNotNull(local?.agyMcpAccountIdentity() ?: remoteHub?.auth?.accountIdentity) { "AGY 账户未确认。" }
        null -> error("AGY 账户未确认。")
    }
    fun requireOwner() {
        pinned?.verifyWorkspaceScope()
        check(stillCurrent() && hubUrl == AuthPreferences.currentHubUrl &&
            bridge == AuthPreferences.currentBridgeHttpUrl && scope == RustPublicServices.sharedBridgeScope() &&
            remote == AuthPreferences.isRemoteEndpoint() && revision == AgyAccounts.executionGeneration &&
            framedHeader == AuthPreferences.currentFramedHeader && edge == AuthPreferences.edgeHeader() &&
            (runtime == null || RustPublicServices.currentAgyMcpProfile(runtime) == profile) &&
            (remoteHub == null || AgyBridgeService.instance.isCurrentRemoteHubBinding(remoteHub, strictAccount = true))) {
            "AGY Hub 或账户已切换，请刷新核对。"
        }
    }
    val client = AgclioSessionClient(baseUrlProvider = { bridge }, requestAuthorizer = { original ->
        requireOwner()
        val routed = if (local == null) original else original.newBuilder().tag(
            RustPublicServices.ExistingSessionHost::class.java,
            RustPublicServices.ExistingSessionHost(local.hostGeneration),
        ).build()
        RustPublicServices.routeSharedBridge(routed, scope, AgclioSessionClient.CAPABILITY).also { requireOwner() }
    })
    val params = buildJsonObject {
        request()
        put("generation", generation)
        put("expectedAccount", account)
    }
    val receipt = client.nativeAction(SessionKey(profile, ProviderId.AGY, "provider-defaults"), action, params,
        runtimeId = runtime, prepareHostTransport = false,
        mayDispatch = { requireOwner(); true }).getOrThrow()
    requireOwner()
    Result.success(receipt as? JsonObject ?: error("原生 AGY MCP 回执无效。"))
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}

internal fun safeMcpAuthUrl(value: String): String? {
    if (value.length !in 1..8192) return null
    val uri = value.toHttpUrlOrNull() ?: return null
    return value.takeIf { uri.isHttps && uri.username.isEmpty() && uri.password.isEmpty() }
}

internal fun decodeAgyMcpStates(result: JsonObject): List<McpServerState> {
    // An empty native protobuf message encodes the empty repeated field as {}.
    val states = result["states"]?.let { it as? JsonArray ?: error("原生 MCP 服务器列表无效。") }.orEmpty()
    val statuses = listOf("UNSPECIFIED", "PENDING", "READY", "ERROR", "DISABLED_BY_ADMIN")
    return states.mapNotNull { item ->
        val state = item as? JsonObject ?: error("原生 MCP 服务器状态无效。")
        val spec = state["spec"] as? JsonObject ?: return@mapNotNull null
        val name = spec.text("serverName").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val disabled = spec.flag("disabled")
        val status = state["status"] as? JsonPrimitive
        val statusName = status?.takeIf { it.isString }?.content
            ?: "MCP_SERVER_STATUS_${statuses.getOrElse(status?.intOrNull ?: 0) { statuses.first() }}"
        McpServerState(
            name = name,
            spec = McpServerSpec(serverName = name, command = spec.text("command"), args = spec.strings("args"),
                env = spec.stringsMap("env"), serverUrl = spec.text("serverUrl"), headers = spec.stringsMap("headers"),
                disabled = disabled, cwd = spec.text("cwd")),
            status = statusName,
            error = state.text("error").takeIf { it.isNotBlank() },
            tools = (state["tools"] as? JsonArray).orEmpty().map { entry ->
                val tool = entry as? JsonObject ?: error("原生 MCP 工具回执无效。")
                McpToolInfo(tool.text("name"), tool.text("description"), tool.text("jsonSchemaString"))
            },
            instructions = state.text("instructions").takeIf { it.isNotBlank() },
            isEnabled = !disabled,
            oauthAvailable = safeMcpAuthUrl(state.text("authUrl")) != null,
            hasAuthToken = state.flag("hasAuthToken"),
            needsPluginSignIn = state.flag("needsPluginSignIn"),
            toolErrors = state.strings("toolErrors"),
            serverVersion = (state["serverInfo"] as? JsonObject)?.text("version")?.takeIf { it.isNotBlank() },
        )
    }
}

private fun JsonObject.text(field: String) = (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
private fun JsonObject.flag(field: String) = (get(field) as? JsonPrimitive)?.booleanOrNull ?: false
private fun JsonObject.strings(field: String) = (get(field) as? JsonArray).orEmpty().mapNotNull {
    (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content
}
private fun JsonObject.stringsMap(field: String) = (get(field) as? JsonObject).orEmpty().mapNotNull { (key, token) ->
    (token as? JsonPrimitive)?.takeIf { it.isString }?.let { key to it.content }
}.toMap()
