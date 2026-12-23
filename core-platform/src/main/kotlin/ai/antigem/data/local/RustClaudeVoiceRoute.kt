package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

/** A single Claude login and Bridge for one voice startup, not the global mutable route. */
class RustClaudeVoiceRoute internal constructor(
    val baseUrl: String,
    val isCurrent: () -> Boolean,
    val probeLocalLogin: (suspend () -> Unit)?,
    val authorize: suspend (Request) -> Request,
)

suspend fun captureRustClaudeVoiceRoute(context: Context): RustClaudeVoiceRoute =
    withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val scope = RustPublicServices.sharedBridgeScope()
        val endpoint = AuthPreferences.currentBridgeHttpUrl
        if (AuthPreferences.isRemoteEndpoint()) {
            check(scope.startsWith(RemoteRustCapabilities.SCOPE_PREFIX)) { "Claude voice Bridge is unavailable." }
            val current = {
                AuthPreferences.isRemoteEndpoint() && AuthPreferences.currentBridgeHttpUrl == endpoint &&
                    RustPublicServices.sharedBridgeScope() == scope
            }
            return@withContext RustClaudeVoiceRoute(endpoint, current, null) { request ->
                check(current()) { "Claude voice connection changed." }
                RemoteRustCapabilities.instance.authorize(request, scope, "session-runtime-v2").also {
                    check(current()) { "Claude voice connection changed." }
                }
            }
        }

        val profile = AgentPersistentStorage.configuredProfile(app)
        val runtime = RuntimeEnvironments.current(app)
        val selected = {
            !AuthPreferences.isRemoteEndpoint() &&
                RustPublicServices.sharedBridgeScope() == scope &&
                runCatching { AgentPersistentStorage.configuredProfile(app) == profile }.getOrDefault(false) &&
                RuntimeEnvironments.current(app).identity == runtime.identity
        }
        val host = LocalServerManager.ensureRustHost(app)
        val current = { selected() && LocalServerManager.isCurrentRustHost(host) }
        check(current()) { "Claude voice connection changed." }
        val address = host.baseUrl.toHttpUrl()

        RustClaudeVoiceRoute(
            baseUrl = host.baseUrl,
            isCurrent = current,
            probeLocalLogin = {
                check(current()) { "Claude voice connection changed." }
                val target = RustClaudeRuntime.terminalTarget(app, null, runtime.id)
                check(current() && target.runtime.identity == runtime.identity) { "Claude voice connection changed." }
                val configDir = AgentPersistentStorage.guestAgentDir(
                    app, runtime, AgentPersistentStorage.AgentScope.CLAUDE, profile,
                )
                check(current()) { "Claude voice connection changed." }
                runtime.executeArgv(
                    listOf(target.executable, "auth", "status"),
                    timeoutSeconds = 20,
                    environment = runtime.processEnvironmentDefaults() + ("CLAUDE_CONFIG_DIR" to configDir),
                )
                Unit
            },
            authorize = { request ->
                check(current()) { "Claude voice connection changed." }
                check(request.url.scheme == address.scheme && request.url.host == address.host &&
                    request.url.port == address.port) { "Claude voice request origin changed." }
                request.newBuilder().header(host.authHeaderName, "1")
                    .header("X-Agclio-Persistence-Environment", "shared:$profile").build()
            },
        )
    }
