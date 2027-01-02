package com.agclio.data.local

import android.content.Context
import android.os.Build
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient

/** Requirements are bound before starting the requested command. */
enum class LinuxExecPolicy { AGCLIO_RT, DEFAULT, BURROW, ROOT;
    companion object { val selectable = listOf(AGCLIO_RT, ROOT) }
}

enum class LinuxInstallPhase {
    DOWNLOADING, EXTRACTING, VERIFYING, MAINTAINING, READY, FAILED, CANCELLED;
    val cancellable get() = this in setOf(DOWNLOADING, EXTRACTING, VERIFYING)
    val busy get() = cancellable || this == MAINTAINING
}
data class LinuxInstallStatus(
    val phase: LinuxInstallPhase,
    val percent: Int = 0,
    val error: String? = null,
    val detail: String? = null,
    val downloadedBytes: Long? = null,
    val totalBytes: Long? = null
)

/**
 * Independent Linux rootfs provisioning from pinned OCI or checksum-verified HTTPS archives.
 * Existing PRoot-Distro directories are never modified. No guest code runs during installation.
 * Only catalogued distributions, releases and ARM64 archives are accepted, not arbitrary imports.
 */
object LinuxEnvironmentManager {
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val lock = Any()
    internal val jobs = mutableMapOf<LinuxTerminalRuntime, Job>()
    internal val activeCalls = mutableMapOf<Job, okhttp3.Call>()
    internal val _states = MutableStateFlow<Map<LinuxTerminalRuntime, LinuxInstallStatus>>(emptyMap())
    val states = _states.asStateFlow()
    val dnsStates get() = RuntimeHostClient.dns
    internal val _executorChanges = MutableStateFlow(0L)
    val executorChanges = _executorChanges.asStateFlow()

