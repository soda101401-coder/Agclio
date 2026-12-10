package ai.antigem.data.local

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Thin facade over [RustManagedDaemon] managing the on-device DeepSeek Harness
 * (`@deepseek-ai/dsh`, `dsh web`) lifecycle and reactive UI/service [status].
 */
object DshLocalRuntime {
    private const val DEFAULT_PORT = 3080
    private const val DEEPSEEK_API_KEY_ENV = "DEEPSEEK_API_KEY"
    const val NPM_PACKAGE = "@deepseek-ai/dsh"

    enum class Phase {
        STOPPED,
        INSTALLING,
        STARTING,
        RUNNING,
        ERROR
    }

    data class Status(
        val phase: Phase = Phase.STOPPED,
        val installed: Boolean = false,
        val binaryPath: String? = null,
        val runtimeId: String? = null,
        val baseUrl: String? = null,
        val authority: String? = null,
        val callbackOrigin: String? = null,
        val port: Int? = null,
        val error: String? = null,
        val recentLogs: List<String> = emptyList()
    ) {
        val isRunning: Boolean get() = phase == Phase.RUNNING && !baseUrl.isNullOrBlank()
    }

    data class RunningSession(
        val baseUrl: String,
        val authority: String,
        val callbackOrigin: String,
        val launchToken: String,
        val port: Int,
        val runtimeId: String
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val daemon = RustManagedDaemon(
        spec = RustManagedDaemon.Spec(
            id = "dsh",
            displayName = "DeepSeek Harness (dsh)",
            cliName = "dsh",
            processLabel = "dsh web",
            npmPackage = NPM_PACKAGE,
            apiPrefix = "/api/local/dsh",
            defaultPort = DEFAULT_PORT,
            strippedEnvKeys = setOf(DEEPSEEK_API_KEY_ENV),
            defaultEnv = { runtime -> mapOf("DSH_HOME" to "${runtime.homePath}/.dsh") },
            buildArgv = { binary, port ->
                listOf(binary, "web", "--host", "127.0.0.1", "--port", port.toString(), "--no-open")
            },
        ),
        onStateChanged = { _status.value = it.toStatus() },
    )

    val bindingRevision = daemon.bindingRevision

    fun isAgentEnabled(context: Context): Boolean =
        !AgentPreferences.hasChosenSync(context) || AgentKind.DSH in AgentPreferences.enabledSync(context)

    fun usesRemoteEndpoint(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences("dsh_prefs", Context.MODE_PRIVATE)
            .getString("remote_base_url", "")
            .orEmpty()
            .isNotBlank()

    fun currentSession(): RunningSession? =
        daemon.currentSession()?.toRunningSession()

    /**
     * Pre-warms local `dsh web` on app launch (matching AGY/Codex/OpenCode):
     * runs only when DSH is enabled, not pointing to a remote endpoint, and `@deepseek-ai/dsh`
     * is already installed in the active runtime. Never triggers npm downloads.
     */
    internal suspend fun prewarmIfInstalled(
        context: Context,
        restart: Boolean = false,
        hostProvider: (suspend () -> RustLocalBridge.Session)? = null,
    ): RunningSession? {
        if (!isAgentEnabled(context) || usesRemoteEndpoint(context)) return null
        return daemon.prewarmIfInstalled(
            context = context,
            preferredPort = DEFAULT_PORT,
            restart = restart,
            hostProvider = hostProvider,
        )?.toRunningSession()
    }

    /** Probes whether `dsh` is installed and syncs running state from the Rust host. */
    suspend fun probe(context: Context): Status =
        daemon.probe(context).toStatus()

    /** Alias for [probe] to keep callers using `refreshInstalled` compatible. */
    suspend fun refreshInstalled(context: Context): Status = probe(context)

    /** Installs or updates `@deepseek-ai/dsh` inside the active Linux/Termux environment. */
    suspend fun install(
        context: Context,
        onProgressLine: suspend (String) -> Unit = {}
    ): Result<String> = daemon.install(context, onProgressLine)

    /**
     * Ensures the Rust-hosted `dsh web` daemon is running on loopback for the current runtime
     * and returns its active [RunningSession] (including the one-time launch token).
     */
    suspend fun ensureStarted(
        context: Context,
        preferredPort: Int = DEFAULT_PORT,
        autoInstallIfMissing: Boolean = false
    ): RunningSession = daemon.ensureStarted(
        context = context,
        preferredPort = preferredPort,
        autoInstallIfMissing = autoInstallIfMissing,
    ).toRunningSession()

    /** Alias for [ensureStarted] to keep callers using `ensureRunning` compatible. */
    suspend fun ensureRunning(
        context: Context,
        preferredPort: Int = DEFAULT_PORT,
        autoInstallIfMissing: Boolean = false
    ): RunningSession = ensureStarted(
        context = context,
        preferredPort = preferredPort,
        autoInstallIfMissing = autoInstallIfMissing,
    )

    /** Stops the Rust-hosted local `dsh web` daemon if running. */
    suspend fun stop(runtimeId: String? = null) = daemon.stop(runtimeId)

    suspend fun restart(context: Context, preferredPort: Int = DEFAULT_PORT): RunningSession =
        daemon.restart(context, preferredPort = preferredPort).toRunningSession()

    private fun RustManagedDaemon.State.toStatus(): Status = Status(
        phase = when (phase) {
            RustManagedDaemon.Phase.STOPPED -> Phase.STOPPED
            RustManagedDaemon.Phase.INSTALLING -> Phase.INSTALLING
            RustManagedDaemon.Phase.STARTING -> Phase.STARTING
            RustManagedDaemon.Phase.RUNNING -> Phase.RUNNING
            RustManagedDaemon.Phase.ERROR -> Phase.ERROR
        },
        installed = installed,
        binaryPath = binaryPath,
        runtimeId = runtimeId,
        baseUrl = baseUrl,
        authority = authority,
        callbackOrigin = callbackOrigin,
        port = port,
        error = error,
        recentLogs = recentLogs,
    )

    private fun RustManagedDaemon.NativeSession.toRunningSession(): RunningSession = RunningSession(
        baseUrl = baseUrl,
        authority = authority,
        callbackOrigin = callbackOrigin,
        launchToken = launchToken,
        port = port,
        runtimeId = runtimeId,
    )
}
