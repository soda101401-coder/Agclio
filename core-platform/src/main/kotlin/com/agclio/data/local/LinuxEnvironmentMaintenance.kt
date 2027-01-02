package com.agclio.data.local

import android.content.Context
import com.agclio.data.local.LinuxEnvironmentManager.EnvironmentReport
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext

internal fun LinuxEnvironmentManager.dnsState(context: Context, distro: LinuxTerminalRuntime, operation: String,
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

/** Register the selected installed environment once, independently of CLI launch.
 * The service observes subsequent link changes; other environments already in
 * use keep their subscriptions until the client disconnects. */
internal fun LinuxEnvironmentManager.observeSelectedNetwork(context: Context) {
    val app = context.applicationContext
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

internal suspend fun LinuxEnvironmentManager.inspectNetworkImpl(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy): LinuxNetworkReport =
    kotlinx.coroutines.withContext(Dispatchers.IO) {
        if (RuntimeHostService.isRuntimeProcess(context)) LinuxNetworkDiagnostics.inspect(context, distro, policy)
        else checkNotNull(RuntimeHostClient.dnsCall(context, distro, "inspect", policy = policy)
            .getSerializable("report", LinuxNetworkReport::class.java))
    }

/**
 * A fixed, app-managed service directory inside an independent guest.
 * The service can retain its own data without mapping the app HOME or
 * exposing arbitrary guest paths to Android business modules.
 */
internal fun LinuxEnvironmentManager.serviceDirectoryImpl(context: Context, distro: LinuxTerminalRuntime, name: String): File? {
    if (!name.matches(Regex("[a-z][a-z0-9-]{0,79}")) || !installed(context, distro)) return null
    val root = rootfs(context, distro).canonicalFile
    val directory = File(root, "opt/agclio/services/$name")
    return directory.takeIf { it.canonicalFile == it.absoluteFile }
}

/** The installed image is independent of the current APK image catalog. */
internal fun LinuxEnvironmentManager.installedImageImpl(context: Context, distro: LinuxTerminalRuntime): String? = runCatching {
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

internal fun LinuxEnvironmentManager.maintainImpl(context: Context, distro: LinuxTerminalRuntime, operation: LinuxMaintenanceOperation,
    expectedIdentity: String? = null) {
    require(operation != LinuxMaintenanceOperation.RESTORE) { "Use a validated backup restore" }
    maintainInternal(context, distro, operation, automatic = false, expectedIdentity = expectedIdentity)
}

internal fun LinuxEnvironmentManager.importLocalArchiveImpl(
    context: Context,
    distro: LinuxTerminalRuntime,
    uri: android.net.Uri,
) {
    maintainInternal(context, distro, LinuxMaintenanceOperation.INSTALL, automatic = false, localArchiveUri = uri)
}

/** Candidate preparation is cancellable. Publication is synchronous and
 * uses the same durable journal and exclusive gates as reset/delete. */
internal suspend fun LinuxEnvironmentManager.restoreBackup(context: Context, distro: LinuxTerminalRuntime,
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
            txn.publish({ deleteStage(it) }, cleanup)
        } catch (failure: Exception) {
            runCatching { LinuxMaintenanceTransaction.load(app, distro).recover({ deleteStage(it) }, cleanup) }
                .onFailure(failure::addSuppressed)
            throw failure
        }
    }
}

/** Startup only resumes already-authorized, identifiable journal work.
 * Never replays downloads, starts a guest, or clears an uncertain ticket. */
internal fun LinuxEnvironmentManager.recoverInterruptedOnStartupImpl(context: Context) {
    val app = context.applicationContext
    if (RuntimeHostService.isRuntimeProcess(app)) return
    scope.launch {
        for (distro in LinuxTerminalRuntime.entries) {
            if (LinuxMaintenanceTransaction.pending(app, distro))
                maintainInternal(app, distro, LinuxMaintenanceOperation.RECOVER, automatic = true)
        }
    }
}

private fun LinuxEnvironmentManager.maintainInternal(context: Context, distro: LinuxTerminalRuntime, operation: LinuxMaintenanceOperation,
    automatic: Boolean, expectedIdentity: String? = null, localArchiveUri: android.net.Uri? = null) {
    val app = context.applicationContext
    synchronized(lock) {
        if (jobs.containsKey(distro)) return
        if (operation == LinuxMaintenanceOperation.INSTALL && installed(app, distro)) return
        if (operation in setOf(LinuxMaintenanceOperation.INSTALL, LinuxMaintenanceOperation.RESET) && !canInstall()) {
            update(distro, LinuxInstallStatus(LinuxInstallPhase.FAILED, error = "Linux ARM64 is required"))
            return
        }
        update(distro, LinuxInstallStatus(when {
            localArchiveUri != null -> LinuxInstallPhase.EXTRACTING
            operation in setOf(LinuxMaintenanceOperation.INSTALL, LinuxMaintenanceOperation.RESET) -> LinuxInstallPhase.DOWNLOADING
            else -> LinuxInstallPhase.MAINTAINING
        }))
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
                            LinuxMaintenanceTransaction.load(app, distro).recover({ deleteStage(it) }, cleanup)
                        }
                    } else {
                        if (operation == LinuxMaintenanceOperation.REPAIR) {
                            require(LinuxSystemBindings.hardlinkMetadata(rootfs(app, distro)) in setOf(
                                LinuxSystemBindings.HardlinkMetadata.CLEAR,
                                LinuxSystemBindings.HardlinkMetadata.AGCLIO_RT,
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
                                    val image = if (localArchiveUri != null) {
                                        provisionLocalArchive(app, distro, txn.stage, localArchiveUri)
                                    } else {
                                        provision(app, distro, txn.stage)
                                    }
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
                            txn.publish({ deleteStage(it) }, cleanup)
                        } catch (failure: Exception) {
                            // Recover using the durable phase, not an in-memory guess.
                            runCatching { LinuxMaintenanceTransaction.load(app, distro).recover({ deleteStage(it) }, cleanup) }
                                .onFailure(failure::addSuppressed)
                            throw failure
                        }
                    }
                }
                terminalStatus = LinuxInstallStatus(LinuxInstallPhase.READY, 100)
                if ((operation == LinuxMaintenanceOperation.INSTALL || operation == LinuxMaintenanceOperation.RESET) &&
                    distro.libc == RuntimeLibc.GLIBC && SharedTools.supported(app)
                ) {
                    runCatching {
                        val runtime = RuntimeEnvironments.independentLinux(app, distro)
                        SharedTools.installFromRepository(
                            app, SharedTool.NODE, licenseAccepted = false, requestedVersion = null, origin = runtime.identity,
                        )
                    }.onFailure { android.util.Log.w("LinuxEnvironmentManager", "Unable to queue Node.js installation", it) }
                }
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

internal fun LinuxEnvironmentManager.cancelImpl(distro: LinuxTerminalRuntime) {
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

/** Only paths belonging to this exact distro; never follow a cache symlink
 * or remove unidentified entries in the image cache. */
private fun LinuxEnvironmentManager.cleanupCommitted(context: Context, distro: LinuxTerminalRuntime, operation: LinuxMaintenanceOperation) {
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

internal fun LinuxEnvironmentManager.rootfsProblem(root: File, distro: LinuxTerminalRuntime): String? {
    if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) return "Missing or unsafe rootfs"
    for (path in listOf("/etc", "/root", "/usr", "/tmp")) {
        if (LinuxRootfsIdentity.resolve(root, path)?.isDirectory != true) return "Missing guest directory: $path"
    }
    return LinuxRootfsIdentity.incompatibility(root, distro.libc)
}

internal suspend fun LinuxEnvironmentManager.inspectEnvironmentImpl(context: Context, distro: LinuxTerminalRuntime): EnvironmentReport =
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
                    "Installation marker missing; recorded provenance available for repair"
                else "Installation marker or provenance invalid; image origin cannot be inferred"
            }
            else rootfsProblem(rootfs(app, distro), distro)
                ?: LinuxSystemBindings.hardlinkMetadata(rootfs(app, distro)).takeIf {
                    it !in setOf(
                        LinuxSystemBindings.HardlinkMetadata.CLEAR,
                        LinuxSystemBindings.HardlinkMetadata.AGCLIO_RT,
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
            image != distro.image && provenance?.startsWith("https-archive:") != true &&
                provenance != LinuxInstalledImageReceipt.SOURCE_LOCAL_ARCHIVE -> "OLD_IMAGE"
            else -> "INSTALLED"
        }
        val sourceDetail = when {
            provenance == "backup-unverified" ->
                "Restored backup: base image is declared by the archive, not independently verified OCI provenance"
            provenance == LinuxInstalledImageReceipt.SOURCE_LOCAL_ARCHIVE ->
                "Local archive: SHA-256 recorded for identification; download source was not independently verified"
            else -> null
        }
        EnvironmentReport(state, image, distro.image, admission.state, transaction ?: problem ?: sourceDetail,
            admission.tickets,
            runCatching { LinuxMaintenanceTransaction.environmentIdentity(app, distro) }.getOrNull())
    }

internal suspend fun LinuxEnvironmentManager.inspectExecutionTicketsImpl(context: Context, distro: LinuxTerminalRuntime, names: List<String>): List<String> =
    kotlinx.coroutines.withContext(Dispatchers.IO) {
        LinuxEnvironmentLease.diagnoseTickets(context.applicationContext, distro, names)
    }

/** Repair only app-owned generated system paths; never rebuild a guest
 * or infer its original image from a modified filesystem. */
internal fun LinuxEnvironmentManager.prepareCertificates(root: File) {
    runCatching { LinuxGuestCertificates.environment(root, emptyMap()) }
        .onFailure { android.util.Log.w("LinuxEnvironmentManager", "Guest CA preparation unavailable", it) }
}

private fun LinuxEnvironmentManager.repairManaged(context: Context, distro: LinuxTerminalRuntime) {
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
        LinuxSystemBindings.HardlinkMetadata.AGCLIO_RT,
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
private fun LinuxEnvironmentManager.bindRegistryFile(context: Context, distro: LinuxTerminalRuntime) =
    File(context.filesDir, "linux-executors/${distro.container}.binds")

private fun LinuxEnvironmentManager.recordedBindRoots(context: Context, distro: LinuxTerminalRuntime): List<File> {
    val file = bindRegistryFile(context, distro)
    return runCatching { Files.readAllLines(file.toPath()) }.getOrDefault(emptyList())
        .filter { it.startsWith("/") && '\u0000' !in it }
        .map(::File)
}

private val rememberedBindPathsCache = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()

/** Register every host directory that the guest mounted for this launch.
 *  Failure is not fatal: fixed project and Agent directories stay covered. */
internal fun LinuxEnvironmentManager.rememberBindRoots(context: Context, distro: LinuxTerminalRuntime, dirs: Collection<File>) {
    val rawPaths = dirs.map { it.absolutePath }
    if (rawPaths.isEmpty()) return
    val cached = rememberedBindPathsCache[distro.container]
    if (cached != null && rawPaths.all { it in cached }) return
    val canonical = dirs.mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
        .filter { it.isDirectory }
    if (canonical.isEmpty()) return
    try {
        synchronized(lock) {
            val previous = recordedBindRoots(context, distro)
            val merged = (previous + canonical).distinctBy { it.absolutePath }
                .takeLast(MAX_RECORDED_BINDS)
            val mergedPaths = merged.map { it.absolutePath }
            if (mergedPaths == previous.map { it.absolutePath }) {
                rememberedBindPathsCache[distro.container] = (mergedPaths + rawPaths).toSet()
                return
            }
            val file = bindRegistryFile(context, distro)
            val directory = checkNotNull(file.parentFile).toPath()
            Files.createDirectories(directory)
            val stage = Files.createTempFile(directory, ".binds-", ".tmp")
            try {
                Files.writeString(stage, mergedPaths.joinToString("\n") + "\n")
                Files.move(stage, file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                rememberedBindPathsCache[distro.container] = (mergedPaths + rawPaths).toSet()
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
private fun LinuxEnvironmentManager.persistentLinkDirs(context: Context, distro: LinuxTerminalRuntime): List<File> = buildList {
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
internal fun LinuxEnvironmentManager.recoverPersistentLinks(context: Context, distro: LinuxTerminalRuntime,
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
private fun LinuxEnvironmentManager.persistentLinkProblem(context: Context, distro: LinuxTerminalRuntime): String? {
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
