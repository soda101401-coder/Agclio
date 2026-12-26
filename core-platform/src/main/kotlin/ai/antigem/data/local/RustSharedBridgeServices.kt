package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import okhttp3.Request
import java.io.IOException

private val remoteConnectionObserver = CoroutineScope(SupervisorJob() + Dispatchers.IO)

fun observeRemoteRustConnection(context: Context) {
    val auth = AuthPreferences.getInstance(context)
    remoteConnectionObserver.launch {
        combine(auth.observeBridgeEndpoints(), auth.observeRemoteMode(), auth.observeRemoteRequestHeaders()) {
            _, _, _ -> Unit
        }.collect { RemoteRustCapabilities.instance.prewarm() }
    }
}

/** Only these shared service clients opt in to remote routing. Protocol codecs stay local. */
fun RustPublicServices.sharedBridgeScope(): String =
    RemoteRustCapabilities.instance.scope() ?: sharedMemoryScope()

fun RustPublicServices.localSharedBridgeScope(capability: String): String? {
    if (!hasActiveCapability(capability)) return null
    return sharedMemoryScope().takeIf { !AuthPreferences.isRemoteEndpoint() }
}

fun RustPublicServices.canAttemptSharedBridge(scope: String, capability: String): Boolean =
    if (scope.startsWith(RemoteRustCapabilities.SCOPE_PREFIX)) {
        RemoteRustCapabilities.instance.canAttempt(scope, capability)
    } else {
        isPersistenceScopeCurrent(scope) && hasActiveCapability(capability)
    }

fun RustPublicServices.hasSharedBridgeCapability(capability: String): Boolean =
    if (AuthPreferences.isRemoteEndpoint()) RemoteRustCapabilities.instance.hasCapability(capability)
    else hasActiveCapability(capability)

suspend fun RustPublicServices.routeSharedBridge(request: Request, scope: String, capability: String): Request {
    route(request)?.let { return it }
    if (!scope.startsWith(RemoteRustCapabilities.SCOPE_PREFIX)) {
        throw IOException("Rust Bridge 已切换或服务不可用。")
    }
    return RemoteRustCapabilities.instance.authorize(request, scope, capability)
}

/** Called by the SSH owner when the configured Bridge forward becomes ready. */
fun bindRemoteRustBridgeTunnel(owner: Any, port: Int, isCurrent: () -> Boolean) {
    val current = RemoteRustCapabilities.tunnel
    if (current == null || current.owner !== owner || current.port != port) {
        RemoteRustCapabilities.tunnel = RemoteRustCapabilities.Tunnel(owner, port, isCurrent)
    }
    RemoteRustCapabilities.instance.prewarm()
}

/** The selected persistence profile must belong to the exact local MCP Hub. */
fun RustPublicServices.currentAgyMcpProfile(runtimeId: String): String? {
    val context = app ?: return null
    if (AuthPreferences.isRemoteEndpoint() || RuntimeEnvironments.current(context).id != runtimeId) return null
    return AgentPersistentStorage.configuredProfile(context)
}

fun LocalServerManager.AgyHubRpcBinding.agyMcpAccountIdentity(): String? = accountIdentity