    internal val http: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectionPool(GitHubNetworkHelper.sharedConnectionPool)
            .dns(GitHubNetworkHelper.ipv4PreferredDns)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .build()
    }
    internal const val MAX_COMPRESSED = 200L * 1024 * 1024
    internal const val MAX_EXPANDED = 2L * 1024 * 1024 * 1024
    internal const val MAX_ENTRIES = 250_000
    /** Bound the persisted bind-source list so a long-lived install stays small. */
    internal const val MAX_RECORDED_BINDS = 64
    /** Status scans are a hint, never a gate; keep them short enough for the
     *  settings inspection timeout on a large workspace. */
    internal const val INSPECTION_LINK_BUDGET_MILLIS = 1_500L

    // Only the existing app project directory is shared, never the entire app
    // HOME, component store or provider credentials. A distinct reserved mount
    // leaves old guest /workspace data and explicit ACP mappings untouched.
    internal const val GUEST_PROJECTS = "/opt/agclio/projects"

    internal val GUEST_PATH = SharedTools.cliHomePath("/root") + ":/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

    data class EnvironmentReport(val state: String, val installedImage: String?, val catalogImage: String,
        val admission: String, val detail: String?, val tickets: List<String>, val identity: String?)

    internal fun base(context: Context) = File(context.filesDir.canonicalFile, "linux-runtimes")
    internal fun location(context: Context, distro: LinuxTerminalRuntime) = File(base(context), distro.container)
    internal fun rootfs(context: Context, distro: LinuxTerminalRuntime) = File(location(context, distro), "rootfs")

    internal fun update(distro: LinuxTerminalRuntime, status: LinuxInstallStatus) = synchronized(lock) {
        _states.value = _states.value + (distro to status)
    }

    enum class ExecutorSwitchStage { RELEASING, WAITING, RECOVERING, CONVERTING }

    /** Read from disk so the UI and separate runtime service share one preference. */
    fun executorPreference(context: Context, distro: LinuxTerminalRuntime): LinuxExecutorPreference =
        executorPreferenceImpl(context, distro)

    fun setExecutorPreference(
        context: Context,
        distro: LinuxTerminalRuntime,
        preference: LinuxExecutorPreference,
        migrateHardlinks: Boolean = false,
        verifiedRoot: RootDiagnosticReport? = null,
    ) = setExecutorPreferenceImpl(context, distro, preference, migrateHardlinks, verifiedRoot = verifiedRoot)

    /**
     * Only after the user confirms stopping sessions and retiring inactive run records.
     * Changing a rootfs hardlink format requires only that distribution's users
     * to release their leases. Never stop the shared backend or other environments.
     */
    suspend fun releaseAndSetExecutorPreference(
        context: Context,
        distro: LinuxTerminalRuntime,
        preference: LinuxExecutorPreference,
        migrateHardlinks: Boolean = false,
        onStage: (ExecutorSwitchStage) -> Unit = {},
        verifiedRoot: RootDiagnosticReport? = null,
    ): Unit = releaseAndSetExecutorPreferenceImpl(
        context, distro, preference, migrateHardlinks, onStage, verifiedRoot = verifiedRoot,
    )

    fun canExecute(context: Context, preference: LinuxExecutorPreference): Boolean =
        canExecutePreferenceImpl(context, preference)

    fun canSelectExecutor(context: Context, distro: LinuxTerminalRuntime, preference: LinuxExecutorPreference): Boolean =
        canSelectExecutorImpl(context, distro, preference)

    fun requiresHardlinkMigration(context: Context, distro: LinuxTerminalRuntime, preference: LinuxExecutorPreference): Boolean =
        requiresHardlinkMigrationImpl(context, distro, preference)

    /** Read one executor/metadata snapshot on the caller's IO dispatcher. */
    fun executorSettingsSnapshot(context: Context, distro: LinuxTerminalRuntime, preference: LinuxExecutorPreference):
        LinuxExecutorSettingsSnapshot = executorSettingsSnapshotImpl(context, distro, preference)

    /** Resolve the configured choice for a new operation; explicit choices never fall back. */
    fun configuredExecutorPolicy(context: Context, distro: LinuxTerminalRuntime): LinuxExecPolicy? =
        selectExecutor(context, distro, executorPreference(context, distro)).executor?.let(LinuxExecutorSelector::policy)

    /** null restores automatic DNS; existing guest-owned configuration is never adopted implicitly. */
    fun setDnsServers(context: Context, distro: LinuxTerminalRuntime, servers: List<String>?): LinuxDnsState =
        dnsState(context, distro, "configure", servers)
    fun refreshDns(context: Context, distro: LinuxTerminalRuntime) = dnsState(context, distro, "prepare")
    fun useGuestDns(context: Context, distro: LinuxTerminalRuntime) = dnsState(context, distro, "guest")
    fun useAndroidHttps(context: Context, distro: LinuxTerminalRuntime) = dnsState(context, distro, "android")
    fun takeOverDns(context: Context, distro: LinuxTerminalRuntime, servers: List<String>? = null) =
        dnsState(context, distro, "takeover", servers)
    fun restoreDns(context: Context, distro: LinuxTerminalRuntime) = dnsState(context, distro, "restore")
    fun unregisterDns(distro: LinuxTerminalRuntime) = RuntimeHostClient.unregisterDns(distro)

    suspend fun inspectNetwork(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy): LinuxNetworkReport =
        inspectNetworkImpl(context, distro, policy)

    /**
     * A fixed, app-managed service directory inside an independent guest.
     * The service can retain its own data without mapping the app HOME or
     * exposing arbitrary guest paths to Android business modules.
     */
    fun serviceDirectory(context: Context, distro: LinuxTerminalRuntime, name: String): File? =
        serviceDirectoryImpl(context, distro, name)

    // Installation is independent of the currently packaged compatibility executor.
    fun canInstall(): Boolean = Build.SUPPORTED_ABIS.contains("arm64-v8a")

    fun supported(context: Context): Boolean =
        canInstall() && RustProcessRuntime.packaged(context) &&
            listOf(LinuxExecutor.AGCLIO_RT, LinuxExecutor.ROOT).any { LinuxTerminalRuntime.isExecutorPackaged(context, it) }

    /** The installed image is independent of the current APK image catalog. */
    fun installedImage(context: Context, distro: LinuxTerminalRuntime): String? =
        installedImageImpl(context, distro)

    fun installed(context: Context, distro: LinuxTerminalRuntime): Boolean =
        !LinuxMaintenanceTransaction.pending(context, distro) && installedImage(context, distro) != null

    private const val IMAGE_SOURCE_PREFS = "linux_image_source_prefs"
    private const val KEY_IMAGE_SOURCE = "preferred_source"

    fun imageSourcePreference(context: Context): LinuxImageSourcePreference {
        val id = context.applicationContext
            .getSharedPreferences(IMAGE_SOURCE_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_IMAGE_SOURCE, null)
        return LinuxImageSourcePreference.fromId(id)
    }

    fun setImageSourcePreference(context: Context, preference: LinuxImageSourcePreference) {
        context.applicationContext
            .getSharedPreferences(IMAGE_SOURCE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_IMAGE_SOURCE, preference.id)
            .apply()
    }

    fun availableImageSources(distro: LinuxTerminalRuntime): List<LinuxImageSourcePreference> =
        LinuxImageSources.availablePreferences(distro)

    fun importLocalArchive(context: Context, distro: LinuxTerminalRuntime, uri: android.net.Uri) =
        importLocalArchiveImpl(context, distro, uri)

    fun start(context: Context, distro: LinuxTerminalRuntime) =
        maintain(context, distro, LinuxMaintenanceOperation.INSTALL)

    fun maintain(context: Context, distro: LinuxTerminalRuntime, operation: LinuxMaintenanceOperation,
        expectedIdentity: String? = null) = maintainImpl(context, distro, operation, expectedIdentity)

    /** Startup only resumes already-authorized, identifiable journal work.
     * Never replays downloads, starts a guest, or clears an uncertain ticket. */
    fun recoverInterruptedOnStartup(context: Context) = recoverInterruptedOnStartupImpl(context)

    fun cancel(distro: LinuxTerminalRuntime) = cancelImpl(distro)

    suspend fun inspectEnvironment(context: Context, distro: LinuxTerminalRuntime): EnvironmentReport =
        inspectEnvironmentImpl(context, distro)

    suspend fun inspectExecutionTickets(context: Context, distro: LinuxTerminalRuntime, names: List<String>): List<String> =
        inspectExecutionTicketsImpl(context, distro, names)

    fun startStdio(
        context: Context, distro: LinuxTerminalRuntime, argv: List<String>,
        redirectErrorStream: Boolean = false, workspace: File? = null,
        policy: LinuxExecPolicy? = null
    ): RuntimeExecutionHandle = RuntimeEnvironments.independentLinux(context, distro, policy, workspace)
        .start(RuntimeLaunchRequest(argv, redirectErrorStream = redirectErrorStream))

    fun canExecute(context: Context, policy: LinuxExecPolicy): Boolean =
        canExecutePolicyImpl(context, policy)

    fun executorAvailability(context: Context, distro: LinuxTerminalRuntime): LinuxExecutorAvailability =
        executorAvailabilityImpl(context, distro)

    /** Choose the environment executor. Full compatibility probes belong to diagnostics. */
    fun selectExecutor(context: Context, distro: LinuxTerminalRuntime,
        preference: LinuxExecutorPreference,
        requirements: LinuxExecutorRequirements = LinuxExecutorRequirements(),
        diagnostics: Boolean = false): LinuxExecutorSelection =
        selectExecutorImpl(context, distro, preference, requirements, diagnostics)
}
