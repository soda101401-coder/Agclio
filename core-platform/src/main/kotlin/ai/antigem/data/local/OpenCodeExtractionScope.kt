package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import okhttp3.Request
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One background extraction admission. Never resolve a new profile or runtime
 * after reading a completed turn; even an explicitly enabled extractor is not
 * permission to send that turn using a different native account.
 */
class OpenCodeExtractionScope private constructor(
    private val app: Context,
    val storageScope: String,
    private val runtime: RuntimeEnvironment,
    private val owner: Owner,
) {
    private data class Owner(
        val profile: String,
        val runtime: RuntimeEnvironmentIdentity,
        val installation: String,
        val executorRevision: Long,
        val environmentSelection: String,
        val remote: Boolean,
        val bridge: String,
        val hub: String,
        val tunnel: Boolean,
        val authHeader: String,
        val edge: Pair<String, String>?,
    )

    val profile: String get() = owner.profile
    val runtimeId: String get() = owner.runtime.id

    fun requireCurrent() {
        val current = runCatching {
            snapshot(app, RuntimeEnvironments.current(app)) == owner &&
                RustPublicServices.isPersistenceScopeCurrent(storageScope)
        }.getOrDefault(false)
        if (!current) throw IOException("OpenCode 记忆提炼所属环境或账号已切换")
    }

    /** Validate the exact route, not merely the selection before its resolver. */
    fun requireMemoryRoute(request: Request) {
        requireCurrent()
        if (!owner.remote &&
            request.header("X-Agclio-Persistence-Environment") != "shared:$profile") {
            throw IOException("记忆请求所属账号已切换")
        }
    }

    /** Remote memory may still be backed by a local, independently opted-in
     * OpenCode extractor. Pin the original connection headers, never use
     * credentials looked up again after the memory request was prepared. */
    fun authenticateUnroutedMemory(request: Request): Request {
        requireCurrent()
        check(owner.remote) { "Shared memory request has no scoped local route" }
        val builder = request.newBuilder().header(owner.authHeader, "true")
        owner.edge?.let { (name, value) -> builder.header(name, value) }
        return builder.build().also { requireCurrent() }
    }

    suspend fun <T> withRuntime(action: suspend (RuntimeEnvironment) -> T): T =
        RuntimeEnvironments.withUse(runtime) {
            requireCurrent()
            action(runtime).also { requireCurrent() }
        }

    /** The platform's existing supervised launch, with an explicit storage
     * profile (thus no degraded private-rootfs fallback) and a last-moment
     * fence before the native supervisor starts the child. */
    suspend fun execute(argv: List<String>, environment: Map<String, String>): LocalCommandResult =
        withContext(Dispatchers.IO) {
            requireCurrent()
            val started = System.nanoTime()
            val request = RuntimeLaunchRequest(argv, runtime.homePath, environment,
                redirectErrorStream = true, storageProfile = profile)
            val process = runtime.startOwned(app, request, beforeLaunch = ::requireCurrent)
            collectRuntimeCommand(process, started, 45, trimOutput = true, maxOutputBytes = 512 * 1024) {
                requireCurrent()
            }.also { requireCurrent() }
        }

    /** Platform-only one-shot invocation of the actual installed OpenCode binary. */
    suspend fun executeModel(model: String, prompt: String): LocalCommandResult = withRuntime { runtime ->
        require(model.isNotBlank() && model.length <= 120 && model.all { it.isLetterOrDigit() || it in "-_." })
        require(prompt.isNotBlank() && prompt.toByteArray(Charsets.UTF_8).size <= 64 * 1024 && '\u0000' !in prompt)
        val home = runtime.homePath
        val executable = RuntimeEnvironments.resolveManagedCli(runtime, "opencode")
            ?: runCatching { runtime.resolveExecutable("opencode", home) }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: runtime.resolveExecutable("$home/.opencode/bin/opencode", home)
        val env = AgentPersistentStorage.guestXdgEnvironment(app, runtime, profile) +
            mapOf("OPENCODE_DISABLE_AUTOUPDATE" to "1") +
            if (AgentPersistentStorage.hostOpenCodeConfigDir(app, profile).resolve("opencode.json").isFile)
                mapOf("OPENCODE_CONFIG" to AgentPersistentStorage.guestOpenCodeConfigFile(app, runtime, profile))
            else emptyMap()
        execute(listOf(executable, "run", "--model", "opencode/$model", prompt), env)
    }

    companion object {
        private fun snapshot(app: Context, runtime: RuntimeEnvironment): Owner {
            // Normal Agent selection is an independent Linux environment; the
            // separate legacy Termux terminal is not selected as an Agent host.
            val distro = checkNotNull(RuntimeEnvironments.independentDistro(runtime))
            check(runtime.isInstalled && !LinuxMaintenanceTransaction.pending(app, distro))
            val install = checkNotNull(LinuxMaintenanceTransaction.environmentIdentity(app, distro))
            val profile = AgentPersistentStorage.configuredProfile(app)
            return Owner(profile, runtime.identity, install, LinuxEnvironmentManager.executorChanges.value,
                AuthPreferences.getInstance(app).getEnvironmentTypeSync(),
                AuthPreferences.isRemoteEndpoint(), AuthPreferences.currentBridgeHttpUrl.trimEnd('/'),
                AuthPreferences.currentHubUrl, AuthPreferences.currentRemoteTunnel,
                AuthPreferences.currentFramedHeader, AuthPreferences.edgeHeader())
        }

        /** No CLI, bridge startup, or network access is performed at admission. */
        fun capture(context: Context, storageScope: String): OpenCodeExtractionScope? = runCatching {
            val app = context.applicationContext
            val runtime = RuntimeEnvironments.current(app)
            val owner = snapshot(app, runtime)
            if (storageScope.startsWith("shared-local:")) {
                check(storageScope == "shared-local:${owner.bridge}:${owner.profile}")
            }
            OpenCodeExtractionScope(app, storageScope, runtime, owner).also { it.requireCurrent() }
        }.getOrNull()
    }
}
