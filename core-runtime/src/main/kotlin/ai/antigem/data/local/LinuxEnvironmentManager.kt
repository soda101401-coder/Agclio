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
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject
import java.util.zip.GZIPInputStream

/** Requirements are bound before starting the requested command. */
enum class LinuxExecPolicy { DEFAULT, KERNEL_EXEC }

enum class LinuxInstallPhase {
    DOWNLOADING, EXTRACTING, VERIFYING, MAINTAINING, READY, FAILED, CANCELLED;
    val cancellable get() = this in setOf(DOWNLOADING, EXTRACTING, VERIFYING)
    val busy get() = cancellable || this == MAINTAINING
}
data class LinuxInstallStatus(val phase: LinuxInstallPhase, val percent: Int = 0, val error: String? = null)

/**
 * Independent official single-layer OCI rootfs provisioning.
 * Existing PRoot-Distro directories are never modified. No guest code runs during installation.
 * Only the fixed official images in LinuxTerminalRuntime are accepted, not arbitrary OCI imports.
 */
object LinuxEnvironmentManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val jobs = mutableMapOf<LinuxTerminalRuntime, Job>()
    private val activeCalls = mutableMapOf<Job, okhttp3.Call>()
    private val _states = MutableStateFlow<Map<LinuxTerminalRuntime, LinuxInstallStatus>>(emptyMap())
    val states = _states.asStateFlow()
    val dnsStates get() = RuntimeHostClient.dns

    private fun dnsState(context: Context, distro: LinuxTerminalRuntime, operation: String,
        servers: List<String>? = null): LinuxDnsState = if (RuntimeHostService.isRuntimeProcess(context)) {
        when (operation) {
            "prepare" -> LinuxGuestDns.prepare(context, distro)
            "configure" -> LinuxGuestDns.configure(context, distro, servers)
            "guest" -> LinuxGuestDns.guest(context, distro)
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
    fun takeOverDns(context: Context, distro: LinuxTerminalRuntime, servers: List<String>? = null) =
        dnsState(context, distro, "takeover", servers)
    fun restoreDns(context: Context, distro: LinuxTerminalRuntime) = dnsState(context, distro, "restore")
    fun unregisterDns(distro: LinuxTerminalRuntime) = RuntimeHostClient.unregisterDns(distro)
    fun stopDnsObservation() = RuntimeHostClient.disconnect()

    suspend fun inspectNetwork(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy): LinuxNetworkReport =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            if (RuntimeHostService.isRuntimeProcess(context)) LinuxNetworkDiagnostics.inspect(context, distro, policy)
            else checkNotNull(RuntimeHostClient.dnsCall(context, distro, "inspect", policy = policy)
                .getSerializable("report", LinuxNetworkReport::class.java))
        }

    private val http = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS).build()
    private const val MAX_COMPRESSED = 200L * 1024 * 1024
    private const val MAX_EXPANDED = 2L * 1024 * 1024 * 1024
    private const val MAX_ENTRIES = 250_000

    private fun base(context: Context) = File(context.filesDir.canonicalFile, "linux-runtimes")
    private fun location(context: Context, distro: LinuxTerminalRuntime) = File(base(context), distro.container)
    internal fun rootfs(context: Context, distro: LinuxTerminalRuntime) = File(location(context, distro), "rootfs")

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

    suspend fun prepareCliReuse(context: Context, distro: LinuxTerminalRuntime) =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            LinuxEnvironmentLease.use(context, distro).use { SharedCliReuse.prepare(context, distro) }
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
        LinuxEnvironmentLease.maintenance(app, distro).use {
            require(LinuxMaintenanceTransaction.environmentIdentity(app, distro) == expectedIdentity) {
                "Environment changed after confirmation; inspect and confirm again"
            }
            if (expectedIdentity != null) require(LinuxSystemBindings.hardlinkMetadata(rootfs(app, distro)) ==
                LinuxSystemBindings.HardlinkMetadata.CLEAR) { "Unsupported target hardlink metadata" }
            val txn = LinuxMaintenanceTransaction.begin(app, distro, LinuxMaintenanceOperation.RESTORE, image)
            val cleanup: (LinuxMaintenanceOperation) -> Unit = { cleanupCommitted(app, distro, it) }
            try {
                prepare(txn.stage)
                val root = txn.stage.resolve("rootfs").toFile()
                require(LinuxSystemBindings.hardlinkMetadata(root) == LinuxSystemBindings.HardlinkMetadata.CLEAR)
                require(rootfsProblem(root, distro) == null) { rootfsProblem(root, distro) ?: "Invalid guest" }
                LinuxInstalledImageReceipt.create(txn.stage, distro, image, fromBackup = true)
                LinuxInstalledImageReceipt.writeMarker(txn.stage, image)
                currentCoroutineContext().ensureActive()
                onCommit()
                currentCoroutineContext().ensureActive()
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
                    if (operation == LinuxMaintenanceOperation.RECOVER && !automatic)
                        LinuxEnvironmentLease.recoverTickets(app, distro)
                    LinuxEnvironmentLease.maintenance(app, distro).use {
                        if (expectedIdentity != null)
                            require(LinuxMaintenanceTransaction.environmentIdentity(app, distro) == expectedIdentity) {
                                "Environment changed after confirmation; inspect and confirm again"
                            }
                        val cleanup: (LinuxMaintenanceOperation) -> Unit = { cleanupCommitted(app, distro, it) }
                        if (operation == LinuxMaintenanceOperation.RECOVER) {
                            if (LinuxMaintenanceTransaction.pending(app, distro))
                                LinuxMaintenanceTransaction.load(app, distro).recover(::deleteStage, cleanup)
                        } else {
                            if (operation != LinuxMaintenanceOperation.INSTALL) {
                                require(LinuxSystemBindings.hardlinkMetadata(rootfs(app, distro)) ==
                                    LinuxSystemBindings.HardlinkMetadata.CLEAR) { "Unknown or managed hardlink backing; destructive operation refused" }
                            }
                            val txn = LinuxMaintenanceTransaction.begin(app, distro, operation)
                            try {
                                when (operation) {
                                    LinuxMaintenanceOperation.REPAIR -> repairManaged(app, distro)
                                    LinuxMaintenanceOperation.INSTALL, LinuxMaintenanceOperation.RESET -> provision(app, distro, txn.stage)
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
                    terminalStatus = LinuxInstallStatus(LinuxInstallPhase.FAILED, error = failure.message ?: "Maintenance failed")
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
                job.cancel()
                activeCalls[job]?.cancel()
            }
        }
    }

    /** Track the entire response-body lifetime, not just receipt of headers.
     * Cancellation closes the actual socket; the lease is retained until the
     * blocked reader unwinds and transaction recovery finishes. */
    private suspend fun <T> withRegistryResponse(request: Request, block: suspend (okhttp3.Response) -> T): T {
        val job = checkNotNull(currentCoroutineContext()[Job])
        val call = http.newCall(request)
        synchronized(lock) {
            job.ensureActive()
            check(job !in activeCalls)
            activeCalls[job] = call
        }
        try {
            return call.execute().use { block(it) }
        } catch (failure: IOException) {
            job.ensureActive()
            throw failure
        } finally {
            synchronized(lock) { if (activeCalls[job] === call) activeCalls.remove(job) }
        }
    }

    private suspend fun provision(context: Context, distro: LinuxTerminalRuntime, stage: Path) {
        require(Files.isDirectory(stage, NOFOLLOW_LINKS))
        run {
            val repo = "library/" + distro.image.substringBefore(':')
            val digest = distro.image.substringAfter('@')
            require(repo.matches(Regex("library/[a-z]+")) && validDigest(digest))
            val tokenUrl = "https://auth.docker.io/token?service=registry.docker.io&scope=repository:$repo:pull"
            val token = JSONObject(String(readSmall(tokenUrl), Charsets.UTF_8)).getString("token")
            val registry = "https://registry-1.docker.io/v2/$repo"
            val manifest = verifiedJson("$registry/manifests/$digest", token, digest, true)
            val layer = singleGzipLayer(manifest)
            val configDigest = manifest.getJSONObject("config").getString("digest")
            val config = verifiedJson("$registry/blobs/$configDigest", token, configDigest)
            require(config.getString("architecture") == "arm64" && config.getString("os") == "linux") {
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
            downloadVerified("$registry/blobs/${layer.first}", token, layer.first, layer.second, archive) { percent ->
                update(distro, LinuxInstallStatus(LinuxInstallPhase.DOWNLOADING, percent))
            }
            update(distro, LinuxInstallStatus(LinuxInstallPhase.EXTRACTING))
            val root = Files.createDirectory(stage.resolve("rootfs"))
            extract(archive, root)
            // Keep the verified layer for reset/retry; remove only recognized old cache entries.
            cache.listFiles()?.filter { it.name != archive.name &&
                it.name.matches(Regex("[a-f0-9]{64}\\.blob(\\.partial)?")) &&
                Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }?.forEach { Files.deleteIfExists(it.toPath()) }
            update(distro, LinuxInstallStatus(LinuxInstallPhase.VERIFYING))
            require(rootfsProblem(root.toFile(), distro) == null) { rootfsProblem(root.toFile(), distro) ?: "Invalid guest" }
            LinuxGuestDnsFiles.writePolicy(root.toFile(), null)
            LinuxInstalledImageReceipt.create(stage, distro, distro.image)
            LinuxInstalledImageReceipt.writeMarker(stage, distro.image)
            currentCoroutineContext().ensureActive()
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
                        it != LinuxSystemBindings.HardlinkMetadata.CLEAR
                    }?.let { "Hardlink metadata: $it" }
            val state = when {
                admission.state == "MAINTENANCE" -> "MAINTENANCE"
                admission.state == "IN_USE_OR_MAINTENANCE" -> admission.state
                transaction != null -> "INTERRUPTED"
                admission.state != "IDLE" -> admission.state
                !exists -> "NOT_INSTALLED"
                problem != null -> "DAMAGED"
                !supported(app) -> "EXECUTOR_UNAVAILABLE"
                image != distro.image -> "OLD_IMAGE"
                else -> "INSTALLED"
            }
            val sourceDetail = if (image != null) runCatching {
                LinuxInstalledImageReceipt.source(location(app, distro).toPath(), distro)
            }.getOrNull()?.takeIf { it == "backup-unverified" }?.let {
                "Restored backup: base image is declared by the archive, not independently verified OCI provenance"
            } else null
            EnvironmentReport(state, image, distro.image, admission.state, transaction ?: problem ?: sourceDetail,
                if (admission.tickets.isNotEmpty()) LinuxEnvironmentLease.diagnoseTickets(app, distro, admission.tickets) else emptyList(),
                runCatching { LinuxMaintenanceTransaction.environmentIdentity(app, distro) }.getOrNull())
        }

    /** Repair only app-owned generated system paths; never rebuild a guest
     * or infer its original image from a modified filesystem. */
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
        require(LinuxSystemBindings.hardlinkMetadata(root) == LinuxSystemBindings.HardlinkMetadata.CLEAR)
        require(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS) &&
            listOf("/etc", "/root", "/usr").all { LinuxRootfsIdentity.resolve(root, it)?.isDirectory == true }) {
            "Guest system directories require manual repair"
        }
        require(LinuxRootfsIdentity.incompatibility(root, distro.libc) == null) {
            "Guest ELF or loader damage requires manual recovery"
        }
        LinuxSystemBindings.prepareGuestDevices(root)
        require(rootfsProblem(root, distro) == null) { rootfsProblem(root, distro) ?: "Guest damage requires manual recovery" }
        if (!LinuxInstalledImageReceipt.present(env))
            LinuxInstalledImageReceipt.create(env, distro, image)
        if (existing == null) LinuxInstalledImageReceipt.writeMarker(env, image)
        // DNS is repaired by its existing explicit ownership-aware operations
        // after the maintenance writer gate is released.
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

    private suspend fun readSmall(url: String, token: String? = null, manifest: Boolean = false): ByteArray =
        withRegistryResponse(request(url, token, manifest)) { response ->
            if (!response.isSuccessful) throw IOException("Registry HTTP ${response.code}")
            val bytes = response.body?.byteStream()?.readNBytes(1024 * 1024 + 1) ?: throw IOException("Empty response")
            require(bytes.size <= 1024 * 1024) { "Registry metadata is too large" }
            bytes
        }

    private suspend fun verifiedJson(url: String, token: String, expected: String, manifest: Boolean = false): JSONObject {
        require(validDigest(expected))
        val bytes = readSmall(url, token, manifest)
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
        url: String, token: String?, expected: String, size: Long, file: File, progress: (Int) -> Unit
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
                withRegistryResponse(req) { response ->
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
                        if (response.code != 200) throw IOException("Registry HTTP ${response.code}")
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
                                val count = input.read(buffer)
                                if (count < 0) break
                                require(count.toLong() <= size - received) { "Image exceeds declared size" }
                                output.write(buffer, 0, count)
                                received += count
                                val percent = (received * 100 / size).toInt()
                                if (percent != last) { progress(percent); last = percent }
                            }
                        }
                    }
                    require(received == size) { "Incomplete image layer; partial retained for retry" }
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
    private suspend fun extract(archive: File, root: Path) {
        val links = mutableListOf<Link>()
        val modes = mutableMapOf<Path, Int>()
        val occupied = mutableSetOf<Path>()
        var entries = 0
        var expanded = 0L
        TarArchiveInputStream(GZIPInputStream(archive.inputStream().buffered())).use { tar ->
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
        policy: LinuxExecPolicy = LinuxExecPolicy.DEFAULT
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

    /**
     * Shared host CLI credential directories mounted into every independent Linux guest so switching
     * between Termux, PRoot, and Crest preserves login state for AGY, Claude, Codex, and OpenCode.
     */
    private fun sharedAuthBinds(context: Context, root: File): List<String> {
        val hostHome = File(context.filesDir.canonicalFile, "home")
        if (!hostHome.isDirectory) hostHome.mkdirs()
        val dirs = listOf(
            ".gemini" to "/root/.gemini",
            ".claude" to "/root/.claude",
            ".codex" to "/root/.codex",
            ".local/share/opencode" to "/root/.local/share/opencode",
        )
        return buildList {
            for ((rel, guest) in dirs) {
                val hostDir = File(hostHome, rel)
                if (!hostDir.exists()) hostDir.mkdirs()
                if (!hostDir.isDirectory || ':' in hostDir.path || '\n' in hostDir.path) continue
                val guestDir = File(root, guest.removePrefix("/"))
                if (!Files.exists(guestDir.toPath(), NOFOLLOW_LINKS)) guestDir.mkdirs()
                add("${hostDir.absolutePath}:$guest")
            }
            val claudeJson = File(hostHome, ".claude.json")
            if (claudeJson.isFile && ':' !in claudeJson.path && '\n' !in claudeJson.path) {
                val guestFile = File(root, "root/.claude.json")
                guestFile.parentFile?.let { if (!Files.exists(it.toPath(), NOFOLLOW_LINKS)) it.mkdirs() }
                if (!Files.exists(guestFile.toPath(), NOFOLLOW_LINKS)) runCatching { guestFile.createNewFile() }
                add("${claudeJson.absolutePath}:/root/.claude.json")
            }
        }
    }

    internal val GUEST_PATH = SharedTools.cliHomePath("/root") + ":/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

    internal fun guestArgv(argv: List<String>): List<String> =
        if (argv.first().startsWith("/")) argv
        else listOf("/bin/sh", "-c", "exec \"${'$'}@\"", "sh") + argv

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

    internal fun executorFiles(context: Context, executor: LinuxExecutor): List<File> {
        val native = File(context.applicationInfo.nativeLibraryDir)
        return when (executor) {
            LinuxExecutor.CREST -> listOf(File(native, "libcrest_chroot.so"))
            LinuxExecutor.PROOT -> listOf("libagclio_proot.so", "libagclio_proot_loader.so",
                "libagclio_proot_talloc.so", "libagclio_proot_shmem.so").map { File(native, it) }
        }
    }

    private fun prootExecutable(context: Context): File? =
        executorFiles(context, LinuxExecutor.PROOT).first().takeIf {
            LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.PROOT)
        }

    fun canExecute(context: Context, policy: LinuxExecPolicy): Boolean =
        canInstall() && RustProcessRuntime.packaged(context) &&
            LinuxTerminalRuntime.isExecutorPackaged(context,
                if (policy == LinuxExecPolicy.DEFAULT) LinuxExecutor.CREST else LinuxExecutor.PROOT)

    fun executorAvailability(context: Context, distro: LinuxTerminalRuntime): LinuxExecutorAvailability {
        val image = installedImage(context, distro)
        return LinuxExecutorAvailability(image != null, canInstall(), RustProcessRuntime.packaged(context),
            LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.CREST),
            LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.PROOT),
            LinuxSystemBindings.hardlinkMetadata(rootfs(context, distro)).name,
            Build.SUPPORTED_ABIS.firstOrNull(), Build.VERSION.SDK_INT, System.getProperty("os.version"),
            runCatching { Os.sysconf(android.system.OsConstants._SC_PAGESIZE) }.getOrNull(), image, distro.libc, LinuxExecutor.entries.associateWith { executor ->
                executorFiles(context, executor).map { file ->
                    LinuxExecutorArtifact(file.name, file.absolutePath, file.length(), file.lastModified())
                }
            })
    }

    /** Preflight only. No shared mounts or user argv. */
    fun selectExecutor(context: Context, distro: LinuxTerminalRuntime,
        preference: LinuxExecutorPreference,
        requirements: LinuxExecutorRequirements = LinuxExecutorRequirements()): LinuxExecutorSelection {
        val availability = executorAvailability(context, distro)
        val root = rootfs(context, distro)
        val lease = if (availability.rootfsInstalled) LinuxEnvironmentLease.use(context, distro) else null
        return try {
            LinuxPreparationGate.withLock(context, distro) {
            val nativeTools = NativeToolPackages.verifiedGuestTools(root, distro)
            val mappedRequirements = requirements.copy(sharedTools = requirements.sharedTools - nativeTools.keys)
            LinuxExecutorSelector.select(availability, preference, mappedRequirements) { executor ->
            var hostReady: Boolean? = null
            try {
                if (LinuxSystemBindings.hardlinkMetadata(root) != LinuxSystemBindings.HardlinkMetadata.CLEAR)
                    return@select LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.HARDLINK_METADATA)
                SharedTools.missingRequirements(context, distro, LinuxExecutorSelector.policy(executor), requirements)?.let {
                    return@select LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.COMPONENT_MAPPING, detail = it)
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
                    (if (executor == LinuxExecutor.PROOT) mapOf("PROOT_LOADER" to binaries[1].absolutePath,
                        "LD_LIBRARY_PATH" to binary.parentFile!!.absolutePath)
                    else mapOf("TMPDIR" to LinuxSystemBindings.executorScratch(context.cacheDir, distro.container).absolutePath))
                val hostPlan = LocalPtyLaunch(binary.absolutePath, context.filesDir.absolutePath,
                    arrayOf(binary.absolutePath, if (executor == LinuxExecutor.CREST) "--probe" else "-V"),
                    hostEnv.map { it.key + "=" + it.value }.toTypedArray())
                LinuxCompatibility.hostCheck(context, executor, binaries, hostPlan)
                hostReady = true
                LinuxRootfsIdentity.incompatibility(root, distro.libc)?.let {
                    return@select LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.ROOTFS_INCOMPATIBLE,
                        detail = it, hostReady = true)
                }
                var capabilities = emptyMap<String, String>()
                val mode = if (executor == LinuxExecutor.CREST) {
                    LinuxCompatibility.crestMode(context, root, binary, distro = distro) { fileBacked ->
                        val args = buildList {
                            add(binary.absolutePath)
                            if (fileBacked) add("--file-backed")
                            add(root.absolutePath)
                            addAll(listOf("/bin/sh", "-c", "printf '%s\\n' agclio-crest=ready"))
                        }
                        LocalPtyLaunch(binary.absolutePath, context.filesDir.absolutePath, args.toTypedArray(),
                            hostEnv.map { it.key + "=" + it.value }.toTypedArray())
                    }
                } else {
                    val loader = binaries[1]
                    LinuxSystemBindings.prepareGuestDevices(root)
                    val identity = LinuxSystemBindings.guestIdentity(root, mapOf("PATH" to GUEST_PATH, "TERM" to "xterm-256color"))
                    val compatible = LinuxCompatibility.prootMode(context, root, binary, loader, distro = distro) { mode, backing, probe ->
                        prootPlan(context, root, probe, "", "", "/", identity, mode, distro.libc,
                            isolatedProbe = true, hardlinkBacking = backing)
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
        }.copy(requirements = requirements).also { selection ->
            runCatching { writeEnvProfile(context, distro, selection) }
        }
            }
        } finally { lease?.close() }
    }

    /** Lightweight env-profile.json snapshot capturing validated Crest & PRoot
     * capabilities and modes for the current environment identity. Reuses
     * existing LinuxCompatibility cache & invalidation without re-probing. */
    private fun writeEnvProfile(context: Context, distro: LinuxTerminalRuntime, selection: LinuxExecutorSelection) {
        val envIdentity = LinuxMaintenanceTransaction.environmentIdentity(context, distro) ?: return
        val dir = rootfs(context, distro).parentFile ?: return
        if (!dir.isDirectory) return
        val crestAttempt = selection.attempts.firstOrNull { it.executor == LinuxExecutor.CREST }
        val prootAttempt = selection.attempts.firstOrNull { it.executor == LinuxExecutor.PROOT }
        val payload = org.json.JSONObject()
            .put("schema", 1)
            .put("environmentIdentity", envIdentity)
            .put("distro", distro.container)
            .put("libc", distro.libc.name.lowercase())
            .put("rootfs", rootfs(context, distro).absolutePath)
            .put("selectedExecutor", selection.executor?.id ?: org.json.JSONObject.NULL)
            .put("selectedMode", selection.selected?.mode?.name ?: org.json.JSONObject.NULL)
            .put("crest", org.json.JSONObject()
                .put("available", crestAttempt?.mode != null)
                .put("mode", crestAttempt?.mode?.name ?: org.json.JSONObject.NULL)
                .put("fileBacked", crestAttempt?.mode == LinuxExecutorMode.CREST_FILE_BACKED))
            .put("proot", org.json.JSONObject()
                .put("available", prootAttempt?.mode != null)
                .put("mode", prootAttempt?.mode?.name ?: org.json.JSONObject.NULL)
                .put("compatible", prootAttempt?.mode == LinuxExecutorMode.PROOT_COMPATIBLE))
            .put("updatedAtMs", System.currentTimeMillis())
        val target = File(dir, "env-profile.json")
        val tmp = File(dir, ".env-profile.json.tmp")
        tmp.writeText(payload.toString())
        tmp.renameTo(target)
    }

    private fun prootPlan(
        context: Context, root: File, argv: List<String>, workspace: String, projects: String,
        guestCwd: String, guestEnv: Map<String, String>, compatibility: Boolean, libc: RuntimeLibc,
        isolatedProbe: Boolean = false, hardlinkBacking: File? = null
    ): LocalPtyLaunch {
        val native = File(context.applicationInfo.nativeLibraryDir)
        val executable = checkNotNull(prootExecutable(context)) { "This command requires the packaged kernel-exec backend" }
        val loader = File(native, "libagclio_proot_loader.so")

        LinuxSystemBindings.prepareGuestDevices(root)
        val scratch = LinuxSystemBindings.executorScratch(context.cacheDir, requireNotNull(root.parentFile).name)
        val effectiveGuestEnv = if (compatibility && libc == RuntimeLibc.GLIBC && guestEnv["GLIBC_TUNABLES"] == null)
            guestEnv + ("GLIBC_TUNABLES" to "glibc.pthread.rseq=0")
        else guestEnv
        val procBinds = LinuxSystemBindings.prepareProcFallbacks(
            root, File("/proc"), LinuxSystemBindings.bootTimeSeconds)
        val args = buildList {
            // Fake UID/GID is guest-only; Android still runs as the app UID.
            addAll(listOf("proot", "-0", "-r", root.absolutePath))
            add("--sysvipc")
            if (hardlinkBacking != null) {
                require(isolatedProbe)
                add("--link2symlink")
                val backing = hardlinkBacking.canonicalPath
                addAll(listOf("-b", "$backing:$backing"))
                // Keep the probe's source files and backing on the same private
                // filesystem, without using an existing guest /tmp or workspace.
                addAll(listOf("-b", "$backing:/tmp"))
            }
            LinuxSystemBindings.deviceBinds(File("/dev")).forEach { addAll(listOf("-b", it)) }
            // Preserve live process directories; overlay only unreadable global entries.
            addAll(listOf("-b", "/proc"))
            procBinds.forEach { addAll(listOf("-b", it)) }
            if (!isolatedProbe) {
                addAll(listOf("-b", "$projects:$GUEST_PROJECTS"))
                if (workspace.isNotEmpty()) addAll(listOf("-b", "$workspace:/workspace"))
                sharedAuthBinds(context, root).forEach { addAll(listOf("-b", it)) }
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
            (hardlinkBacking?.let { mapOf("PROOT_L2S_DIR" to it.canonicalPath) } ?: emptyMap())
        return LocalPtyLaunch(executable.absolutePath, context.filesDir.absolutePath,
            args.toTypedArray(), environment.map { "${it.key}=${it.value}" }.toTypedArray())
    }

    internal const val GUEST_BRIDGE = "/opt/agclio/bridge/agy_ide_bridge"

    internal fun launchPlan(
        context: Context, distro: LinuxTerminalRuntime, request: RuntimeLaunchRequest,
        policy: LinuxExecPolicy, tools: SharedTools.Binding,
        requirements: LinuxExecutorRequirements = LinuxExecutorRequirements(),
        pinnedMode: LinuxExecutorMode? = null,
    ): LocalPtyLaunch = LinuxPreparationGate.withLock(context, distro) {
        require(installed(context, distro) && RustProcessRuntime.packaged(context)) {
            "Linux environment or host supervisor unavailable"
        }
        val root = rootfs(context, distro)
        val metadata = LinuxSystemBindings.hardlinkMetadata(root)
        require(metadata == LinuxSystemBindings.HardlinkMetadata.CLEAR) { "Rootfs hardlink metadata is not accepted: " + metadata }
        require(tools.compatibleWith(policy, distro.libc)) { "Shared component binding does not match selected executor/libc" }
        require(canExecute(context, policy)) { "Selected Linux executor unavailable" }
        val mode = pinnedMode ?: run {
            val preflight = selectExecutor(context, distro, LinuxExecutorSelector.preference(policy),
                requirements)
            checkNotNull(preflight.selected?.mode) { preflight.reason }
        }
        tools.requireComponents(requirements)
        val workspace = request.workspace?.canonicalFile?.also {
            require(it.parentFile != null && it.isDirectory && it.canExecute() &&
                ':' !in it.path && '\n' !in it.path) { "Workspace cannot be mapped" }
        }?.path.orEmpty()
        val projects = sharedProjects(context)
        // Network integration is optional for process creation. A resolver or
        // proxy failure must not prevent even an offline CLI from starting.
        val httpsProxy = try {
            if (RuntimeHostService.isRuntimeProcess(context))
                LinuxGuestDns.prepareLaunchProxy(context, distro)
            else RuntimeHostClient.dnsCall(context, distro, "prepare-launch").getString("https_proxy")
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w("LinuxEnvironmentManager", "Guest network integration unavailable: " + failure.javaClass.simpleName)
            null
        }
        val guestEnv = buildMap {
            putAll(LinuxHttpsProxy.environment(httpsProxy, request.environment))
            try {
                putAll(LinuxGuestCertificates.environment(root, request.environment))
            } catch (failure: Exception) {
                android.util.Log.w("LinuxEnvironmentManager", "Guest CA fallback unavailable: " + failure.javaClass.simpleName)
            }
            put("HOME", "/root")
            put("PATH", tools.path(GUEST_PATH))
            val guestHome = File(rootfs(context, distro), "root")
            if (SharedTools.readInstalledCliVersion(guestHome, "agy") != null) put("AGY_CLI_DISABLE_AUTO_UPDATE", "true")
            if (SharedTools.readInstalledCliVersion(guestHome, "opencode") != null) put("OPENCODE_DISABLE_AUTOUPDATE", "1")
            // The app owns this release. Do not let background self-update replace it.
            if (SharedTools.readInstalledCliVersion(guestHome, "claude") != null) put("DISABLE_AUTOUPDATER", "1")
            put("TERM", "xterm-256color")
            put("TMPDIR", "/tmp")
            tools.guestRoot(SharedTool.JAVA).takeIf(String::isNotEmpty)?.let { put("JAVA_HOME", it) }
            tools.guestRoot(SharedTool.GIT).takeIf(String::isNotEmpty)?.let {
                put("GIT_EXEC_PATH", "$it/libexec/git-core")
                put("GIT_TEMPLATE_DIR", "$it/share/git-core/templates")
                put("GIT_SSL_CAINFO", "$it/ssl/cacert.pem")
            }
            tools.sdk?.let { sdk ->
                put("ANDROID_HOME", sdk.guestRoot)
                put("ANDROID_SDK_ROOT", sdk.guestRoot)
                sdk.guestNdkBuild?.let { put("ANDROID_NDK_HOME", it) }
            }
        }
        // Use the same guest identity for both executors. IndependentLinux exposes
        // /root as its HOME; explicit per-launch overrides still take precedence.
        val identity = LinuxSystemBindings.guestIdentity(root, guestEnv)
        val finalIdentity = LinuxSystemBindings.guestIdentity(root, guestEnv + request.environment)
        val guestCwd = request.workingDirectory ?: if (workspace.isEmpty()) finalIdentity.getValue("HOME") else "/workspace"
        val command = guestArgv(request.argv)
        if (policy == LinuxExecPolicy.KERNEL_EXEC) {
            require(tools.mounts.isEmpty() && tools.sdk == null) { "PRoot does not provide read-only shared mounts" }
            val executor = checkNotNull(prootExecutable(context)) { "The packaged PRoot executor is unavailable" }
            val compatibility = mode == LinuxExecutorMode.PROOT_COMPATIBLE
            val nodeBinary = tools.nativeTools[SharedTool.NODE] ?: tools.privateTools[SharedTool.NODE]?.let { "$it/bin/node" }
            val nodeEnvironment = nodeBinary?.let { binary ->
                LinuxCompatibility.nodeEnvironment(context, root, executor, File(root, binary.removePrefix("/")), binary,
                    mode, SharedTool.NODE in requirements.sharedTools, distro = distro) { probe, flags ->
                    prootPlan(context, root, probe, "", projects, identity.getValue("HOME"), identity + flags, compatibility, distro.libc)
                }
            }.orEmpty()
            return@withLock prootPlan(context, root, command, workspace, projects, guestCwd,
                finalIdentity + nodeEnvironment + request.environment, compatibility, distro.libc)
        }
        val crest = distro.crestExecutable(context)
        fun crestPlan(argv: List<String>, environment: Map<String, String>, cwd: String, mappedWorkspace: String): LocalPtyLaunch {
            val args = buildList {
                add(crest.absolutePath)
                if (mode == LinuxExecutorMode.CREST_FILE_BACKED) add("--file-backed")
                addAll(listOf("--work-dir", cwd))
                environment.forEach { (key, value) -> addAll(listOf("--env", "$key=$value")) }
                addAll(listOf("--bind", "$projects:$GUEST_PROJECTS"))
                if (mappedWorkspace.isNotEmpty()) addAll(listOf("--bind", "$mappedWorkspace:/workspace"))
                sharedAuthBinds(context, root).forEach { addAll(listOf("--bind", it)) }
                (tools.mounts + tools.sdk?.mounts.orEmpty()).forEach { addAll(listOf("--bind", "${it.source}:${it.guest}:ro")) }
                add(root.absolutePath)
                addAll(argv)
            }
            val hostEnvironment = AndroidHostRuntime.environment(context) +
                ("TMPDIR" to LinuxSystemBindings.executorScratch(context.cacheDir, distro.container).absolutePath)
            return LocalPtyLaunch(crest.absolutePath, context.filesDir.absolutePath, args.toTypedArray(),
                hostEnvironment.map { "${it.key}=${it.value}" }.toTypedArray())
        }
        val node = tools.mounts.firstOrNull { it.guest == tools.guestRoot(SharedTool.NODE) }
        val nativeNode = tools.nativeTools[SharedTool.NODE]
        val nodeSource = nativeNode?.let { File(root, it.removePrefix("/")) } ?: node?.let { File(it.source, "bin/node") }
        val nodePath = nativeNode ?: node?.let { "${it.guest}/bin/node" }
        val nodeEnvironment = if (nodeSource != null && nodePath != null) {
            LinuxCompatibility.nodeEnvironment(context, root, crest, nodeSource, nodePath,
                mode, SharedTool.NODE in requirements.sharedTools, distro = distro) { probe, flags ->
                crestPlan(probe, identity + flags, identity.getValue("HOME"), "")
            }
        } else emptyMap()
        crestPlan(command, finalIdentity + nodeEnvironment + request.environment, guestCwd, workspace)
    }
}
