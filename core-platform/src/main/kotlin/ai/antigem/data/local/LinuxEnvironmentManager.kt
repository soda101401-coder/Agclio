package ai.antigem.data.local

import android.content.Context
import android.os.Build
import android.system.Os
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject
import java.util.zip.GZIPInputStream
import org.tukaani.xz.XZInputStream

/** Requirements are bound before starting the requested command. */
enum class LinuxExecPolicy { DEFAULT, KERNEL_EXEC, BURROW }

enum class LinuxInstallPhase {
    DOWNLOADING, EXTRACTING, VERIFYING, MAINTAINING, READY, FAILED, CANCELLED;
    val cancellable get() = this in setOf(DOWNLOADING, EXTRACTING, VERIFYING)
    val busy get() = cancellable || this == MAINTAINING
}
data class LinuxInstallStatus(val phase: LinuxInstallPhase, val percent: Int = 0, val error: String? = null,
    val detail: String? = null)

/**
 * Independent Linux rootfs provisioning from pinned OCI or checksum-verified HTTPS archives.
 * Existing PRoot-Distro directories are never modified. No guest code runs during installation.
 * Only catalogued distributions, releases and ARM64 archives are accepted, not arbitrary imports.
 */
object LinuxEnvironmentManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val jobs = mutableMapOf<LinuxTerminalRuntime, Job>()
    private val activeCalls = mutableMapOf<Job, okhttp3.Call>()
    private val _states = MutableStateFlow<Map<LinuxTerminalRuntime, LinuxInstallStatus>>(emptyMap())
    val states = _states.asStateFlow()
    val dnsStates get() = RuntimeHostClient.dns
    private val _executorChanges = MutableStateFlow(0L)
    internal val executorChanges = _executorChanges.asStateFlow()

    private fun executorPreferenceFile(context: Context, distro: LinuxTerminalRuntime) =
        File(context.filesDir, "linux-executors/" + distro.container)

    /** Read from disk so the UI and separate runtime service share one preference. */
    fun executorPreference(context: Context, distro: LinuxTerminalRuntime): LinuxExecutorPreference {
        val file = executorPreferenceFile(context, distro)
        if (!file.exists()) {
            return if (canExecute(context, LinuxExecPolicy.DEFAULT)) LinuxExecutorPreference.CREST
            else LinuxExecutorPreference.AUTO
        }
        return LinuxExecutorPreference.valueOf(file.readText().trim())
    }

    fun setExecutorPreference(
        context: Context,
        distro: LinuxTerminalRuntime,
        preference: LinuxExecutorPreference,
        migrateHardlinks: Boolean = false,
    ) {
        check(!LinuxMaintenanceTransaction.pending(context, distro)) {
            "Interrupted Linux environment maintenance; recover it before switching executors"
        }
        val needsMigration = migrateHardlinks && requiresHardlinkMigration(context, distro, preference)
        require(canSelectExecutor(context, distro, preference) || needsMigration) {
            "Requested executor cannot use this Linux filesystem"
        }
        val requested = when (preference) {
            LinuxExecutorPreference.AUTO -> null
            LinuxExecutorPreference.CREST -> LinuxExecutor.CREST
            LinuxExecutorPreference.PROOT -> LinuxExecutor.PROOT
            LinuxExecutorPreference.BURROW -> LinuxExecutor.BURROW
        }
        val root = rootfs(context, distro)
        fun publishPreference() = synchronized(lock) {
            val file = executorPreferenceFile(context, distro)
            val directory = checkNotNull(file.parentFile).toPath()
            Files.createDirectories(directory)
            val stage = Files.createTempFile(directory, ".executor-", ".tmp")
            try {
                Files.write(stage, preference.name.toByteArray(Charsets.UTF_8))
                Files.move(stage, file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } finally { Files.deleteIfExists(stage) }
            _executorChanges.value++
        }
        val needsExclusive = installed(context, distro) && (
            needsMigration ||
            (requested != null && LinuxSystemBindings.executorOwner(root) != requested) ||
            (preference == LinuxExecutorPreference.AUTO && LinuxSystemBindings.executorOwner(root) == LinuxExecutor.BURROW)
        )
        if (needsExclusive) {
            // A format change or hardlink migration must not race an already-pinned terminal or Agent.
            LinuxEnvironmentLease.withRecoveredMaintenance(context, distro) {
                check(!LinuxMaintenanceTransaction.pending(context, distro)) {
                    "Interrupted Linux environment maintenance; recover it before switching executors"
                }
                val convert = requiresHardlinkMigration(context, distro, preference)
                if (convert) {
                    require(migrateHardlinks) { "Hardlink conversion requires confirmation" }
                    // Persistent bind directories keep executor links that the
                    // rootfs conversion below would otherwise leave dangling.
                    recoverPersistentLinks(context, distro, "executor switch")
                    LinuxSystemBindings.dematerializeHardlinkMetadata(root)
                }
                if (requested != null) {
                    if (LinuxSystemBindings.executorOwner(root) != requested) {
                        require(LinuxSystemBindings.hardlinkMetadata(root) == LinuxSystemBindings.HardlinkMetadata.CLEAR) {
                            "This Linux filesystem already uses a different hardlink format"
                        }
                        LinuxSystemBindings.deleteEmptyL2sStore(root)
                        // Keep Burrow explicitly owned; its .l2s format is not
                        // interchangeable with PRoot until bidirectional
                        // compatibility has been verified.
                        LinuxSystemBindings.writeExecutorOwner(root, requested)
                    }
                } else if (convert || LinuxSystemBindings.executorOwner(root) == LinuxExecutor.BURROW) {
                    // AUTO never launches Burrow. Clear its owner only while
                    // idle and only if there is no executor-specific backing.
                    require(LinuxSystemBindings.hardlinkMetadata(root) == LinuxSystemBindings.HardlinkMetadata.CLEAR) {
                        "This Linux filesystem already uses a different hardlink format"
                    }
                    LinuxSystemBindings.deleteEmptyL2sStore(root)
                    Files.deleteIfExists(LinuxSystemBindings.executorOwnerFile(root).toPath())
                }
                publishPreference()
            }
        } else publishPreference()
    }

    /**
     * Changing a rootfs hardlink format requires only that distribution's users
     * to release their leases. Never stop the shared backend or other environments.
     */
    suspend fun releaseAndSetExecutorPreference(
        context: Context,
        distro: LinuxTerminalRuntime,
        preference: LinuxExecutorPreference,
        migrateHardlinks: Boolean = false,
    ): Unit = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val app = context.applicationContext
        try {
            setExecutorPreference(app, distro, preference, migrateHardlinks)
            return@withContext
        } catch (_: LinuxEnvironmentBusyException) {
            // The caller confirmed releasing this distribution's active users.
        }

        LinuxEnvironmentLease.beginExecutorSwitch(app, distro).use {
            val runtimeId = RuntimeEnvironments.independentLinux(app, distro).id
            // Stop only existing owners of the selected environment. The shared
            // Rust host and all other environments stay alive.
            kotlinx.coroutines.supervisorScope {
                val releases = listOf<suspend () -> Unit>(
                    { RuntimeExecutions.cancelRuntime(runtimeId) },
                    { LocalServerManager.releaseEnvironment(runtimeId) },
                    {
                        val snapshot = RuntimeHostClient.snapshot.value ?: RuntimeHostClient.connect(app)
                        snapshot.sessions.filter { it.environment == distro.container && it.phase.active }
                            .forEach { RuntimeHostClient.stop(app, it.requestId, snapshot.generation) }
                    },
                    {
                        LocalTerminalManager.sessions.value
                            .filter { it.runtime?.id == runtimeId && !it.serviceOwned }
                            .forEach { LocalTerminalManager.closeSession(it.id) }
                    },
                )
                releases.forEach { release ->
                    launch {
                        try { release() }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) {
                            android.util.Log.w("LinuxExecutor", "Environment release failed: " + runtimeId, failure)
                        }
                    }
                }
            }
            // Native cleanup receipts can arrive after a stop request returns.
            // Only the actual exclusive lease authorizes conversion/publication.
            for (attempt in 1..80) {
                try {
                    setExecutorPreference(app, distro, preference, migrateHardlinks)
                    return@withContext
                } catch (busy: LinuxEnvironmentBusyException) {
                    if (attempt == 80) throw busy
                    kotlinx.coroutines.delay(250L)
                }
            }
        }
    }

    fun canExecute(context: Context, preference: LinuxExecutorPreference): Boolean = when (preference) {
        LinuxExecutorPreference.AUTO -> supported(context)
        LinuxExecutorPreference.CREST -> canExecute(context, LinuxExecPolicy.DEFAULT)
        LinuxExecutorPreference.PROOT -> canExecute(context, LinuxExecPolicy.KERNEL_EXEC)
        LinuxExecutorPreference.BURROW -> canExecute(context, LinuxExecPolicy.BURROW)
    }

    fun canSelectExecutor(context: Context, distro: LinuxTerminalRuntime, preference: LinuxExecutorPreference): Boolean {
        if (!canExecute(context, preference)) return false
        if (!installed(context, distro)) return true
        val root = rootfs(context, distro)
        val metadata = LinuxSystemBindings.hardlinkMetadata(root).name
        if (preference == LinuxExecutorPreference.AUTO) {
            return metadata in setOf("CLEAR", "CREST", "PROOT")
        }
        val executor = when (preference) {
            LinuxExecutorPreference.CREST -> LinuxExecutor.CREST
            LinuxExecutorPreference.PROOT -> LinuxExecutor.PROOT
            LinuxExecutorPreference.BURROW -> LinuxExecutor.BURROW
            LinuxExecutorPreference.AUTO -> error("AUTO handled above")
        }
        return LinuxExecutorSelector.acceptsFormat(metadata, LinuxSystemBindings.executorOwner(root), executor)
    }

    fun requiresHardlinkMigration(context: Context, distro: LinuxTerminalRuntime, preference: LinuxExecutorPreference): Boolean {
        if (!canExecute(context, preference) || !installed(context, distro)) return false
        val metadata = LinuxSystemBindings.hardlinkMetadata(rootfs(context, distro))
        return when (metadata) {
            LinuxSystemBindings.HardlinkMetadata.CREST -> preference == LinuxExecutorPreference.PROOT || preference == LinuxExecutorPreference.BURROW
            LinuxSystemBindings.HardlinkMetadata.PROOT -> preference == LinuxExecutorPreference.CREST || preference == LinuxExecutorPreference.BURROW
            LinuxSystemBindings.HardlinkMetadata.BURROW -> preference != LinuxExecutorPreference.BURROW
            LinuxSystemBindings.HardlinkMetadata.LEGACY -> true
            else -> false
        }
    }

    internal fun canLaunchExecutor(context: Context, distro: LinuxTerminalRuntime, preference: LinuxExecutorPreference): Boolean {
        val root = rootfs(context, distro)
        val metadata = LinuxSystemBindings.hardlinkMetadata(root).name
        val owner = runCatching { LinuxSystemBindings.executorOwner(root) }.getOrNull()
        return LinuxExecutorSelector.candidates(preference, owner).any { executor ->
                LinuxExecutorSelector.acceptsLaunch(metadata, owner, executor) &&
                canExecute(context, LinuxExecutorSelector.policy(executor))
        }
    }

    private fun claimExecutorFormat(context: Context, distro: LinuxTerminalRuntime, root: File, executor: LinuxExecutor) {
        val metadata = LinuxSystemBindings.hardlinkMetadata(root).name
        val crestStoreReady = executor != LinuxExecutor.CREST ||
            !Files.notExists(File(root, ".l2s").toPath(), NOFOLLOW_LINKS)
        if (LinuxSystemBindings.executorOwner(root) == executor && crestStoreReady) {
            require(LinuxExecutorSelector.acceptsFormat(metadata, executor, executor)) { "Unsupported Linux hardlink format" }
            return
        }
        LinuxPreparationGate.withLock(context, distro) {
            val owner = LinuxSystemBindings.executorOwner(root)
            require(LinuxExecutorSelector.acceptsLaunch(LinuxSystemBindings.hardlinkMetadata(root).name, owner, executor)) {
                "Linux filesystem is bound to another executor; change it in settings while idle"
            }
            if (owner == null) LinuxSystemBindings.writeExecutorOwner(root, executor)
            if (executor == LinuxExecutor.CREST) LinuxSystemBindings.ensureCrestStore(root)
        }
    }

    /** Resolve the configured choice for a new operation; explicit choices never fall back. */
    fun configuredExecutorPolicy(context: Context, distro: LinuxTerminalRuntime): LinuxExecPolicy? =
        selectExecutor(context, distro, executorPreference(context, distro)).executor?.let(LinuxExecutorSelector::policy)

    private fun dnsState(context: Context, distro: LinuxTerminalRuntime, operation: String,
        servers: List<String>? = null): LinuxDnsState = if (RuntimeHostService.isRuntimeProcess(context)) {
        when (operation) {
            "prepare" -> LinuxGuestDns.prepare(context, distro)
            "configure" -> LinuxGuestDns.configure(context, distro, servers)
            "guest" -> LinuxGuestDns.guest(context, distro)
            "android" -> LinuxGuestDns.guest(context, distro, androidTransport = true)
            "takeover" -> LinuxGuestDns.takeover(context, distro, servers)
            "restore" -> LinuxGuestDns.restore(context, distro)
            else -> error("Unknown DNS operation")
        }
    } else checkNotNull(RuntimeHostClient.dnsCall(context, distro, operation, servers)
        .getSerializable("state", LinuxDnsState::class.java))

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
    fun stopDnsObservation() = RuntimeHostClient.disconnect()

    /** Register the selected installed environment once, independently of CLI launch.
     * The service observes subsequent link changes; other environments already in
     * use keep their subscriptions until the client disconnects. */
    internal fun observeSelectedNetwork(context: Context) {
        val app = context.applicationContext
        scope.launch {
            // The installer also emits after prefix replacement, even if Termux
            // was already installed. Re-register after a successful replacement.
            LocalEnvironmentManager.installerState.map { state ->
                if (!LocalEnvironmentManager.isTermuxInstalled(app)) null else state
            }.distinctUntilChanged().collect { state ->
                if (state != null && (state is LocalInstallerState.Idle || state is LocalInstallerState.Success)) {
                    try {
                        RuntimeHostClient.observeTermuxNetwork(app)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        android.util.Log.w("LinuxEnvironmentManager", "Termux DNS observation unavailable", failure)
                    }
                }
            }
        }
        scope.launch {
            RuntimeEnvironments.observeCurrent(app).map { runtime ->
                RuntimeEnvironments.independentDistro(runtime)?.takeIf { runtime.isInstalled }?.let { distro ->
                    runCatching { LinuxMaintenanceTransaction.environmentIdentity(app, distro) }
                        .getOrNull()?.let { distro to it }
                }
            }.distinctUntilChanged().collect { selected ->
                if (selected != null) try {
                    refreshDns(app, selected.first)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    android.util.Log.w("LinuxEnvironmentManager", "Environment DNS observation unavailable", failure)
                }
            }
        }
    }

    suspend fun inspectNetwork(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy): LinuxNetworkReport =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            if (RuntimeHostService.isRuntimeProcess(context)) LinuxNetworkDiagnostics.inspect(context, distro, policy)
            else checkNotNull(RuntimeHostClient.dnsCall(context, distro, "inspect", policy = policy)
                .getSerializable("report", LinuxNetworkReport::class.java))
        }

    private val http = OkHttpClient.Builder()
        .connectionPool(GitHubNetworkHelper.sharedConnectionPool)
        .dns(GitHubNetworkHelper.ipv4PreferredDns)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()
    private const val MAX_COMPRESSED = 200L * 1024 * 1024
    private const val MAX_EXPANDED = 2L * 1024 * 1024 * 1024
    private const val MAX_ENTRIES = 250_000
    /** Bound the persisted bind-source list so a long-lived install stays small. */
    private const val MAX_RECORDED_BINDS = 64
    /** Status scans are a hint, never a gate; keep them short enough for the
     *  settings inspection timeout on a large workspace. */
    private const val INSPECTION_LINK_BUDGET_MILLIS = 1_500L

    private fun base(context: Context) = File(context.filesDir.canonicalFile, "linux-runtimes")
    private fun location(context: Context, distro: LinuxTerminalRuntime) = File(base(context), distro.container)
    internal fun rootfs(context: Context, distro: LinuxTerminalRuntime) = File(location(context, distro), "rootfs")

    /** Host directory for an installed independent runtime's fixed Linux home. */
    fun installedHomeDirectory(context: Context, distro: LinuxTerminalRuntime): File? =
        if (installed(context, distro)) File(rootfs(context, distro), "root").takeIf { it.isDirectory }
        else null

    /**
     * A fixed, app-managed service directory inside an independent guest.
     * The service can retain its own data without mapping the app HOME or
     * exposing arbitrary guest paths to Android business modules.
     */
    fun serviceDirectory(context: Context, distro: LinuxTerminalRuntime, name: String): File? {
        if (!name.matches(Regex("[a-z][a-z0-9-]{0,79}")) || !installed(context, distro)) return null
        val root = rootfs(context, distro).canonicalFile
        val directory = File(root, "opt/agclio/services/$name")
        return directory.takeIf { it.canonicalFile == it.absoluteFile }
    }

    // Installation is independent of the currently packaged compatibility executor.
    fun canInstall(): Boolean = Build.SUPPORTED_ABIS.contains("arm64-v8a")

    fun supported(context: Context): Boolean =
        canInstall() && RustProcessRuntime.packaged(context) &&
            LinuxExecutor.entries.any { LinuxTerminalRuntime.isExecutorPackaged(context, it) }

    /** The installed image is independent of the current APK image catalog. */
    fun installedImage(context: Context, distro: LinuxTerminalRuntime): String? = runCatching {
        val dir = location(context, distro).toPath()
        val marker = dir.resolve("image")
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS) ||
            !Files.isDirectory(dir.resolve("rootfs"), NOFOLLOW_LINKS) ||
            !Files.isRegularFile(marker, NOFOLLOW_LINKS) ||
            Files.size(marker) !in 1..256) null
        else Files.readString(marker).trim().takeIf {
            LinuxSystemBindings.validInstalledImage(it, distro.image) &&
                (!LinuxInstalledImageReceipt.present(dir) || LinuxInstalledImageReceipt.read(dir, distro) == it)
        }
    }.getOrNull()

    fun installed(context: Context, distro: LinuxTerminalRuntime): Boolean =
        !LinuxMaintenanceTransaction.pending(context, distro) && installedImage(context, distro) != null

    private fun update(distro: LinuxTerminalRuntime, status: LinuxInstallStatus) = synchronized(lock) {
        _states.value = _states.value + (distro to status)
    }

    fun start(context: Context, distro: LinuxTerminalRuntime) =
        maintain(context, distro, LinuxMaintenanceOperation.INSTALL)

    fun maintain(context: Context, distro: LinuxTerminalRuntime, operation: LinuxMaintenanceOperation,
        expectedIdentity: String? = null) {
        require(operation != LinuxMaintenanceOperation.RESTORE) { "Use a validated backup restore" }
        maintain(context, distro, operation, automatic = false, expectedIdentity = expectedIdentity)
    }

    /** Candidate preparation is cancellable. Publication is synchronous and
     * uses the same durable journal and exclusive gates as reset/delete. */
    internal suspend fun restoreBackup(context: Context, distro: LinuxTerminalRuntime,
        expectedIdentity: String?, image: String, prepare: suspend (Path) -> Unit,
        onCommit: () -> Unit) {
        val app = context.applicationContext
        require(canInstall()) { "Linux ARM64 is required" }
        LinuxEnvironmentLease.recoverTickets(app, distro)
        LinuxEnvironmentLease.maintenance(app, distro).use {
            require(LinuxMaintenanceTransaction.environmentIdentity(app, distro) == expectedIdentity) {
                "Environment changed after confirmation; inspect and confirm again"
            }
            val txn = LinuxMaintenanceTransaction.begin(app, distro, LinuxMaintenanceOperation.RESTORE, image)
            val cleanup: (LinuxMaintenanceOperation) -> Unit = { cleanupCommitted(app, distro, it) }
            try {
                prepare(txn.stage)
                val root = txn.stage.resolve("rootfs").toFile()
                prepareCertificates(root)
                require(LinuxSystemBindings.hardlinkMetadata(root) == LinuxSystemBindings.HardlinkMetadata.CLEAR)
                require(rootfsProblem(root, distro) == null) { rootfsProblem(root, distro) ?: "Invalid guest" }
                LinuxInstalledImageReceipt.create(txn.stage, distro, image, fromBackup = true)
                LinuxInstalledImageReceipt.writeMarker(txn.stage, image)
                currentCoroutineContext().ensureActive()
                onCommit()
                currentCoroutineContext().ensureActive()
                recoverPersistentLinks(app, distro, "restore")
                txn.publish(::deleteStage, cleanup)
            } catch (failure: Exception) {
                runCatching { LinuxMaintenanceTransaction.load(app, distro).recover(::deleteStage, cleanup) }
                    .onFailure(failure::addSuppressed)
                throw failure
            }
        }
    }

    /** Startup only resumes already-authorized, identifiable journal work.
     * Never replays downloads, starts a guest, or clears an uncertain ticket. */
    fun recoverInterruptedOnStartup(context: Context) {
        val app = context.applicationContext
        if (RuntimeHostService.isRuntimeProcess(app)) return
        scope.launch {
            for (distro in LinuxTerminalRuntime.entries) {
                if (LinuxMaintenanceTransaction.pending(app, distro))
                    maintain(app, distro, LinuxMaintenanceOperation.RECOVER, automatic = true)
            }
        }
    }

    private fun maintain(context: Context, distro: LinuxTerminalRuntime, operation: LinuxMaintenanceOperation,
        automatic: Boolean, expectedIdentity: String? = null) {
        val app = context.applicationContext
        synchronized(lock) {
            if (jobs.containsKey(distro)) return
            if (operation == LinuxMaintenanceOperation.INSTALL && installed(app, distro)) return
            if (operation in setOf(LinuxMaintenanceOperation.INSTALL, LinuxMaintenanceOperation.RESET) && !canInstall()) {
                update(distro, LinuxInstallStatus(LinuxInstallPhase.FAILED, error = "Linux ARM64 is required"))
                return
            }
            update(distro, LinuxInstallStatus(if (operation in setOf(LinuxMaintenanceOperation.INSTALL, LinuxMaintenanceOperation.RESET))
                LinuxInstallPhase.DOWNLOADING else LinuxInstallPhase.MAINTAINING))
            var terminalStatus: LinuxInstallStatus? = null
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    // Reap old execution receipts only when maintenance was requested.
                    if (!automatic) LinuxEnvironmentLease.recoverTickets(app, distro,
                        retireHistorical = operation == LinuxMaintenanceOperation.RECOVER)
                    LinuxEnvironmentLease.maintenance(app, distro).use {
                        if (expectedIdentity != null)
                            require(LinuxMaintenanceTransaction.environmentIdentity(app, distro) == expectedIdentity) {
                                "Environment changed after confirmation; inspect and confirm again"
                            }
                        val cleanup: (LinuxMaintenanceOperation) -> Unit = { cleanupCommitted(app, distro, it) }
                        if (operation == LinuxMaintenanceOperation.RECOVER) {
                            if (LinuxMaintenanceTransaction.pending(app, distro)) {
                                // Best effort for a journal written before persistent
                                // links were materialized; publication may replace the
                                // store, and a missing rootfs simply skips this.
                                // A failure here must not block journal recovery.
                                try {
                                    recoverPersistentLinks(app, distro, "recovery")
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    android.util.Log.w("LinuxEnvironmentManager",
                                        "Cannot materialize persistent links before recovery", failure)
                                }
                                LinuxMaintenanceTransaction.load(app, distro).recover(::deleteStage, cleanup)
                            }
                        } else {
                            if (operation == LinuxMaintenanceOperation.REPAIR) {
                                require(LinuxSystemBindings.hardlinkMetadata(rootfs(app, distro)) in setOf(
                                    LinuxSystemBindings.HardlinkMetadata.CLEAR,
                                    LinuxSystemBindings.HardlinkMetadata.CREST,
                                    LinuxSystemBindings.HardlinkMetadata.PROOT,
                                    LinuxSystemBindings.HardlinkMetadata.BURROW,
                                )) { "Unsupported hardlink backing; operation refused" }
                            }
                            val txn = LinuxMaintenanceTransaction.begin(app, distro, operation)
                            try {
                                when (operation) {
                                    LinuxMaintenanceOperation.REPAIR -> repairManaged(app, distro)
                                    LinuxMaintenanceOperation.INSTALL, LinuxMaintenanceOperation.RESET -> {
                                        val image = provision(app, distro, txn.stage)
                                        txn.recordProvisionedImage(image)
                                    }
                                    LinuxMaintenanceOperation.DELETE -> Unit
                                    LinuxMaintenanceOperation.RECOVER, LinuxMaintenanceOperation.RESTORE -> error("Use the dedicated recovery/restore entry")
                                }
                                // Cancel and commit admission use the same lock. After this
                                // point publication/recovery cannot be interrupted by UI cancellation.
                                val current = currentCoroutineContext()
                                synchronized(lock) {
                                    current.ensureActive()
                                    update(distro, LinuxInstallStatus(LinuxInstallPhase.MAINTAINING))
                                }
                                // The rootfs and its `.l2s` store are replaced below;
                                // materialize persistent links while the backing still exists.
                                if (operation != LinuxMaintenanceOperation.REPAIR) {
                                    recoverPersistentLinks(app, distro, operation.name.lowercase())
                                }
                                txn.publish(::deleteStage, cleanup)
                            } catch (failure: Exception) {
                                // Recover using the durable phase, not an in-memory guess.
                                runCatching { LinuxMaintenanceTransaction.load(app, distro).recover(::deleteStage, cleanup) }
                                    .onFailure(failure::addSuppressed)
                                throw failure
                            }
                        }
                    }
                    terminalStatus = LinuxInstallStatus(LinuxInstallPhase.READY, 100)
                } catch (cancelled: CancellationException) {
                    terminalStatus = LinuxInstallStatus(LinuxInstallPhase.CANCELLED)
                    throw cancelled
                } catch (failure: Exception) {
                    val detail = states.value[distro]?.detail
                    terminalStatus = LinuxInstallStatus(LinuxInstallPhase.FAILED,
                        error = listOfNotNull(detail, failure.message ?: "Maintenance failed").joinToString(" · "))
                }
            }
            jobs[distro] = job
            job.invokeOnCompletion {
                synchronized(lock) {
                    if (jobs[distro] === job) {
                        jobs.remove(distro)
                        activeCalls.remove(job)
                        // Release admission before exposing the terminal state.
                        update(distro, terminalStatus ?: LinuxInstallStatus(
                            if (job.isCancelled) LinuxInstallPhase.CANCELLED else LinuxInstallPhase.FAILED))
                    }
                }
            }
            job.start()
        }
    }

    fun cancel(distro: LinuxTerminalRuntime) {
        synchronized(lock) {
            if (_states.value[distro]?.phase?.cancellable != true) return
            jobs[distro]?.let { job ->
                val calls = mutableListOf<okhttp3.Call>()
                fun collectCalls(owner: Job) {
                    activeCalls[owner]?.let(calls::add)
                    owner.children.forEach(::collectCalls)
                }
                collectCalls(job)
                job.cancel()
                calls.forEach { it.cancel() }
            }
        }
    }

    /** Track the entire response-body lifetime, not just receipt of headers.
     * Cancellation closes the actual socket; the lease is retained until the
     * blocked reader unwinds and transaction recovery finishes. */
    private class RegistryTransportFailure(host: String, cause: IOException) :
        IOException("Registry transfer failed ($host): ${cause.javaClass.simpleName}", cause)

    // Only retry transport failures, never digest, architecture, storage or TLS identity errors.
    private fun transportFailure(host: String, cause: IOException): IOException =
        if (cause is javax.net.ssl.SSLHandshakeException || cause is javax.net.ssl.SSLPeerUnverifiedException)
            IOException("Registry TLS verification failed ($host)", cause)
        else RegistryTransportFailure(host, cause)

    private suspend fun <T> withRegistryResponse(request: Request, metadata: Boolean = false,
        metadataTimeout: Long = 10, transfer: LinuxMirrorTransfer? = null, block: suspend (okhttp3.Response) -> T): T {
        val job = checkNotNull(currentCoroutineContext()[Job])
        val call = (transfer?.client ?: http).newCall(request)
        if (metadata) call.timeout().timeout(metadataTimeout, TimeUnit.SECONDS)
        synchronized(lock) {
            job.ensureActive()
            check(job !in activeCalls)
            activeCalls[job] = call
        }
        try {
            val response = try { call.execute() } catch (failure: IOException) {
                job.ensureActive()
                throw transportFailure(request.url.host, failure)
            }
            return response.use { block(it) }
        } catch (failure: IOException) {
            job.ensureActive()
            transfer?.recordFailure(failure)
            throw failure
        } finally {
            synchronized(lock) { if (activeCalls[job] === call) activeCalls.remove(job) }
        }
    }

    private data class RegistrySource(val label: String, val registryBase: String, val tokenUrl: String?)

    private fun registrySources(repo: String): List<RegistrySource> = listOf(
        RegistrySource("DaoCloud Mirror", "https://docker.m.daocloud.io",
            "https://m.daocloud.io/auth/token?service=docker.m.daocloud.io&scope=repository:$repo:pull"),
        RegistrySource("Docker Hub", "https://registry-1.docker.io",
            "https://auth.docker.io/token?service=registry.docker.io&scope=repository:$repo:pull"),
        RegistrySource("GCR Mirror", "https://mirror.gcr.io", null),
        RegistrySource("1ms Mirror", "https://docker.1ms.run",
            "https://docker.1ms.run/openapi/v1/auth/token?service=docker.1ms.run&scope=repository:$repo:pull"),
    )

    private suspend fun fetchToken(source: RegistrySource, transfer: LinuxMirrorTransfer): String? {
        val url = source.tokenUrl ?: return null
        return JSONObject(String(readSmall(url, transfer = transfer), Charsets.UTF_8)).getString("token")
    }

    private suspend fun provision(context: Context, distro: LinuxTerminalRuntime, stage: Path): String {
        require(Files.isDirectory(stage, NOFOLLOW_LINKS))
        val country = runCatching {
            context.getSystemService(android.telephony.TelephonyManager::class.java)?.networkCountryIso
        }.getOrNull()
        val domestic = LinuxImageSources.preferDomestic(country, java.util.Locale.getDefault().country)
        val repo = "library/" + distro.image.substringBefore(':')
        val (localRegistries, globalRegistries) = registrySources(repo).partition {
            it.label in setOf("DaoCloud Mirror", "1ms Mirror")
        }
        val domesticMinimal = LinuxImageSources.domestic(distro)
        val domesticFallback = LinuxImageSources.domesticLxcFallback(distro)
        val routes: List<suspend (LinuxMirrorTransfer) -> Pair<String, String?>> = buildList {
            val domesticRoutes: List<suspend (LinuxMirrorTransfer) -> Pair<String, String?>> = buildList {
                val (major, other) = domesticMinimal.partition { it.label in setOf("Aliyun", "Huawei Cloud") }
                if (major.isNotEmpty()) add { provisionArchives(context, distro, stage, major, it) }
                add { provisionRegistry(context, distro, stage, localRegistries, it) to null }
                if (other.isNotEmpty()) add { provisionArchives(context, distro, stage, other, it) }
                add { provisionArchives(context, distro, stage, domesticFallback, it) }
            }
            val internationalRoutes: List<suspend (LinuxMirrorTransfer) -> Pair<String, String?>> = listOf(
                { provisionRegistry(context, distro, stage, globalRegistries, it) to null },
                { provisionArchives(context, distro, stage, LinuxImageSources.international(distro), it) },
            )
            addAll(if (domestic) domesticRoutes + internationalRoutes else internationalRoutes + domesticRoutes)
        }
        var last: Exception? = null
        suspend fun attempt(
            route: suspend (LinuxMirrorTransfer) -> Pair<String, String?>,
            transfer: LinuxMirrorTransfer,
        ): Pair<String, String?>? {
            currentCoroutineContext().ensureActive()
            return try {
                route(transfer)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                last = failure
                android.util.Log.w("LinuxEnvironmentManager", "Image route failed", failure)
                val root = stage.resolve("rootfs")
                if (Files.exists(root, NOFOLLOW_LINKS)) deleteStage(root)
                null
            }
        }
        val fast = LinuxMirrorTransfer(http, fast = true)
        val timedOut = mutableListOf<suspend (LinuxMirrorTransfer) -> Pair<String, String?>>()
        var result: Pair<String, String?>? = null
        for (route in routes) {
            result = attempt(route, fast)
            if (result != null) break
            if (fast.takeTimeout()) timedOut += route
        }
        // One slow connection must not prevent trying other mirrors. If every fast
        // route failed, retry only groups which timed out, in the original order.
        if (result == null && timedOut.isNotEmpty()) {
            val recovery = LinuxMirrorTransfer(http, fast = false)
            for (route in timedOut) {
                result = attempt(route, recovery)
                if (result != null) break
            }
        }
        val (image, source) = result ?: throw (last ?: IOException("All image sources failed"))
        finishProvision(context, distro, stage, image, source)
        return image
    }

    private suspend fun provisionRegistry(
        context: Context, distro: LinuxTerminalRuntime, stage: Path, sources: List<RegistrySource>, transfer: LinuxMirrorTransfer
    ): String {
            val repo = "library/" + distro.image.substringBefore(':')
            val digest = distro.image.substringAfter('@')
            require(repo.matches(Regex("library/[a-z]+")) && validDigest(digest))
            fun stage(detail: String, percent: Int = 0) =
                update(distro, LinuxInstallStatus(LinuxInstallPhase.DOWNLOADING, percent, detail = detail))
            var activeSource: RegistrySource? = null
            var token: String? = null
            var manifest: JSONObject? = null
            var config: JSONObject? = null
            var lastMetadataError: IOException? = null
            for (source in sources) {
                currentCoroutineContext().ensureActive()
                try {
                    val tok = if (source.tokenUrl != null) {
                        stage("${source.label} · authentication")
                        fetchToken(source, transfer)
                    } else null
                    val registry = "${source.registryBase}/v2/$repo"
                    stage("${source.label} · image manifest")
                    val m = verifiedJson("$registry/manifests/$digest", tok, digest, manifest = true, transfer = transfer)
                    val cfgDigest = m.getJSONObject("config").getString("digest")
                    stage("${source.label} · image configuration")
                    val c = verifiedJson("$registry/blobs/$cfgDigest", tok, cfgDigest, transfer = transfer)
                    activeSource = source
                    token = tok
                    manifest = m
                    config = c
                    break
                } catch (failure: IOException) {
                    currentCoroutineContext().ensureActive()
                    lastMetadataError = failure
                    android.util.Log.w("LinuxEnvironmentManager", "Registry ${source.label} failed: ${failure.message}")
                }
            }
            val chosen = activeSource ?: throw (lastMetadataError ?: IOException("All image registries failed"))
            val resolvedManifest = checkNotNull(manifest)
            val resolvedConfig = checkNotNull(config)
            val layer = singleGzipLayer(resolvedManifest)
            require(resolvedConfig.getString("architecture") == "arm64" && resolvedConfig.getString("os") == "linux") {
                "Image is not Linux ARM64"
            }
            val cache = imageCache(context, distro)
            val archive = File(cache, layer.first.substringAfter(':') + ".blob")
            val retained = listOf(archive, File(cache, archive.name + ".partial"))
                .filter { Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
                .maxOfOrNull { it.length().coerceIn(0L, layer.second) } ?: 0L
            val remaining = layer.second - retained
            val headroom = 64L * 1024 * 1024
            val sameDevice = Os.stat(stage.toString()).st_dev == Os.stat(cache.path).st_dev
            require(stage.toFile().usableSpace >= MAX_EXPANDED + headroom + (if (sameDevice) remaining else 0L) &&
                cache.usableSpace >= remaining + headroom) {
                "Insufficient storage for verified layer and bounded extraction"
            }
            val downloadOrder = listOf(chosen) + sources.filter { it != chosen }
            var lastLayerError: IOException? = null
            var downloaded = false
            for (source in downloadOrder) {
                currentCoroutineContext().ensureActive()
                val partial = File(cache, archive.name + ".partial")
                val initialPct = (partial.length().coerceIn(0L, layer.second) * 100 / layer.second).toInt()
                stage("${source.label} · connecting to layer storage", initialPct)
                val sourceToken = try {
                    if (source == chosen) token else fetchToken(source, transfer)
                } catch (failure: IOException) {
                    lastLayerError = failure
                    continue
                }
                val layerUrl = "${source.registryBase}/v2/$repo/blobs/${layer.first}"
                var resumed = false
                val bytesBeforeSource = partial.length()
                try {
                    while (true) {
                        try {
                            downloadVerified(layerUrl, sourceToken, layer.first, layer.second, archive, transfer) { percent ->
                                stage(if (resumed) "${source.label} · resuming layer" else "${source.label} · image layer", percent)
                            }
                            downloaded = true
                            break
                        } catch (failure: RegistryTransportFailure) {
                            currentCoroutineContext().ensureActive()
                            // Only retry the same registry when it actually made progress;
                            // otherwise fail over immediately to the next mirror instead of stalling at 0%.
                            if (transfer.fast || resumed || partial.length() <= bytesBeforeSource) throw failure
                            resumed = true
                            val pct = (partial.length().coerceIn(0L, layer.second) * 100 / layer.second).toInt()
                            stage("${source.label} · reconnecting", pct)
                        }
                    }
                    if (downloaded) break
                } catch (failure: IOException) {
                    currentCoroutineContext().ensureActive()
                    lastLayerError = failure
                    android.util.Log.w("LinuxEnvironmentManager", "Layer download from ${source.label} failed: ${failure.message}")
                }
            }
            if (!downloaded) throw (lastLayerError ?: IOException("Image layer download failed"))
            update(distro, LinuxInstallStatus(LinuxInstallPhase.EXTRACTING))
            val root = Files.createDirectory(stage.resolve("rootfs"))
            extract(archive, root)
            // Keep the verified layer for reset/retry; remove only recognized old cache entries.
            cache.listFiles()?.filter { it.name != archive.name &&
                it.name.matches(Regex("[a-f0-9]{64}\\.blob(\\.partial)?")) &&
                Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }?.forEach { Files.deleteIfExists(it.toPath()) }
            require(rootfsProblem(root.toFile(), distro) == null) { rootfsProblem(root.toFile(), distro) ?: "Invalid guest" }
            return distro.image
    }

    private suspend fun finishProvision(context: Context, distro: LinuxTerminalRuntime, stage: Path,
        image: String, source: String?) {
            update(distro, LinuxInstallStatus(LinuxInstallPhase.VERIFYING))
            val guest = stage.resolve("rootfs").toFile()
            LinuxSystemBindings.prepareGuestDevices(guest)
            prepareCertificates(guest)
            LinuxGuestDnsFiles.writePolicy(guest, null)
            val network = LinuxGuestDns.initialNetwork(context)
            val servers = network.directServers(null)
            if (servers.isNotEmpty()) {
                // A freshly extracted official image has no user DNS choice.
                // Adopt its resolver once, saving the original entry for restore.
                when (LinuxGuestDnsFiles.resolver(guest)) {
                    LinuxGuestDnsFiles.Resolver.MISSING -> LinuxGuestDnsFiles.update(guest, servers, network.searchDomains)
                    LinuxGuestDnsFiles.Resolver.FILE, LinuxGuestDnsFiles.Resolver.LINK,
                    LinuxGuestDnsFiles.Resolver.BROKEN_LINK, LinuxGuestDnsFiles.Resolver.SYSTEMD_STUB ->
                        LinuxGuestDnsFiles.takeover(guest, servers, network.searchDomains)
                    LinuxGuestDnsFiles.Resolver.UNSAFE -> Unit
                    else -> Unit
                }
            }
            LinuxInstalledImageReceipt.create(stage, distro, image, archiveSource = source)
            LinuxInstalledImageReceipt.writeMarker(stage, image)
            currentCoroutineContext().ensureActive()
    }


    private suspend fun resolveArchive(source: LinuxImageSources.Source, transfer: LinuxMirrorTransfer): LinuxImageSources.Candidate {
        val directory = source.base + source.directory
        val paths = if (source.rolling) LinuxImageSources.snapshots(
            readSmall(directory, timeout = 5, transfer = transfer).toString(Charsets.UTF_8)).map { directory + it + "/" }
        else listOf(directory)
        var last: Exception? = null
        for (path in paths) {
            try {
                val sha = LinuxImageSources.checksum(readSmall(path + source.checksum, timeout = 5, transfer = transfer).toString(Charsets.UTF_8), source.filename)
                    ?: throw IOException("Missing or ambiguous SHA-256")
                val url = path + source.filename
                val started = System.nanoTime()
                val req = request(url).newBuilder().header("Range", "bytes=0-262143").build()
                return withRegistryResponse(req, metadata = true, metadataTimeout = 6, transfer = transfer) { response ->
                    val body = response.body ?: throw IOException("Missing archive")
                    val size = when (response.code) {
                        206 -> {
                            val range = Regex("""bytes 0-(\d+)/(\d+)""").matchEntire(response.header("Content-Range").orEmpty())
                                ?: throw IOException("Invalid archive range")
                            val total = range.groupValues[2].toLong()
                            require(range.groupValues[1].toLong() == minOf(total - 1, 262143L))
                            total
                        }
                        200 -> body.contentLength()
                        else -> throw IOException("Archive HTTP " + response.code)
                    }
                    require(size in 1..MAX_COMPRESSED)
                    val sample = body.byteStream().readNBytes(minOf(size, 262144L).toInt())
                    require(sample.size == minOf(size, 262144L).toInt()) { "Incomplete archive probe" }
                    LinuxImageSources.Candidate(source, url, sha, size,
                        (System.nanoTime() - started).coerceAtLeast(1), sample.size)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                last = failure
            }
        }
        throw last ?: IOException("No matching ARM64 archive: " + source.label)
    }

    private suspend fun provisionArchives(context: Context, distro: LinuxTerminalRuntime, stage: Path,
        sources: List<LinuxImageSources.Source>, transfer: LinuxMirrorTransfer): Pair<String, String?> {
        if (sources.isEmpty()) throw IOException("No configured image archive sources")
        update(distro, LinuxInstallStatus(LinuxInstallPhase.DOWNLOADING, detail = "Testing image sources"))
        val candidates = coroutineScope {
            val channel = Channel<LinuxImageSources.Candidate?>(sources.size)
            val probeJobs = sources.map { source ->
                launch(Dispatchers.IO) {
                    val result = try { resolveArchive(source, transfer) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        android.util.Log.w("LinuxEnvironmentManager", "Archive unavailable: " + source.label, failure)
                        null
                    }
                    channel.trySend(result)
                }
            }
            val collected = mutableListOf<LinuxImageSources.Candidate>()
            var completed = 0
            try {
                // Phase 1: wait for the first usable mirror (or until all probes finish)
                while (completed < sources.size && collected.isEmpty()) {
                    val item = channel.receive()
                    completed++
                    if (item != null) collected += item
                }
                // Phase 2: once one fast mirror responds, wait at most 1s for other fast mirrors instead of blocking on slow timeouts
                if (collected.isNotEmpty() && completed < sources.size) {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
                    while (completed < sources.size) {
                        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                        if (remainingMs <= 0L) break
                        val got = withTimeoutOrNull(remainingMs) {
                            val item = channel.receive()
                            completed++
                            if (item != null) collected += item
                            true
                        }
                        if (got == null) break
                    }
                }
                if (completed < sources.size) transfer.markStalled()
            } finally {
                synchronized(lock) {
                    probeJobs.forEach { job ->
                        job.cancel()
                        activeCalls[job]?.cancel()
                    }
                }
                channel.close()
            }
            collected.sortedByDescending { it.sampleBytes.toDouble() / it.sampleNanos }
        }
        var last: Exception? = null
        val cache = imageCache(context, distro)
        for (candidate in candidates) {
            currentCoroutineContext().ensureActive()
            val source = candidate.source
            val archive = File(cache, candidate.digest.substringAfter(':') + ".blob")
            val root = stage.resolve("rootfs")
            try {
                val extra = if (source.format == LinuxImageSources.Format.OCI) MAX_EXPANDED else 0L
                check(stage.toFile().usableSpace >= MAX_EXPANDED + extra + candidate.size + 64L * 1024 * 1024 &&
                    cache.usableSpace >= candidate.size + 64L * 1024 * 1024) { "Insufficient archive storage" }
                val partial = File(cache, archive.name + ".partial")
                val before = partial.length()
                fun progress(percent: Int) = update(distro, LinuxInstallStatus(LinuxInstallPhase.DOWNLOADING,
                    percent, detail = source.label + " · image archive"))
                try {
                    downloadVerified(candidate.url, null, candidate.digest, candidate.size, archive, transfer, ::progress)
                } catch (failure: RegistryTransportFailure) {
                    currentCoroutineContext().ensureActive()
                    if (transfer.fast || partial.length() <= before) throw failure
                    downloadVerified(candidate.url, null, candidate.digest, candidate.size, archive, transfer, ::progress)
                }
                update(distro, LinuxInstallStatus(LinuxInstallPhase.EXTRACTING, detail = source.label))
                Files.createDirectory(root)
                if (source.format == LinuxImageSources.Format.OCI) extractOciArchive(archive, root)
                else extract(archive, root, allowGuestDevices = true)
                val release = LinuxRootfsIdentity.resolve(root.toFile(), "/etc/os-release")
                require(release != null && release.isFile && release.length() in 1..16384 &&
                    LinuxImageSources.releaseMatches(distro, release.readText())) { "Archive distribution/release mismatch" }
                val problem = rootfsProblem(root.toFile(), distro)
                require(problem == null) { problem ?: "Invalid guest" }
                cache.listFiles()?.filter { it.name != archive.name &&
                    it.name.matches(Regex("[a-f0-9]{64}\\.blob(\\.partial)?")) &&
                    Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }?.forEach { Files.deleteIfExists(it.toPath()) }
                return LinuxImageSources.archiveImage(distro, candidate.digest) to source.label
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                last = failure
                android.util.Log.w("LinuxEnvironmentManager", "Archive failed: " + source.label, failure)
                if (Files.exists(root, NOFOLLOW_LINKS)) deleteStage(root)
            }
        }
        throw last ?: IOException("No HTTPS image archive passed the network probe")
    }

    private fun openImageArchive(file: File): java.io.InputStream {
        val input = file.inputStream().buffered()
        try {
            input.mark(6)
            val magic = input.readNBytes(6)
            input.reset()
            return when {
                magic.size >= 2 && magic[0] == 0x1f.toByte() && magic[1] == 0x8b.toByte() -> GZIPInputStream(input)
                magic.contentEquals(byteArrayOf(0xfd.toByte(), 0x37, 0x7a, 0x58, 0x5a, 0x00)) -> XZInputStream(input, 128 * 1024)
                else -> input
            }
        } catch (failure: Exception) {
            input.close()
            throw failure
        }
    }

    /** Unwrap a distribution-issued OCI layout, checking its manifest, config and layer. */
    private suspend fun extractOciArchive(archive: File, root: Path) {
        val layout = Files.createTempDirectory(root.parent, ".oci-")
        try {
            var total = 0L
            var count = 0
            TarArchiveInputStream(openImageArchive(archive)).use { tar ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val entry = tar.nextTarEntry ?: break
                    require(++count <= 1024)
                    val name = archivePath(entry.name)
                    if (entry.isDirectory) continue
                    require(entry.isFile && !entry.isSparse && !entry.isLink && !entry.isSymbolicLink)
                    require(entry.size in 0..(MAX_EXPANDED - total))
                    total += entry.size
                    if (name != "index.json" && !name.matches(Regex("blobs/sha256/[a-f0-9]{64}"))) continue
                    val target = layout.resolve(name)
                    Files.createDirectories(target.parent)
                    Files.newOutputStream(target, java.nio.file.StandardOpenOption.CREATE_NEW).buffered().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        var remaining = entry.size
                        while (remaining > 0) {
                            currentCoroutineContext().ensureActive()
                            val n = tar.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                            require(n > 0) { "Truncated OCI archive" }
                            out.write(buffer, 0, n)
                            remaining -= n
                        }
                    }
                }
            }
            fun json(file: File): JSONObject {
                require(file.length() in 1..(1024 * 1024L))
                return JSONObject(file.readText())
            }
            suspend fun blob(descriptor: JSONObject): File {
                val sha = descriptor.getString("digest")
                val size = descriptor.getLong("size")
                require(validDigest(sha) && size in 1..MAX_EXPANDED)
                val file = layout.resolve("blobs/sha256/" + sha.substringAfter(':')).toFile()
                require(verifiedFile(file, sha, size)) { "OCI archive blob checksum mismatch" }
                return file
            }
            val manifests = json(layout.resolve("index.json").toFile()).getJSONArray("manifests")
            val descriptors = (0 until manifests.length()).map { manifests.getJSONObject(it) }
            val descriptor = descriptors.firstOrNull {
                it.optJSONObject("platform")?.optString("architecture") == "arm64" &&
                    it.optJSONObject("platform")?.optString("os") == "linux"
            } ?: descriptors.single()
            val manifest = json(blob(descriptor))
            require(manifest.getInt("schemaVersion") == 2)
            val config = json(blob(manifest.getJSONObject("config")))
            require(config.getString("architecture") == "arm64" && config.getString("os") == "linux")
            val layers = manifest.getJSONArray("layers")
            require(layers.length() == 1) { "Unsupported multi-layer archive" }
            val layer = layers.getJSONObject(0)
            require(layer.getString("mediaType") in listOf("application/vnd.oci.image.layer.v1.tar+gzip",
                "application/vnd.docker.image.rootfs.diff.tar.gzip", "application/vnd.oci.image.layer.v1.tar"))
            extract(blob(layer), root, allowGuestDevices = true)
        } finally {
            deleteStage(layout)
        }
    }

    /** Only paths belonging to this exact distro; never follow a cache symlink
     * or remove unidentified entries in the image cache. */
    private fun cleanupCommitted(context: Context, distro: LinuxTerminalRuntime, operation: LinuxMaintenanceOperation) {
        if (operation !in setOf(LinuxMaintenanceOperation.RESET, LinuxMaintenanceOperation.DELETE, LinuxMaintenanceOperation.RESTORE)) return
        fun ownedDirectory(baseName: String): File? {
            val base = File(context.cacheDir.canonicalFile, baseName)
            val dir = File(base, distro.container)
            for (entry in listOf(base, dir)) {
                if (Files.notExists(entry.toPath(), NOFOLLOW_LINKS)) return null
                require(Files.isDirectory(entry.toPath(), NOFOLLOW_LINKS) &&
                    entry.canonicalFile == entry.absoluteFile) { "Unsafe environment cache: $baseName" }
            }
            return dir
        }
        ownedDirectory("lx")?.let { deleteStage(it.toPath()) }
        if (operation == LinuxMaintenanceOperation.DELETE) {
            ownedDirectory("linux-image-cache-v1")?.let { dir ->
                val entries = checkNotNull(dir.listFiles()) { "Cannot inspect image cache" }
                for (file in entries) {
                    if (file.name.matches(Regex("[a-f0-9]{64}\\.blob(\\.partial)?")) &&
                        Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) Files.deleteIfExists(file.toPath())
                }
                if (checkNotNull(dir.list()).isEmpty()) Files.delete(dir.toPath())
            }
        }
    }

    private fun imageCache(context: Context, distro: LinuxTerminalRuntime): File {
        val base = File(context.cacheDir.canonicalFile, "linux-image-cache-v1")
        val dir = File(base, distro.container)
        for (path in listOf(base, dir)) {
            require(path.canonicalFile == path.absoluteFile)
            if (!path.mkdir()) require(Files.isDirectory(path.toPath(), NOFOLLOW_LINKS))
        }
        return dir
    }

    private fun rootfsProblem(root: File, distro: LinuxTerminalRuntime): String? {
        if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) return "Missing or unsafe rootfs"
        for (path in listOf("/etc", "/root", "/usr", "/tmp")) {
            if (LinuxRootfsIdentity.resolve(root, path)?.isDirectory != true) return "Missing guest directory: $path"
        }
        return LinuxRootfsIdentity.incompatibility(root, distro.libc)
    }

    data class EnvironmentReport(val state: String, val installedImage: String?, val catalogImage: String,
        val admission: String, val detail: String?, val tickets: List<String>, val identity: String?)

    suspend fun inspectEnvironment(context: Context, distro: LinuxTerminalRuntime): EnvironmentReport =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val image = installedImage(app, distro)
            val admission = LinuxEnvironmentLease.admission(app, distro)
            val transaction = LinuxMaintenanceTransaction.describe(app, distro)
            val exists = !Files.notExists(location(app, distro).toPath(), NOFOLLOW_LINKS)
            val problem = if (!exists || admission.state != "IDLE" || transaction != null) null
                else if (image == null) {
                    val dir = location(app, distro).toPath()
                    if (Files.notExists(dir.resolve("image"), NOFOLLOW_LINKS) &&
                        runCatching { LinuxInstalledImageReceipt.read(dir, distro) }.isSuccess)
                        "Installation marker missing; verified provenance available for repair"
                    else "Installation marker or provenance invalid; image origin cannot be inferred"
                }
                else rootfsProblem(rootfs(app, distro), distro)
                    ?: LinuxSystemBindings.hardlinkMetadata(rootfs(app, distro)).takeIf {
                        it !in setOf(
                            LinuxSystemBindings.HardlinkMetadata.CLEAR,
                            LinuxSystemBindings.HardlinkMetadata.CREST,
                            LinuxSystemBindings.HardlinkMetadata.PROOT,
                            LinuxSystemBindings.HardlinkMetadata.BURROW,
                        )
                    }?.let { "Hardlink metadata: $it" }
                    ?: persistentLinkProblem(app, distro)
            val provenance = if (image != null) runCatching {
                LinuxInstalledImageReceipt.source(location(app, distro).toPath(), distro)
            }.getOrNull() else null
            val state = when {
                admission.state == "MAINTENANCE" -> "MAINTENANCE"
                admission.state == "IN_USE_OR_MAINTENANCE" -> admission.state
                transaction != null -> "INTERRUPTED"
                admission.state != "IDLE" -> admission.state
                !exists -> "NOT_INSTALLED"
                problem != null -> "DAMAGED"
                !supported(app) -> "EXECUTOR_UNAVAILABLE"
                image != distro.image && provenance?.startsWith("https-archive:") != true -> "OLD_IMAGE"
                else -> "INSTALLED"
            }
            val sourceDetail = when {
                provenance == "backup-unverified" ->
                    "Restored backup: base image is declared by the archive, not independently verified OCI provenance"
                provenance?.startsWith("https-archive:") == true ->
                    "HTTPS archive SHA-256 verified against source checksum: " + provenance.substringAfter(':')
                else -> null
            }
            EnvironmentReport(state, image, distro.image, admission.state, transaction ?: problem ?: sourceDetail,
                admission.tickets,
                runCatching { LinuxMaintenanceTransaction.environmentIdentity(app, distro) }.getOrNull())
        }

    suspend fun inspectExecutionTickets(context: Context, distro: LinuxTerminalRuntime, names: List<String>): List<String> =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            LinuxEnvironmentLease.diagnoseTickets(context.applicationContext, distro, names)
        }

    /** Repair only app-owned generated system paths; never rebuild a guest
     * or infer its original image from a modified filesystem. */
    private fun prepareCertificates(root: File) {
        runCatching { LinuxGuestCertificates.environment(root, emptyMap()) }
            .onFailure { android.util.Log.w("LinuxEnvironmentManager", "Guest CA preparation unavailable", it) }
    }

    private fun repairManaged(context: Context, distro: LinuxTerminalRuntime) {
        val env = location(context, distro).toPath()
        val marker = env.resolve("image")
        val existing = installedImage(context, distro)
        val image = existing ?: run {
            require(Files.notExists(marker, NOFOLLOW_LINKS)) {
                "Existing image marker or provenance is invalid; manual recovery required"
            }
            LinuxInstalledImageReceipt.read(env, distro)
        }
        val root = rootfs(context, distro)
        require(LinuxSystemBindings.hardlinkMetadata(root) in setOf(
            LinuxSystemBindings.HardlinkMetadata.CLEAR,
            LinuxSystemBindings.HardlinkMetadata.CREST,
            LinuxSystemBindings.HardlinkMetadata.PROOT,
            LinuxSystemBindings.HardlinkMetadata.BURROW,
        ))
        require(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS) &&
            listOf("/etc", "/root", "/usr").all { LinuxRootfsIdentity.resolve(root, it)?.isDirectory == true }) {
            "Guest system directories require manual repair"
        }
        require(LinuxRootfsIdentity.incompatibility(root, distro.libc) == null) {
            "Guest ELF or loader damage requires manual recovery"
        }
        LinuxSystemBindings.prepareGuestDevices(root)
        prepareCertificates(root)
        // Persistent bind directories are repaired from the rootfs store while
        // it still exists; members whose backing is gone stay visible as damage.
        recoverPersistentLinks(context, distro, "repair")
        require(rootfsProblem(root, distro) == null) { rootfsProblem(root, distro) ?: "Guest damage requires manual recovery" }
        if (!LinuxInstalledImageReceipt.present(env))
            LinuxInstalledImageReceipt.create(env, distro, image)
        if (existing == null) LinuxInstalledImageReceipt.writeMarker(env, image)
        // DNS is repaired by its existing explicit ownership-aware operations
        // after the maintenance writer gate is released.
    }

    /** Host bind sources of the last launches for this environment. Shared
     *  projects and Agent data are fixed paths, but a chat can map any host
     *  directory to `/workspace`, so the mapping must survive until the rootfs
     *  store is replaced. */
    private fun bindRegistryFile(context: Context, distro: LinuxTerminalRuntime) =
        File(context.filesDir, "linux-executors/${distro.container}.binds")

    private fun recordedBindRoots(context: Context, distro: LinuxTerminalRuntime): List<File> {
        val file = bindRegistryFile(context, distro)
        return runCatching { Files.readAllLines(file.toPath()) }.getOrDefault(emptyList())
            .filter { it.startsWith("/") && '\u0000' !in it }
            .map(::File)
    }

    /** Register every host directory that the guest mounted for this launch.
     *  Failure is not fatal: fixed project and Agent directories stay covered. */
    private fun rememberBindRoots(context: Context, distro: LinuxTerminalRuntime, dirs: Collection<File>) {
        val canonical = dirs.mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
            .filter { it.isDirectory }
        if (canonical.isEmpty()) return
        try {
            synchronized(lock) {
                val previous = recordedBindRoots(context, distro)
                val merged = (previous + canonical).distinctBy { it.absolutePath }
                    .takeLast(MAX_RECORDED_BINDS)
                if (merged.map { it.absolutePath } == previous.map { it.absolutePath }) return
                val file = bindRegistryFile(context, distro)
                val directory = checkNotNull(file.parentFile).toPath()
                Files.createDirectories(directory)
                val stage = Files.createTempFile(directory, ".binds-", ".tmp")
                try {
                    Files.writeString(stage, merged.joinToString("\n") { it.absolutePath } + "\n")
                    Files.move(stage, file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(stage)
                }
            }
        } catch (failure: Exception) {
            android.util.Log.w("LinuxEnvironmentManager", "Cannot record Linux bind sources", failure)
        }
    }

    /** Directories that outlive the rootfs and are bind-mounted into it. Files
     *  there keep any executor-simulated link long after the rootfs changes. */
    private fun persistentLinkDirs(context: Context, distro: LinuxTerminalRuntime): List<File> = buildList {
        add(File(sharedProjects(context)))
        add(AgentPersistentStorage.hostRoot(context))
        add(AgentPersistentStorage.hostCacheRoot(context))
        addAll(recordedBindRoots(context, distro))
    }

    /**
     * Materialize executor links kept in persistent bind directories before
     * their backing store can be replaced with the rootfs. Without this a rootfs
     * update, restore or executor switch leaves user files (a Git object store,
     * for example) pointing at a store that no longer exists. Every guest
     * executor binds `.l2s` inside the rootfs, so this applies to all of them.
     * Runs under the exclusive maintenance lease only: a live guest may hold
     * open descriptors to these files.
     */
    internal fun recoverPersistentLinks(context: Context, distro: LinuxTerminalRuntime,
        operation: String): Int {
        val root = rootfs(context, distro)
        if (Files.notExists(root.toPath(), NOFOLLOW_LINKS)) return 0
        val store = LinuxSystemBindings.l2sStore(root)
        // An unreadable store must not be mistaken for an unused one: attempt
        // the strict recovery and surface the failure instead of skipping it.
        val backed = runCatching {
            Files.isDirectory(store.toPath(), NOFOLLOW_LINKS) &&
                Files.newDirectoryStream(store.toPath()).use { it.iterator().hasNext() }
        }.getOrDefault(true)
        if (!backed) {
            // Nothing can be recovered here; damaged links are reported by
            // inspectEnvironment instead of being silently rewritten.
            return 0
        }
        val result = LinuxSystemBindings.dematerializePersistentLinks(root, persistentLinkDirs(context, distro))
        if (result.dangling.isNotEmpty()) {
            android.util.Log.w("LinuxEnvironmentManager", "Persistent files lost their executor backing before " +
                operation + ": " + result.dangling.take(8).joinToString(", "))
        }
        return result.materialized
    }

    /** Report persistent files whose executor backing is already gone. A store
     *  with entries normally means the environment was never converted, so the
     *  common case stays cheap; the rebuildable cache is not user data and is
     *  skipped, and the remaining walk is bounded so it cannot trip the
     *  settings timeout. */
    private fun persistentLinkProblem(context: Context, distro: LinuxTerminalRuntime): String? {
        val root = rootfs(context, distro)
        val store = LinuxSystemBindings.l2sStore(root)
        val backed = runCatching {
            Files.isDirectory(store.toPath(), NOFOLLOW_LINKS) &&
                Files.newDirectoryStream(store.toPath()).use { it.iterator().hasNext() }
        }.getOrDefault(false)
        if (backed) return null
        val dirs = persistentLinkDirs(context, distro) - AgentPersistentStorage.hostCacheRoot(context)
        val residue = runCatching {
            LinuxSystemBindings.scanPersistentLinks(root, dirs, INSPECTION_LINK_BUDGET_MILLIS)
        }.getOrNull() ?: return null
        if (!residue.damaged) return null
        return "Persistent files reference a missing executor backing: " +
            residue.dangling.take(3).joinToString(", ")
    }

    internal fun validDigest(value: String) = value.matches(Regex("sha256:[0-9a-f]{64}"))
    private fun digest(bytes: ByteArray) = "sha256:" + MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun request(url: String, token: String? = null, manifest: Boolean = false): Request =
        Request.Builder().url(url).apply {
            if (token != null) header("Authorization", "Bearer $token")
            if (manifest) header("Accept", "application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json")
            header("Accept-Encoding", "identity")
        }.build()

    private suspend fun readSmall(url: String, token: String? = null, manifest: Boolean = false,
        timeout: Long = 10, transfer: LinuxMirrorTransfer? = null): ByteArray =
        withRegistryResponse(request(url, token, manifest), metadata = true, metadataTimeout = timeout, transfer = transfer) { response ->
            if (!response.isSuccessful) throw IOException("Registry HTTP ${response.code} (${response.request.url.host})")
            val body = response.body ?: throw IOException("Empty registry metadata")
            val bytes = try { body.byteStream().readNBytes(1024 * 1024 + 1) }
                catch (failure: IOException) { throw transportFailure(response.request.url.host, failure) }
            require(bytes.size <= 1024 * 1024) { "Registry metadata is too large" }
            bytes
        }

    private suspend fun verifiedJson(url: String, token: String?, expected: String, manifest: Boolean = false,
        transfer: LinuxMirrorTransfer): JSONObject {
        require(validDigest(expected))
        val bytes = readSmall(url, token, manifest, transfer = transfer)
        require(digest(bytes) == expected) { "Registry metadata SHA-256 mismatch" }
        return JSONObject(String(bytes, Charsets.UTF_8))
    }

    internal fun singleGzipLayer(manifest: JSONObject): Pair<String, Long> {
        require(manifest.getInt("schemaVersion") == 2)
        val layers = manifest.getJSONArray("layers")
        require(layers.length() == 1) { "Only pinned single-layer base images are supported" }
        val layer = layers.getJSONObject(0)
        require(layer.getString("mediaType") in listOf("application/vnd.oci.image.layer.v1.tar+gzip",
            "application/vnd.docker.image.rootfs.diff.tar.gzip"))
        val sha = layer.getString("digest")
        val size = layer.getLong("size")
        require(validDigest(sha) && size in 1..MAX_COMPRESSED)
        return sha to size
    }

    internal fun validRange(value: String?, start: Long, size: Long): Boolean =
        start in 1 until size && value == "bytes $start-${size - 1}/$size"

    private suspend fun verifiedFile(file: File, expected: String, size: Long): Boolean {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() != size) return false
        val hash = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                hash.update(buffer, 0, n)
            }
        }
        return "sha256:" + hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == expected
    }

    internal suspend fun downloadVerified(
        url: String, token: String?, expected: String, size: Long, file: File,
        transfer: LinuxMirrorTransfer? = null, progress: (Int) -> Unit
    ) {
        require(size in 1..MAX_COMPRESSED && validDigest(expected))
        val path = file.toPath()
        val partial = File(file.parentFile, file.name + ".partial")
        val part = partial.toPath()
        for (p in listOf(path, part)) require(Files.notExists(p, NOFOLLOW_LINKS) ||
            Files.isRegularFile(p, NOFOLLOW_LINKS)) { "Unsafe layer cache path" }
        if (verifiedFile(file, expected, size)) { progress(100); return }
        Files.deleteIfExists(path)
        if (partial.length() > size || partial.length() == size && !verifiedFile(partial, expected, size))
            Files.deleteIfExists(part)
        if (partial.length() < size) {
            var received = partial.length()
            progress((received * 100 / size).toInt())
            var retry: Boolean
            do {
                currentCoroutineContext().ensureActive()
                val req = request(url, token).newBuilder().apply {
                    if (received > 0) header("Range", "bytes=$received-")
                }.build()
                retry = false
                withRegistryResponse(req, transfer = transfer) { response ->
                    if (received > 0 && response.code == 416) {
                        Files.deleteIfExists(part)
                        received = 0
                        retry = true
                        return@withRegistryResponse
                    }
                    val append = response.code == 206
                    if (append) require(validRange(response.header("Content-Range"), received, size)) {
                        "Unexpected registry Content-Range"
                    }
                    else {
                        if (response.code != 200) throw IOException("Registry HTTP ${response.code} (${response.request.url.host})")
                        received = 0
                    }
                    val body = response.body ?: throw IOException("Empty image layer")
                    require(body.contentLength() == -1L || body.contentLength() == size - received) {
                        "Registry layer content length mismatch"
                    }
                    val options = if (append) arrayOf<java.nio.file.OpenOption>(java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.APPEND, NOFOLLOW_LINKS)
                    else arrayOf<java.nio.file.OpenOption>(java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE,
                        java.nio.file.StandardOpenOption.TRUNCATE_EXISTING, NOFOLLOW_LINKS)
                    body.byteStream().use { input ->
                        Files.newOutputStream(part, *options).buffered().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var last = -1
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = try { input.read(buffer) }
                                    catch (failure: IOException) { throw transportFailure(response.request.url.host, failure) }
                                if (count < 0) break
                                require(count.toLong() <= size - received) { "Image exceeds declared size" }
                                output.write(buffer, 0, count)
                                received += count
                                val percent = (received * 100 / size).toInt()
                                if (percent != last) { progress(percent); last = percent }
                            }
                        }
                    }
                    if (received != size) throw RegistryTransportFailure(response.request.url.host,
                        java.io.EOFException("Incomplete image layer; partial retained for retry"))
                }
            } while (retry)
        }
        currentCoroutineContext().ensureActive()
        if (!verifiedFile(partial, expected, size)) {
            Files.deleteIfExists(part)
            throw IOException("Image layer SHA-256 mismatch")
        }
        java.nio.channels.FileChannel.open(part, java.nio.file.StandardOpenOption.WRITE, NOFOLLOW_LINKS)
            .use { it.force(true) }
        Files.move(part, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        progress(100)
    }

    // No absolute archive paths, traversal, or OCI whiteouts. Absolute guest symlink TARGETS
    // are valid, but symlinks are created last and never traversed by the installer.
    internal fun archivePath(raw: String): String {
        require(!raw.startsWith("/") && !raw.contains('\\') && !raw.contains('\u0000'))
        val pieces = raw.split('/').filter { it.isNotEmpty() && it != "." }
        require(pieces.none { it == ".." || it.startsWith(".wh.") }) { "Unsafe archive entry: $raw" }
        return pieces.joinToString("/")
    }

    private data class Link(val path: Path, val target: String, val hard: Boolean)
    private suspend fun extract(archive: File, root: Path, allowGuestDevices: Boolean = false) {
        val links = mutableListOf<Link>()
        val modes = mutableMapOf<Path, Int>()
        val occupied = mutableSetOf<Path>()
        var entries = 0
        var expanded = 0L
        TarArchiveInputStream(openImageArchive(archive)).use { tar ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val entry = tar.nextTarEntry ?: break
                require(++entries <= MAX_ENTRIES) { "Too many image entries" }
                val name = archivePath(entry.name)
                if (name.isEmpty()) { require(entry.isDirectory); continue }
                val path = root.resolve(name)
                require(path.startsWith(root))
                Files.createDirectories(path.parent)
                when {
                    // LXC/base tarballs may carry standard guest devices; the existing
                    // runtime binds these from Android. Never create privileged nodes.
                    allowGuestDevices && entry.isCharacterDevice && name in setOf(
                        "dev/null", "dev/zero", "dev/full", "dev/random", "dev/urandom", "dev/tty", "dev/ptmx"
                    ) -> Unit
                    entry.isDirectory -> {
                        require(!occupied.contains(path))
                        Files.createDirectories(path)
                        modes[path] = entry.mode and 511
                    }
                    entry.isSymbolicLink || entry.isLink -> {
                        require(occupied.add(path) && !Files.exists(path, NOFOLLOW_LINKS))
                        val target = entry.linkName
                        require(target.isNotEmpty() && !target.contains('\u0000'))
                        links.add(Link(path, target, entry.isLink))
                    }
                    entry.isFile && !entry.isSparse -> {
                        require(occupied.add(path) && !Files.exists(path, NOFOLLOW_LINKS))
                        require(entry.size >= 0 && entry.size <= MAX_EXPANDED - expanded)
                        expanded += entry.size
                        Files.newOutputStream(path, java.nio.file.StandardOpenOption.CREATE_NEW).buffered().use { out ->
                            val buffer = ByteArray(64 * 1024)
                            var remaining = entry.size
                            while (remaining > 0) {
                                currentCoroutineContext().ensureActive()
                                val count = tar.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                                if (count <= 0) throw IOException("Truncated tar entry")
                                out.write(buffer, 0, count)
                                remaining -= count
                            }
                        }
                        Os.chmod(path.toString(), entry.mode and 511)
                    }
                    else -> throw IOException("Unsupported image archive entry: $name")
                }
            }
        }
        // No symlinks exist yet. Android may reject real hardlinks; copy pinned base-file
        // contents instead. This does not promise shared-inode semantics inside the guest.
        val pending = links.filter { it.hard }.toMutableList()
        while (pending.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val ready = pending.filter {
                Files.isRegularFile(root.resolve(archivePath(it.target)), NOFOLLOW_LINKS)
            }
            require(ready.isNotEmpty()) { "Unresolved archive hardlink" }
            ready.forEach {
                val target = root.resolve(archivePath(it.target))
                val size = Files.size(target)
                require(size <= MAX_EXPANDED - expanded)
                expanded += size
                Files.copy(target, it.path, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
                pending.remove(it)
            }
        }
        links.filterNot { it.hard }.forEach {
            currentCoroutineContext().ensureActive()
            Files.createSymbolicLink(it.path, java.nio.file.Paths.get(it.target))
        }
        require(Files.isDirectory(root.resolve("root"), NOFOLLOW_LINKS)) { "Missing guest root home" }
        modes.entries.sortedByDescending { it.key.nameCount }.forEach { (path, mode) -> Os.chmod(path.toString(), mode) }
    }

    private fun deleteStage(root: Path) {
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                Os.chmod(dir.toString(), 448)
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    fun startStdio(
        context: Context, distro: LinuxTerminalRuntime, argv: List<String>,
        redirectErrorStream: Boolean = false, workspace: File? = null,
        policy: LinuxExecPolicy? = null
    ): RuntimeExecutionHandle = RuntimeEnvironments.independentLinux(context, distro, policy, workspace)
        .start(RuntimeLaunchRequest(argv, redirectErrorStream = redirectErrorStream))

    // Only the existing app project directory is shared, never the entire app
    // HOME, component store or provider credentials. A distinct reserved mount
    // leaves old guest /workspace data and explicit ACP mappings untouched.
    internal const val GUEST_PROJECTS = "/opt/agclio/projects"

    private fun sharedProjects(context: Context): String {
        val expected = File(context.filesDir.canonicalFile, "home/projects")
        require(expected.canonicalFile == expected) { "App project directory must not be redirected" }
        if (!expected.isDirectory && !expected.mkdirs()) throw IOException("Cannot prepare app projects")
        require(expected.canonicalFile == expected && expected.canExecute() &&
            ':' !in expected.path && '\n' !in expected.path) { "App project directory cannot be mapped" }
        return expected.absolutePath
    }

    internal val GUEST_PATH = SharedTools.cliHomePath("/root") + ":/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

    // Crest bootstraps its first program with an ELF-only loader. The guest shell's
    // exec uses Crest's shebang-aware path, retaining argv, stdin and exit status.
    internal fun guestArgv(argv: List<String>): List<String> =
        if (argv.first() == "/bin/sh") argv
        else listOf("/bin/sh", "-c", "exec \"${'$'}@\"", "sh") + argv

    // Shared Node.js and Python are mounted read-only under Crest (or live in
    // versioned portable directories). Redirect global/user installs into the
    // writable home prefixes already on GUEST_PATH without setting PIP_USER=1,
    // which would break pip inside Python virtualenvs.
    internal fun sharedToolUserEnv(tools: SharedTools.Binding, guestHome: String = "/root"): Map<String, String> = buildMap {
        if (tools.guestRoot(SharedTool.NODE).isNotEmpty()) {
            put("NPM_CONFIG_PREFIX", "$guestHome/.npm-global")
        }
        if (tools.guestRoot(SharedTool.PYTHON).isNotEmpty()) {
            put("PYTHONUSERBASE", "$guestHome/.local")
        }
    }

    internal fun resolveGuestExecutable(
        runtime: RuntimeEnvironment, name: String, cwd: String, overrides: Map<String, String>
    ): String {
        require(name.isNotBlank() && !name.startsWith("-"))
        val handle = runtime.start(RuntimeLaunchRequest(
            listOf("/bin/sh", "-c", "command -v \"${'$'}1\" || { echo agclio-executable-not-found; exit 127; }", "sh", name), cwd, overrides))
        val process = handle.process
        try {
            process.outputStream.close()
            val completed = process.waitFor(15, TimeUnit.SECONDS)
            if (completed && process.exitValue() == 0) {
                val result = process.inputStream.readNBytes(4096).decodeToString().trim()
                if ('\n' !in result) {
                    if (result.startsWith("/")) return result
                    if ('/' in result) return "$cwd/$result"
                }
            }
            if (completed && process.exitValue() == 127 &&
                process.inputStream.available() > 0 &&
                process.inputStream.readNBytes(minOf(process.inputStream.available(), 64)).decodeToString().trim() ==
                    "agclio-executable-not-found") throw RuntimeExecutableNotFound(name)
            val observation = if (completed) {
                // Do not wait for EOF from descendants that may still hold the pipe.
                val stderr = process.errorStream.let { it.readNBytes(minOf(it.available(), 4096)) }.decodeToString()
                LinuxCompatibility.ProbeObservation(stderr, process.exitValue()).detail()
            } else "timeout; no exit status"
            throw IOException("Guest executable lookup failed: $name ($observation)")
        } finally {
            try {
                if (process.isAlive) handle.terminateTree()
            } finally {
                process.inputStream.close()
                process.errorStream.close()
            }
        }
    }

    internal fun resolveGuestExecutables(
        runtime: RuntimeEnvironment,
        names: Collection<String>,
        cwd: String,
        overrides: Map<String, String>,
    ): Map<String, String> {
        val valid = names.asSequence()
            .filter { it.isNotBlank() && !it.startsWith("-") && '\n' !in it && '\r' !in it && '\t' !in it }
            .distinct()
            .toList()
        if (valid.isEmpty()) return emptyMap()
        if (valid.size == 1) {
            val single = valid.single()
            return runCatching { resolveGuestExecutable(runtime, single, cwd, overrides) }
                .getOrNull()
                ?.let { mapOf(single to it) }
                .orEmpty()
        }
        val script = "for n in \"${'$'}@\"; do " +
            "p=${'$'}(command -v \"${'$'}n\" 2>/dev/null) || continue; " +
            "printf '%s\\t%s\\n' \"${'$'}n\" \"${'$'}p\"; " +
            "done"
        val handle = runtime.start(RuntimeLaunchRequest(
            listOf("/bin/sh", "-c", script, "sh") + valid, cwd, overrides
        ))
        val process = handle.process
        try {
            process.outputStream.close()
            val completed = process.waitFor(15, TimeUnit.SECONDS)
            if (!completed) return emptyMap()
            val raw = process.inputStream.readNBytes(64 * 1024).decodeToString()
            val validSet = valid.toSet()
            return buildMap {
                raw.lineSequence().forEach { line ->
                    val sep = line.indexOf('\t')
                    if (sep <= 0) return@forEach
                    val name = line.substring(0, sep)
                    val path = line.substring(sep + 1).trim()
                    if (name !in validSet || path.isEmpty()) return@forEach
                    when {
                        path.startsWith("/") -> put(name, path)
                        '/' in path -> put(name, "$cwd/$path")
                    }
                }
            }
        } finally {
            try {
                if (process.isAlive) handle.terminateTree()
            } finally {
                process.inputStream.close()
                process.errorStream.close()
            }
        }
    }

    internal fun executorFiles(context: Context, executor: LinuxExecutor): List<File> {
        val native = File(context.applicationInfo.nativeLibraryDir)
        return when (executor) {
            LinuxExecutor.CREST -> listOf(File(native, "libcrest_chroot.so"))
            LinuxExecutor.PROOT -> listOf("libagclio_proot.so", "libagclio_proot_loader.so",
                "libagclio_proot_talloc.so", "libagclio_proot_shmem.so").map { File(native, it) }
            LinuxExecutor.BURROW -> listOf(File(native, "libburrow.so"))
        }
    }

    private fun prootExecutable(context: Context): File? =
        executorFiles(context, LinuxExecutor.PROOT).first().takeIf {
            LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.PROOT)
        }

    fun canExecute(context: Context, policy: LinuxExecPolicy): Boolean =
        canInstall() && RustProcessRuntime.packaged(context) &&
            LinuxTerminalRuntime.isExecutorPackaged(context,
                when (policy) {
                    LinuxExecPolicy.DEFAULT -> LinuxExecutor.CREST
                    LinuxExecPolicy.KERNEL_EXEC -> LinuxExecutor.PROOT
                    LinuxExecPolicy.BURROW -> LinuxExecutor.BURROW
                })

    fun executorAvailability(context: Context, distro: LinuxTerminalRuntime): LinuxExecutorAvailability {
        val image = installedImage(context, distro)
        return LinuxExecutorAvailability(image != null, canInstall(), RustProcessRuntime.packaged(context),
            LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.CREST),
            LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.PROOT),
            LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.BURROW),
            LinuxSystemBindings.hardlinkMetadata(rootfs(context, distro)).name,
            Build.SUPPORTED_ABIS.firstOrNull(), Build.VERSION.SDK_INT, System.getProperty("os.version"),
            runCatching { Os.sysconf(android.system.OsConstants._SC_PAGESIZE) }.getOrNull(), image, distro.libc, LinuxExecutor.entries.associateWith { executor ->
                executorFiles(context, executor).map { file ->
                    LinuxExecutorArtifact(file.name, file.absolutePath, file.length(), file.lastModified())
                }
            }, executorOwner = runCatching { LinuxSystemBindings.executorOwner(rootfs(context, distro)) }.getOrNull())
    }

    /** Choose the environment executor. Full compatibility probes belong to diagnostics. */
    fun selectExecutor(context: Context, distro: LinuxTerminalRuntime,
        preference: LinuxExecutorPreference,
        requirements: LinuxExecutorRequirements = LinuxExecutorRequirements(),
        diagnostics: Boolean = false): LinuxExecutorSelection {
        val availability = executorAvailability(context, distro)
        val root = rootfs(context, distro)
        if (!diagnostics && requirements == LinuxExecutorRequirements()) {
            return LinuxExecutorSelector.select(availability, preference, requirements) { executor ->
                LinuxExecutorAttempt(executor, LinuxCompatibility.launchMode(context, distro, root, executor))
            }
        }
        val lease = if (availability.rootfsInstalled) LinuxEnvironmentLease.use(context, distro) else null
        return try {
            LinuxPreparationGate.withLock(context, distro) {
            val mappedRequirements = if (requirements.sharedTools.isEmpty()) requirements else
                requirements.copy(sharedTools = requirements.sharedTools -
                    (NativeToolPackages.verifiedGuestTools(root, distro).keys + SharedTools.localPortableTools(root).keys))
            LinuxExecutorSelector.select(availability, preference, mappedRequirements) { executor ->
            var hostReady: Boolean? = null
            try {
                if (!LinuxExecutorSelector.acceptsLaunch(LinuxSystemBindings.hardlinkMetadata(root).name,
                        LinuxSystemBindings.executorOwner(root), executor))
                    return@select LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.HARDLINK_METADATA)
                if (requirements.sharedTools.isNotEmpty() || requirements.sharedSdk) {
                    SharedTools.missingRequirements(context, distro, LinuxExecutorSelector.policy(executor), requirements)?.let {
                        return@select LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.COMPONENT_MAPPING, detail = it)
                    }
                }
                val binaries = executorFiles(context, executor)
                for (artifact in binaries) {
                    val elf = try { RuntimeElf.read(artifact) }
                    catch (failure: Exception) {
                        return@select LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.EXECUTOR_INCOMPATIBLE,
                            detail = LinuxCompatibility.failureDetail("Host ELF read: " + artifact.name, failure).take(1024))
                    }
                    if (elf?.abi != "arm64-v8a")
                        return@select LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.EXECUTOR_INCOMPATIBLE,
                            detail = "Host executor ELF ABI/format mismatch: " + artifact.name)
                }
                val binary = binaries.first()
                if (executor == LinuxExecutor.PROOT &&
                    (RuntimeElf.read(binary)?.libc != RuntimeLibc.BIONIC || RuntimeElf.read(binaries[1])?.interpreter != null))
                    return@select LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.EXECUTOR_INCOMPATIBLE,
                        detail = "PRoot host ELF role mismatch")
                val hostEnv = AndroidHostRuntime.environment(context) +
                    when (executor) {
                        LinuxExecutor.PROOT -> mapOf("PROOT_LOADER" to binaries[1].absolutePath,
                            "LD_LIBRARY_PATH" to binary.parentFile!!.absolutePath)
                        else -> mapOf("TMPDIR" to LinuxSystemBindings.executorScratch(context.cacheDir, distro.container).absolutePath)
                    }
                val hostArgs = when (executor) {
                    LinuxExecutor.CREST -> arrayOf(binary.absolutePath, "--probe")
                    LinuxExecutor.PROOT -> arrayOf(binary.absolutePath, "-V")
                    // Burrow has no --probe/-V interface. This is the smallest
                    // real guest command that exercises its launcher and exit path.
                    LinuxExecutor.BURROW -> arrayOf(binary.absolutePath, "-r", root.absolutePath,
                        "-w", "/", "--", "/bin/sh", "-c", "exit 0")
                }
                val hostPlan = LocalPtyLaunch(binary.absolutePath, context.filesDir.absolutePath,
                    hostArgs,
                    hostEnv.map { it.key + "=" + it.value }.toTypedArray())
                LinuxCompatibility.hostCheck(context, executor, binaries, hostPlan)
                hostReady = true
                LinuxRootfsIdentity.incompatibility(root, distro.libc)?.let {
                    return@select LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.ROOTFS_INCOMPATIBLE,
                        detail = it, hostReady = true)
                }
                var capabilities = emptyMap<String, String>()
                val mode = if (executor == LinuxExecutor.CREST) {
                    val crestOwned = LinuxSystemBindings.executorOwner(root) == LinuxExecutor.CREST
                    if (crestOwned) LinuxSystemBindings.ensureCrestStore(root)
                    val observed = LinuxCompatibility.crestMode(context, root, binary, distro = distro) { fileBacked ->
                        val args = buildList {
                            add(binary.absolutePath)
                            add("--fake-id=0:0")
                            if (crestOwned) add("--link2symlink")
                            if (fileBacked) add("--file-backed")
                            addAll(listOf("--env", "PATH=$GUEST_PATH", "--env", "HOME=/root"))
                            add(root.absolutePath)
                            addAll(listOf("/bin/sh", "-ec", LinuxCompatibility.filesystemProbe))
                        }
                        LocalPtyLaunch(binary.absolutePath, context.filesDir.absolutePath, args.toTypedArray(),
                            hostEnv.map { it.key + "=" + it.value }.toTypedArray())
                    }
                    capabilities = observed.capabilities
                    observed.mode
                } else if (executor == LinuxExecutor.BURROW) {
                    LinuxSystemBindings.prepareGuestDevices(root)
                    val observed = LinuxCompatibility.burrowMode(context, root, binary, distro = distro) {
                        burrowPlan(
                            context, root,
                            listOf("/bin/sh", "-ec", LinuxCompatibility.filesystemProbe),
                            "", "", "/",
                            mapOf("PATH" to GUEST_PATH, "HOME" to "/root", "TERM" to "xterm-256color"),
                            isolatedProbe = true,
                        )
                    }
                    capabilities = observed.capabilities
                    observed.mode
                } else {
                    val loader = binaries[1]
                    LinuxSystemBindings.prepareGuestDevices(root)
                    val identity = LinuxSystemBindings.guestIdentity(root, mapOf("PATH" to GUEST_PATH, "TERM" to "xterm-256color"))
                    val compatible = LinuxCompatibility.prootMode(context, root, binary, loader, distro = distro,
                        probeSimulatedHardlinks = diagnostics) { mode, backing, probe ->
                        prootPlan(context, root, probe, "", "", "/", identity, mode, distro.libc,
                            isolatedProbe = true, hardlinkProbeBacking = backing)
                    }
                    val observed = LinuxCompatibility.prootCapabilities(context, root, binary, loader)
                    val hardlinks = LinuxCompatibility.hardlinkState(LinuxSystemBindings.hardlinkMetadata(root), observed)
                    capabilities = buildMap {
                        put("hardlinks", hardlinks.name)
                        observed?.let {
                            put("identity", it.identity.name)
                            put("permissions", it.permissions.name)
                            put("fileLocks", it.fileLocks.name)
                            put("packagePrerequisites", it.packagePrerequisites.name)
                        }
                    }
                    val actualMode = if (compatible) LinuxExecutorMode.PROOT_COMPATIBLE else LinuxExecutorMode.PROOT_NORMAL
                    if (requirements.nativeHardlinks && hardlinks != LinuxCompatibility.HardlinkState.NATIVE) {
                        return@select LinuxExecutorAttempt(executor, actualMode, LinuxExecutorFailure.NATIVE_HARDLINKS,
                            probedCapabilities = capabilities, hostReady = true)
                    }
                    actualMode
                }
                LinuxExecutorAttempt(executor, mode, probedCapabilities = capabilities, hostReady = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: LinuxCompatibility.HostProbeFailed) {
                LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.HOST_PROBE_FAILED,
                    detail = failure.message, hostReady = false)
            } catch (failure: LinuxCompatibility.ProbeCleanupUncertain) {
                LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.PROBE_CLEANUP_UNCERTAIN,
                    detail = failure.message, hostReady = hostReady)
            } catch (failure: Exception) {
                LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.PROBE_FAILED,
                    detail = LinuxCompatibility.failureDetail(if (hostReady == true) "Guest preflight" else "Host preflight", failure).take(1024), hostReady = hostReady)
            }
        }.copy(requirements = requirements)
            }
        } finally { lease?.close() }
    }

    private fun prootPlan(
        context: Context, root: File, argv: List<String>, workspace: String, projects: String,
        guestCwd: String, guestEnv: Map<String, String>, compatibility: Boolean, libc: RuntimeLibc,
        isolatedProbe: Boolean = false,
        browserDirectory: File? = null,
        agentDataMounts: List<Pair<String, String>> = emptyList(),
        hardlinkProbeBacking: File? = null
    ): LocalPtyLaunch {
        require(hardlinkProbeBacking == null || isolatedProbe) { "Hardlink probe requires an isolated launch" }
        val native = File(context.applicationInfo.nativeLibraryDir)
        val executable = checkNotNull(prootExecutable(context)) { "This command requires the packaged kernel-exec backend" }
        val loader = File(native, "libagclio_proot_loader.so")

        val scratch = LinuxSystemBindings.executorScratch(context.cacheDir, requireNotNull(root.parentFile).name)
        val effectiveGuestEnv = if (compatibility && libc == RuntimeLibc.GLIBC && guestEnv["GLIBC_TUNABLES"] == null)
            guestEnv + ("GLIBC_TUNABLES" to "glibc.pthread.rseq=0")
        else guestEnv
        val procBinds = LinuxSystemBindings.prepareProcFallbacks(
            root, File("/proc"), LinuxSystemBindings.bootTimeSeconds)
        val normalProotL2sDir = if (!isolatedProbe && hardlinkProbeBacking == null) {
            LinuxSystemBindings.ensureProotL2sStore(root)
        } else null
        val args = buildList {
            // Fake UID/GID is guest-only; Android still runs as the app UID.
            addAll(listOf("proot", "-0", "-r", root.absolutePath))
            add("--sysvipc")
            if (hardlinkProbeBacking != null) {
                val backing = hardlinkProbeBacking.canonicalPath
                add("--link2symlink")
                addAll(listOf("-b", "$backing:$backing", "-b", "$backing:/tmp"))
            } else if (normalProotL2sDir != null) {
                add("--link2symlink")
            }
            LinuxSystemBindings.deviceBinds(File("/dev")).forEach { addAll(listOf("-b", it)) }
            // Preserve live process directories; overlay only unreadable global entries.
            addAll(listOf("-b", "/proc"))
            procBinds.forEach { addAll(listOf("-b", it)) }
            if (!isolatedProbe) {
                addAll(listOf("-b", "$projects:$GUEST_PROJECTS"))
                agentDataMounts.forEach { (hostPath, guestPath) -> addAll(listOf("-b", "$hostPath:$guestPath")) }
                if (workspace.isNotEmpty()) addAll(listOf("-b", "$workspace:/workspace"))
                browserDirectory?.let { addAll(listOf("-b", "${it.absolutePath}:${LinuxBrowserBridge.GUEST_DIR}")) }
            }
            addAll(listOf("-w", guestCwd, "/usr/bin/env", "-i"))
            addAll(effectiveGuestEnv.map { (key, value) -> "$key=$value" })
            addAll(listOf("/bin/sh", "-c", "umask 022; exec \"\$@\"", "sh"))
            addAll(argv)
        }
        val environment = AndroidHostRuntime.environment(context) + mapOf(
            "PROOT_LOADER" to loader.absolutePath,
            "PROOT_TMP_DIR" to scratch.absolutePath,
            "LD_LIBRARY_PATH" to native.absolutePath
        ) + (if (compatibility) mapOf("PROOT_NO_SECCOMP" to "1") else emptyMap()) +
            ((hardlinkProbeBacking ?: normalProotL2sDir)?.let { mapOf("PROOT_L2S_DIR" to it.canonicalPath) } ?: emptyMap())
        return LocalPtyLaunch(executable.absolutePath, context.filesDir.absolutePath,
            args.toTypedArray(), environment.map { "${it.key}=${it.value}" }.toTypedArray())
    }

    private fun burrowPlan(
        context: Context, root: File, argv: List<String>, workspace: String, projects: String,
        guestCwd: String, guestEnv: Map<String, String>, isolatedProbe: Boolean = false,
        browserDirectory: File? = null,
        agentDataMounts: List<Pair<String, String>> = emptyList()
    ): LocalPtyLaunch {
        val executable = executorFiles(context, LinuxExecutor.BURROW).first()
        require(executable.isFile && executable.canExecute()) { "This command requires the packaged Burrow backend" }
        val scratch = LinuxSystemBindings.executorScratch(context.cacheDir, requireNotNull(root.parentFile).name)
        val procBinds = LinuxSystemBindings.prepareProcFallbacks(
            root, File("/proc"), LinuxSystemBindings.bootTimeSeconds)
        // Burrow discovers the same rootfs-local .l2s store as PRoot. Skip
        // creating it during isolated preflight probes on unowned rootfses.
        if (!isolatedProbe) {
            LinuxSystemBindings.ensureProotL2sStore(root)
        }
        val args = buildList {
            addAll(listOf("burrow", "-r", root.absolutePath))
            LinuxSystemBindings.deviceBinds(File("/dev")).forEach { addAll(listOf("-b", it)) }
            addAll(listOf("-b", "/proc"))
            procBinds.forEach { addAll(listOf("-b", it)) }
            if (!isolatedProbe) {
                addAll(listOf("-b", "$projects:$GUEST_PROJECTS"))
                agentDataMounts.forEach { (hostPath, guestPath) -> addAll(listOf("-b", "$hostPath:$guestPath")) }
                if (workspace.isNotEmpty()) addAll(listOf("-b", "$workspace:/workspace"))
                browserDirectory?.let { addAll(listOf("-b", "${it.absolutePath}:${LinuxBrowserBridge.GUEST_DIR}")) }
            }
            addAll(listOf("-w", guestCwd, "--", "/usr/bin/env", "-i"))
            addAll(guestEnv.map { (key, value) -> "$key=$value" })
            addAll(listOf("/bin/sh", "-c", "umask 022; exec \"\$@\"", "sh"))
            addAll(argv)
        }
        val hostEnvironment = AndroidHostRuntime.environment(context) + ("TMPDIR" to scratch.absolutePath)
        return LocalPtyLaunch(executable.absolutePath, context.filesDir.absolutePath,
            args.toTypedArray(), hostEnvironment.map { "${it.key}=${it.value}" }.toTypedArray())
    }

    internal fun launchPlan(
        context: Context, distro: LinuxTerminalRuntime, request: RuntimeLaunchRequest,
        mode: LinuxExecutorMode, tools: SharedTools.Binding,
    ): LocalPtyLaunch {
        // Native Linux networking requires no launch-time Binder or DNS preparation.
        // Only encrypted/untranslatable DNS or explicit compatibility requests a live proxy.
        val systemProxy = LinuxHttpsProxy.systemEnvironment(context, request.environment)
        val httpsProxy = if (LinuxHttpsProxy.hasExplicitProxy(request.environment) ||
            systemProxy.isNotEmpty() ||
            !LinuxGuestDns.requiresAndroidHttps(context, distro)) null else try {
            LinuxHttpsProxy.processEndpoint()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w("LinuxEnvironmentManager", "Guest network integration unavailable: " + failure.javaClass.simpleName)
            null
        }
        // The launch reads environment-owned paths and immutable component snapshots.
        // Small browser/proc compatibility files are published atomically. Do not
        // queue a normal launch behind a package install or executor diagnostic.
        val root = rootfs(context, distro)
        val executor = when (mode) {
            LinuxExecutorMode.PROOT_NORMAL, LinuxExecutorMode.PROOT_COMPATIBLE -> LinuxExecutor.PROOT
            LinuxExecutorMode.BURROW_NORMAL -> LinuxExecutor.BURROW
            else -> LinuxExecutor.CREST
        }
        claimExecutorFormat(context, distro, root, executor)
        val workspace = request.workspace?.canonicalFile?.also {
            require(it.parentFile != null && it.isDirectory && it.canExecute() &&
                ':' !in it.path && '\n' !in it.path) { "Workspace cannot be mapped" }
        }?.path.orEmpty()
        val projects = sharedProjects(context)
        val activeProfile = AgentPersistentStorage.activeProfile(context)
        val agentMounts = runCatching {
            val (dataRoot, cacheRoot) = AgentPersistentStorage.prepareForLinuxLaunch(context, distro, activeProfile)
            val agyGemini = AgentPersistentStorage.hostAgyGeminiDir(context, activeProfile)
            val qwenDir = AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.QWEN, activeProfile)
            val kimiDir = AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.KIMI, activeProfile)
            val sharedMemoryRoot = AgentPersistentStorage.hostMemoryRoot(context, activeProfile)
            // Ensure /root/.{gemini,qwen,kimi} and /root/.antigem/memory mountpoints exist before bind-mounting.
            LinuxRootfsIdentity.resolve(root, "/root")?.let { guestRootHome ->
                for (dotDir in listOf(".gemini", ".qwen", ".kimi", ".agclio", ".agclio/memory", ".antigem", ".antigem/memory")) {
                    val mountPoint = File(guestRootHome, dotDir)
                    if (Files.notExists(mountPoint.toPath(), NOFOLLOW_LINKS)) mountPoint.mkdirs()
                }
            }
            listOf(
                dataRoot.absolutePath to AgentPersistentStorage.GUEST_AGENT_DATA,
                cacheRoot.absolutePath to AgentPersistentStorage.GUEST_AGENT_CACHE,
                agyGemini.absolutePath to "/root/.gemini",
                qwenDir.absolutePath to "/root/.qwen",
                kimiDir.absolutePath to "/root/.kimi",
                sharedMemoryRoot.absolutePath to "/root/.agclio/memory",
                sharedMemoryRoot.absolutePath to "/root/.antigem/memory",
            )
        }.onFailure { failure ->
            android.util.Log.w("LinuxEnvironmentManager", "Persistent agent volume setup degraded", failure)
        }.getOrDefault(emptyList())
        // Executors rewrite hardlinks found in these bind sources into the
        // rootfs store, so remember every source. A later rootfs replacement
        // restores them while the backing still exists.
        rememberBindRoots(context, distro,
            listOf(File(projects)) + agentMounts.map { File(it.first) } +
                (if (workspace.isEmpty()) emptyList() else listOf(File(workspace))))
        val persistentEnv = if (agentMounts.isNotEmpty()) {
            val profileRoot = "${AgentPersistentStorage.GUEST_AGENT_DATA}/profiles/$activeProfile"
            mapOf(
                "XDG_CONFIG_HOME" to "$profileRoot/xdg/config",
                "XDG_DATA_HOME" to "$profileRoot/xdg/data",
                "XDG_STATE_HOME" to "$profileRoot/xdg/state",
                "XDG_CACHE_HOME" to AgentPersistentStorage.GUEST_AGENT_CACHE,
                "CODEX_HOME" to "$profileRoot/codex",
                "CLAUDE_CONFIG_DIR" to "$profileRoot/claude",
                "DSH_HOME" to "$profileRoot/dsh",
                "PASEO_HOME" to "$profileRoot/paseo",
                "CODEBUDDY_CONFIG_DIR" to "$profileRoot/codebuddy",
                "GH_CONFIG_DIR" to "$profileRoot/xdg/config/gh",
                "GIT_CONFIG_GLOBAL" to "$profileRoot/xdg/config/git/config",
            )
        } else emptyMap()
        val guestEnv = buildMap {
            putAll(systemProxy)
            putAll(LinuxHttpsProxy.environment(httpsProxy, request.environment))
            try {
                putAll(LinuxGuestCertificates.launchEnvironment(root, request.environment))
            } catch (failure: Exception) {
                android.util.Log.w("LinuxEnvironmentManager", "Guest CA fallback unavailable: " + failure.javaClass.simpleName)
            }
            put("HOME", "/root")
            putAll(persistentEnv)
            put("PATH", tools.path(GUEST_PATH))
            put("TERM", "xterm-256color")
            put("TMPDIR", "/tmp")
            putAll(sharedToolUserEnv(tools))
            tools.guestRoot(SharedTool.JAVA).takeIf(String::isNotEmpty)?.let { put("JAVA_HOME", it) }
            tools.guestRoot(SharedTool.GIT).takeIf(String::isNotEmpty)?.let {
                put("GIT_EXEC_PATH", "$it/libexec/git-core")
                put("GIT_TEMPLATE_DIR", "$it/share/git-core/templates")
                val bundledCa = File(root, "${it.removePrefix("/")}/ssl/cacert.pem")
                if (bundledCa.isFile && bundledCa.length() > 0L && bundledCa.canRead()) {
                    put("GIT_SSL_CAINFO", "$it/ssl/cacert.pem")
                }
                val bundledLib = File(root, "${it.removePrefix("/")}/lib")
                if (bundledLib.isDirectory) {
                    val existingLd = request.environment["LD_LIBRARY_PATH"].orEmpty()
                    put("LD_LIBRARY_PATH", if (existingLd.isBlank()) "$it/lib" else "$it/lib:$existingLd")
                }
            }
            tools.sdk?.let { sdk ->
                put("ANDROID_HOME", sdk.guestRoot)
                put("ANDROID_SDK_ROOT", sdk.guestRoot)
                sdk.guestNdkBuild?.let { put("ANDROID_NDK_HOME", it) }
            }
        }
        // Use the same guest identity for both executors. IndependentLinux exposes
        // /root as its HOME; explicit per-launch overrides still take precedence.
        val identity = LinuxSystemBindings.guestIdentity(root, guestEnv + request.environment)
        val browserDirectory = try {
            val home = checkNotNull(LinuxRootfsIdentity.resolve(root, "/root"))
            val guestDirectory = File(home, LinuxBrowserBridge.GUEST_DIR.substringAfterLast('/'))
            if (Files.notExists(guestDirectory.toPath(), NOFOLLOW_LINKS)) guestDirectory.mkdir()
            check(Files.isDirectory(guestDirectory.toPath(), NOFOLLOW_LINKS))
            LinuxBrowserBridge.directory(context, distro)
        } catch (failure: Exception) {
            android.util.Log.w("LinuxEnvironmentManager", "Linux browser opener unavailable", failure)
            null
        }
        val finalIdentity = if (browserDirectory == null) identity else identity + mapOf(
            "PATH" to (LinuxBrowserBridge.GUEST_DIR + ":" + identity.getValue("PATH")),
            "BROWSER" to (identity["BROWSER"] ?: LinuxBrowserBridge.GUEST_DIR + "/open-url")
        )
        val guestCwd = request.workingDirectory ?: if (workspace.isEmpty()) finalIdentity.getValue("HOME") else "/workspace"
        if (mode == LinuxExecutorMode.PROOT_NORMAL || mode == LinuxExecutorMode.PROOT_COMPATIBLE) {
            return prootPlan(context, root, request.argv, workspace, projects, guestCwd,
                finalIdentity, mode == LinuxExecutorMode.PROOT_COMPATIBLE, distro.libc,
                browserDirectory = browserDirectory, agentDataMounts = agentMounts)
        }
        if (mode == LinuxExecutorMode.BURROW_NORMAL) {
            return burrowPlan(context, root, request.argv, workspace, projects, guestCwd,
                finalIdentity, browserDirectory = browserDirectory, agentDataMounts = agentMounts)
        }
        val crest = distro.crestExecutable(context)
        fun crestPlan(argv: List<String>, environment: Map<String, String>, cwd: String, mappedWorkspace: String): LocalPtyLaunch {
            val args = buildList {
                add(crest.absolutePath)
                // Match PRoot -0: virtual guest root, not Android root privileges.
                add("--fake-id=0:0")
                add("--link2symlink")
                if (mode == LinuxExecutorMode.CREST_FILE_BACKED) add("--file-backed")
                addAll(listOf("--work-dir", cwd))
                environment.forEach { (key, value) -> addAll(listOf("--env", "$key=$value")) }
                addAll(listOf("--bind", "$projects:$GUEST_PROJECTS"))
                agentMounts.forEach { (hostPath, guestPath) -> addAll(listOf("--bind", "$hostPath:$guestPath")) }
                if (mappedWorkspace.isNotEmpty()) addAll(listOf("--bind", "$mappedWorkspace:/workspace"))
                browserDirectory?.let { addAll(listOf("--bind", "${it.absolutePath}:${LinuxBrowserBridge.GUEST_DIR}")) }
                (tools.mounts + tools.sdk?.mounts.orEmpty()).forEach { addAll(listOf("--bind", "${it.source}:${it.guest}:ro")) }
                add(root.absolutePath)
                addAll(argv)
            }
            val hostEnvironment = AndroidHostRuntime.environment(context) +
                ("TMPDIR" to LinuxSystemBindings.executorScratch(context.cacheDir, distro.container).absolutePath)
            return LocalPtyLaunch(crest.absolutePath, context.filesDir.absolutePath, args.toTypedArray(),
                hostEnvironment.map { "${it.key}=${it.value}" }.toTypedArray())
        }
        return crestPlan(guestArgv(request.argv), finalIdentity, guestCwd, workspace)
    }
}
