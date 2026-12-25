package ai.antigem.data.local

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal object LinuxCompatibility {
    private data class Key(
        val device: String, val kernel: String?, val abi: List<String>, val pageSize: Long?,
        val packageName: String, val targetSdk: Int, val uid: Int, val securityContext: String?, val apk: List<Stamp>,
        val files: List<Stamp>
    )
    internal data class Stamp(val path: String, val canonical: String?, val length: Long, val modified: Long,
        val device: Long?, val inode: Long?, val changed: Long?)
    internal fun stamp(file: File): Stamp {
        val stat = runCatching { android.system.Os.stat(file.absolutePath) }.getOrNull()
        return Stamp(file.absolutePath, runCatching { file.canonicalPath }.getOrNull(),
            file.length(), file.lastModified(), stat?.st_dev, stat?.st_ino, stat?.st_ctime)
    }
    private fun rootFiles(root: File) = LinuxRootfsIdentity.keyFiles(root).toTypedArray()
    private fun prootKey(context: Context, root: File, executor: File, loader: File) = key(context, *rootFiles(root),
        *listOf("/usr/bin/flock", "/usr/bin/dpkg", "/usr/bin/apt-get").mapNotNull { LinuxRootfsIdentity.resolve(root, it) }.toTypedArray(), executor, loader,
        File(executor.parentFile, "libagclio_proot_talloc.so"), File(executor.parentFile, "libagclio_proot_shmem.so"), File(executor.parentFile, "libagclio_runtime_core.so"))
    internal data class CrestObservation(val mode: LinuxExecutorMode, val capabilities: Map<String, String>)
    private val crestModes = ConcurrentHashMap<Key, CrestObservation>()
    private fun crestKey(context: Context, root: File, executor: File) = key(context, *rootFiles(root),
        LinuxSystemBindings.executorOwnerFile(root), executor, File(executor.parentFile, "libagclio_runtime_core.so"))

    internal data class BurrowObservation(val mode: LinuxExecutorMode, val capabilities: Map<String, String>)
    private val burrowModes = ConcurrentHashMap<Key, BurrowObservation>()
    private val rootModes = ConcurrentHashMap<Key, BurrowObservation>()
    private fun burrowKey(context: Context, root: File, executor: File) = key(context, *rootFiles(root),
        LinuxSystemBindings.executorOwnerFile(root), executor, File(executor.parentFile, "libagclio_runtime_core.so"))

    private fun decodeFilesystemCapabilities(output: String): Map<String, String>? {
        if (output.lineSequence().none { it == "agclio-filesystem=ready" } ||
            result(output, "identity") != Capability.AVAILABLE) return null
        return mapOf(
            "hardlinks" to when (hardLinkResult(output)) {
                HardLinks.AVAILABLE -> HardLinks.AVAILABLE.name
                HardLinks.UNAVAILABLE -> HardlinkState.UNAVAILABLE.name
                HardLinks.UNKNOWN -> HardlinkState.UNKNOWN.name
            },
            "identity" to result(output, "identity").name,
            "permissions" to result(output, "permissions").name,
            "fileLocks" to result(output, "flock").name,
            "packagePrerequisites" to result(output, "package-prerequisites").name
        )
    }

    internal val CREST_DEFAULT_MODE = LinuxExecutorMode.CREST_NORMAL
    /**
     * AoT svc #0 rewrite (`-R` / `--rewrite`) is disabled by default: real-device
     * retesting on Xiaomi 17 Pro reproduced 5/5 Go SIGSEGV crashes (exit 139) and
     * regressions in `exec_true_ms` (0.94x) and `runtime_cold_ms` (0.88x).
     */
    internal const val CREST_REWRITE_DEFAULT_ENABLED = false
    // Prefer CREST_NORMAL (map_anon with EACCES fallback) without -R over
    // --file-backed, which hard-fails 4 KB-aligned guest ELFs on 16 KB Android 15+ devices.
    internal val CREST_PROBE_CANDIDATES: List<Pair<Boolean, Boolean>> = listOf(
        false to false,
        true to false
    )

    internal fun decodeCrestResult(value: String): CrestObservation? {
        val parts = value.split('\n', limit = 2)
        if (parts.size != 2) return null
        val header = parts[0].split(',')
        if (header.size !in 1..2) return null
        val backed = header[0].toBooleanStrictOrNull() ?: return null
        val rewrite = if (header.size == 2) {
            header[1].toBooleanStrictOrNull() ?: return null
        } else {
            !backed && result(parts[1], "rewrite") == Capability.AVAILABLE
        }
        if (backed && rewrite) return null
        val capabilities = decodeFilesystemCapabilities(parts[1]) ?: return null
        val rewriteState = when {
            rewrite -> Capability.AVAILABLE.name
            header.size == 2 || backed -> Capability.UNAVAILABLE.name
            else -> result(parts[1], "rewrite").name
        }
        return CrestObservation(
            if (backed) LinuxExecutorMode.CREST_FILE_BACKED else LinuxExecutorMode.CREST_NORMAL,
            capabilities + ("rewrite" to rewriteState)
        )
    }

    internal fun decodeBurrowResult(output: String): BurrowObservation? {
        val capabilities = decodeFilesystemCapabilities(output) ?: return null
        val roState = when {
            output.lineSequence().any { it == "read-only-mappings=unsupported" || it == "readOnlyMappings=unsupported" } ->
                "UNSUPPORTED"
            result(output, "read-only-mappings") != Capability.UNKNOWN ->
                result(output, "read-only-mappings").name
            result(output, "readOnlyMappings") != Capability.UNKNOWN ->
                result(output, "readOnlyMappings").name
            else -> Capability.AVAILABLE.name
        }
        return BurrowObservation(LinuxExecutorMode.BURROW_NORMAL, capabilities + ("readOnlyMappings" to roState))
    }
    internal class ProbeCleanupUncertain(message: String) : java.io.IOException(message)
    internal class HostProbeFailed(message: String) : java.io.IOException(message)
    private val hostChecks = ConcurrentHashMap<Key, String>()

    internal data class BurrowHostProbe(
        val version: String?,
        val capabilities: Map<String, String>
    )

    private val HOST_VERSION_REGEX = Regex("""(?i)\b(?:proot|crest(?:-chroot)?|burrow|agclio-root-chroot)\s+v?[0-9]+(?:\.[0-9]+)+""")
    private val BURROW_HOST_CAPABILITY_KEYS = setOf("pagesz", "memfd_create", "no_new_privs", "seccomp_filter")

    internal fun parseHostVersion(output: String): String? =
        output.lineSequence()
            .map { it.trim() }
            .firstOrNull { line ->
                line.isNotEmpty() && (
                    line.contains("version", ignoreCase = true) ||
                        HOST_VERSION_REGEX.containsMatchIn(line)
                    )
            }
            ?.take(256)

    internal fun parseBurrowHostProbe(output: String): BurrowHostProbe {
        val version = parseHostVersion(output)
        val capabilities = buildMap {
            for (rawLine in output.lineSequence()) {
                val line = rawLine.trim()
                val eq = line.indexOf('=')
                if (eq <= 0 || eq == line.lastIndex) continue
                val key = line.substring(0, eq)
                val value = line.substring(eq + 1)
                if (key in BURROW_HOST_CAPABILITY_KEYS) {
                    put(key, value)
                }
            }
        }
        return BurrowHostProbe(version, capabilities)
    }

    internal fun mergeHostVersion(probeOutput: String, fallbackVersionOutput: () -> String?): String {
        if (parseHostVersion(probeOutput) != null) return probeOutput
        val versionLine = fallbackVersionOutput()?.let(::parseHostVersion) ?: return probeOutput
        return if (probeOutput.isBlank()) versionLine else "$versionLine\n$probeOutput"
    }

    fun observedHostVersion(context: Context, files: List<File>): String? {
        if (files.isEmpty()) return null
        val key = key(context, *(files + File(files.first().parentFile, "libagclio_runtime_core.so")).toTypedArray())
        return hostChecks[key]?.let(::parseHostVersion)
    }

    fun observedBurrowHostProbe(context: Context, files: List<File>): BurrowHostProbe? {
        if (files.isEmpty()) return null
        val key = key(context, *(files + File(files.first().parentFile, "libagclio_runtime_core.so")).toTypedArray())
        return hostChecks[key]?.let(::parseBurrowHostProbe)
    }

    // Only classify observed errno, typed failures or explicit linker diagnostics.
    // In particular, ENOENT and exit 126/127 do not identify a missing loader.
    internal fun observedError(text: String): String? {
        val err = Regex("""(?:\berrno\s*[=:]\s*|\bos error\s+|\berror=)(-?\d+)\b""", RegexOption.IGNORE_CASE)
            .findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.map { kotlin.math.abs(it) }.toSet()
        val codes = buildList {
            if (13 in err || Regex("""\bEACCES\b""").containsMatchIn(text)) add("EACCES")
            if (1 in err || Regex("""\bEPERM\b""").containsMatchIn(text)) add("EPERM")
            if (8 in err || Regex("""\bENOEXEC\b""").containsMatchIn(text)) add("ENOEXEC")
            if (2 in err || Regex("""\bENOENT\b""").containsMatchIn(text)) add("ENOENT")
            if (text.lineSequence().any { line ->
                    (line.contains("CANNOT LINK EXECUTABLE") || line.contains("dlopen failed:")) &&
                        line.contains("library") && line.contains("not found")
                } || text.contains("error while loading shared libraries:")) add("dynamic dependency reported unavailable")
            if (text.lineSequence().any { line ->
                    (line.contains("CANNOT LINK EXECUTABLE") || line.contains("dlopen failed:")) &&
                        line.contains("cannot locate symbol")
                } || text.contains("undefined symbol:")) add("dynamic symbol reported unresolved")
            if (text.contains("is not accessible for the namespace")) add("linker namespace refusal reported")
        }
        return codes.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    internal fun failureDetail(stage: String, failure: Throwable): String {
        val chain = generateSequence(failure) { it.cause?.takeIf { next -> next !== it } }.take(8).toList()
        val errno = chain.filterIsInstance<android.system.ErrnoException>().firstOrNull()?.errno
        val typed = when {
            errno != null -> "errno=$errno"
            chain.any { it is java.nio.file.AccessDeniedException } -> "access denied"
            chain.any { it is java.nio.file.NoSuchFileException } -> "path not found"
            chain.any { it is SecurityException } -> "security exception"
            else -> null
        }
        val raw = chain.map { it.javaClass.simpleName + ": " + it.message.orEmpty() }.distinct().joinToString("; ")
        val evidence = observedError(listOfNotNull(typed, raw).joinToString(" "))
        return "$stage" + listOfNotNull(typed, evidence).distinct().takeIf { it.isNotEmpty() }
            ?.joinToString(", ", prefix = " [", postfix = "]").orEmpty() + ": " + raw
    }

    internal data class ProbeObservation(val output: String, val exitCode: Int?, val timedOut: Boolean = false) {
        val passed get() = !timedOut && exitCode == 0
        fun marker(value: String) = passed && output.lineSequence().any { it == value }
        fun detail(): String {
            val evidence = observedError(output)?.let { " [$it]" }.orEmpty()
            // Preserve a relevant linker/errno line even if later output filled the tail.
            val first = output.lineSequence().firstOrNull { observedError(it) != null }
                ?.take(256)?.takeUnless { output.takeLast(384).contains(it) }
            return (if (timedOut) "timeout" else "exit=" + exitCode) + evidence + ": " +
                listOfNotNull(first, output.takeLast(384)).joinToString("\n")
        }
    }

    fun hostCheck(
        context: Context,
        executor: LinuxExecutor,
        files: List<File>,
        plan: LocalPtyLaunch,
        fallbackPlan: LocalPtyLaunch? = null,
        versionPlan: LocalPtyLaunch? = null
    ) {
        val key = key(context, *(files + File(files.first().parentFile, "libagclio_runtime_core.so")).toTypedArray())
        hostChecks.computeIfAbsent(key) {
            val kind = "host-" + executor.id
            fun fetchFallbackVersion(): String? {
                val query = versionPlan ?: return null
                return try {
                    probe(context, query).takeIf { it.passed }?.output
                } catch (failure: ProbeCleanupUncertain) {
                    throw failure
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }
            readResult(context, null, kind, key)?.let { cached ->
                val enriched = mergeHostVersion(cached, ::fetchFallbackVersion).take(4096)
                if (enriched != cached) saveResult(context, null, kind, key, enriched)
                return@computeIfAbsent enriched
            }
            var result = probe(context, plan)
            var ok = if (executor == LinuxExecutor.CREST)
                result.marker("  filter RET_ERRNO    WORKS") else result.passed
            if (!ok && fallbackPlan != null) {
                result = probe(context, fallbackPlan)
                ok = result.passed
            }
            if (!ok) throw HostProbeFailed("Host " + executor.id + " preflight: " + result.detail())
            mergeHostVersion(result.output, ::fetchFallbackVersion)
                .take(4096)
                .also { saveResult(context, null, kind, key, it) }
        }
    }

    enum class HardLinks { UNKNOWN, AVAILABLE, UNAVAILABLE }
    enum class Capability { UNKNOWN, AVAILABLE, UNAVAILABLE }
    enum class HardlinkState { UNKNOWN, NATIVE, SIMULATED, SIMULATION_LIMITED, UNAVAILABLE, INCOMPATIBLE_METADATA }

    // Isolated probe success is not permission to select the simulated mode.
    // No current packaged executor has passed the scoped/lifecycle acceptance.
    internal fun hardlinkState(
        metadata: LinuxSystemBindings.HardlinkMetadata,
        capabilities: ProotCapabilities?,
        scopedExecutorAccepted: Boolean = false
    ): HardlinkState = when {
        metadata != LinuxSystemBindings.HardlinkMetadata.CLEAR -> HardlinkState.INCOMPATIBLE_METADATA
        capabilities == null -> HardlinkState.UNKNOWN
        capabilities.hardLinks == HardLinks.AVAILABLE -> HardlinkState.NATIVE
        capabilities.simulatedHardLinks == HardLinks.AVAILABLE ->
            if (scopedExecutorAccepted) HardlinkState.SIMULATED else HardlinkState.SIMULATION_LIMITED
        capabilities.hardLinks == HardLinks.UNAVAILABLE &&
            capabilities.simulatedHardLinks == HardLinks.UNAVAILABLE -> HardlinkState.UNAVAILABLE
        else -> HardlinkState.UNKNOWN
    }
    data class ProotCapabilities(
        val compatibilityMode: Boolean,
        val hardLinks: HardLinks,
        val simulatedHardLinks: HardLinks = HardLinks.UNKNOWN,
        val identity: Capability = Capability.UNKNOWN,
        val permissions: Capability = Capability.UNKNOWN,
        val fileLocks: Capability = Capability.UNKNOWN,
        val packagePrerequisites: Capability = Capability.UNKNOWN
    )
    internal fun result(output: String, name: String): Capability = when {
        output.lineSequence().any { it == "$name=unavailable" } -> Capability.UNAVAILABLE
        output.lineSequence().any { it == "$name=available" } -> Capability.AVAILABLE
        else -> Capability.UNKNOWN
    }
    private val environmentModes = ConcurrentHashMap<Key, ProotCapabilities>()
    fun prootCapabilities(context: Context, root: File, executor: File, loader: File): ProotCapabilities? =
        environmentModes[prootKey(context, root, executor, loader)]

    internal fun hardLinkResult(output: String): HardLinks = when {
        output.lineSequence().any { it == "hardlink=available" } -> HardLinks.AVAILABLE
        output.lineSequence().any { it == "hardlink=unavailable" } -> HardLinks.UNAVAILABLE
        else -> HardLinks.UNKNOWN
    }

    private val processPageSize: Long? by lazy {
        runCatching { android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) }.getOrNull()
    }
    private val processSecurityContext: String? by lazy {
        runCatching { File("/proc/self/attr/current").readText().trim() }.getOrNull()
    }
    @Volatile
    private var cachedApkKey: Pair<String, List<String>>? = null
    @Volatile
    private var cachedApkStamps: List<Stamp>? = null

    private fun apkStamps(context: Context): List<Stamp> {
        val paths = listOf(context.applicationInfo.sourceDir) + context.applicationInfo.splitSourceDirs.orEmpty()
        val key = context.packageName to paths
        if (cachedApkKey == key) cachedApkStamps?.let { return it }
        return paths.map { stamp(File(it)) }.also {
            cachedApkStamps = it
            cachedApkKey = key
        }
    }

    private fun key(context: Context, vararg files: File) = Key(
        Build.FINGERPRINT, System.getProperty("os.version"), Build.SUPPORTED_ABIS.toList(),
        processPageSize,
        context.packageName, context.applicationInfo.targetSdkVersion, android.os.Process.myUid(),
        processSecurityContext,
        apkStamps(context),
        files.map(::stamp)
    )

    // Successful compatibility observations are reusable across app-process
    // restarts. The key covers the APK, kernel, security context, executor and
    // guest entrypoints; an environment change invalidates the result. Actual
    // launches still use the normal supervisor and report their real failures.
    // Never persist a failed or incompletely reaped probe.
    private fun resultFile(context: Context, distro: LinuxTerminalRuntime?, kind: String): File? {
        require(kind in setOf("host-crest", "host-proot", "host-burrow", "host-root", "crest", "proot", "burrow", "root"))
        if (distro == null && !kind.startsWith("host-")) return null
        val root = File(context.cacheDir.canonicalFile, "linux-probe-hints-v1")
        val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
        if (!root.mkdir() && !java.nio.file.Files.isDirectory(root.toPath(), nofollow)) return null
        if (root.canonicalFile != root.absoluteFile) return null
        return File(root, "${distro?.container ?: "host"}-$kind")
    }

    private fun resultKey(key: Any): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(("result-v2:" + key).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun readResult(context: Context, distro: LinuxTerminalRuntime?, kind: String, key: Any): String? =
        runCatching {
            val file = resultFile(context, distro, kind) ?: return@runCatching null
            val path = file.toPath()
            val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
            if (!java.nio.file.Files.isRegularFile(path, nofollow) ||
                java.nio.file.Files.size(path) !in 1L..32768L) return@runCatching null
            val raw = java.nio.file.Files.newInputStream(path, nofollow).use {
                val buffer = ByteArray(32769)
                var count = 0
                while (count < buffer.size) {
                    val n = it.read(buffer, count, buffer.size - count)
                    if (n <= 0) break
                    count += n
                }
                if (count > 32768) return@runCatching null
                buffer.decodeToString(endIndex = count)
            }
            val parts = raw.split('\n', limit = 2)
            if (parts.size != 2 || parts[0] != resultKey(key)) return@runCatching null
            parts[1]
        }.getOrNull()

    private fun saveResult(context: Context, distro: LinuxTerminalRuntime?, kind: String, key: Any, value: String) {
        runCatching {
            val file = resultFile(context, distro, kind) ?: return@runCatching
            val parent = checkNotNull(file.parentFile).toPath()
            val stage = java.nio.file.Files.createTempFile(parent, ".hint-", ".tmp")
            try {
                java.nio.file.Files.write(stage, ("${resultKey(key)}\n$value").toByteArray(Charsets.UTF_8))
                java.nio.file.Files.move(stage, file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } finally { java.nio.file.Files.deleteIfExists(stage) }
        }
    }

    internal fun encodeProotResult(value: ProotCapabilities): String = listOf(
        value.compatibilityMode, value.hardLinks, value.simulatedHardLinks, value.identity,
        value.permissions, value.fileLocks, value.packagePrerequisites
    ).joinToString(",")

    internal fun decodeProotResult(value: String): ProotCapabilities? = runCatching {
        val fields = value.split(',')
        require(fields.size == 7)
        ProotCapabilities(fields[0].toBooleanStrict(), HardLinks.valueOf(fields[1]),
            HardLinks.valueOf(fields[2]), Capability.valueOf(fields[3]), Capability.valueOf(fields[4]),
            Capability.valueOf(fields[5]), Capability.valueOf(fields[6]))
    }.getOrNull()

    /** Launch with the known device mode, without spawning diagnostic processes.
     * Unobserved environments use the existing compatibility defaults. */
    fun launchMode(context: Context, distro: LinuxTerminalRuntime, root: File, executor: LinuxExecutor): LinuxExecutorMode {
        val binaries = LinuxEnvironmentManager.executorFiles(context, executor)
        return if (executor == LinuxExecutor.PROOT) {
            val key = prootKey(context, root, binaries[0], binaries[1])
            val observed = environmentModes[key] ?: readResult(context, distro, "proot", key)
                ?.let(::decodeProotResult)
                ?.also { environmentModes.putIfAbsent(key, it) }
            if (observed?.compatibilityMode == false) LinuxExecutorMode.PROOT_NORMAL else LinuxExecutorMode.PROOT_COMPATIBLE
        } else if (executor == LinuxExecutor.BURROW) {
            LinuxExecutorMode.BURROW_NORMAL
        } else if (executor == LinuxExecutor.ROOT) {
            LinuxExecutorMode.ROOT_NORMAL
        } else {
            val binary = binaries[0]
            val key = crestKey(context, root, binary)
            (crestModes[key] ?: readResult(context, distro, "crest", key)
                ?.let(::decodeCrestResult)
                ?.also { crestModes.putIfAbsent(key, it) })?.mode ?: CREST_DEFAULT_MODE
        }
    }

    fun crestRewriteAvailable(context: Context, distro: LinuxTerminalRuntime, root: File): Boolean {
        if (!CREST_REWRITE_DEFAULT_ENABLED) return false
        val binary = LinuxEnvironmentManager.executorFiles(context, LinuxExecutor.CREST).first()
        val key = crestKey(context, root, binary)
        val observed = crestModes[key] ?: readResult(context, distro, "crest", key)
            ?.let(::decodeCrestResult)
            ?.also { crestModes.putIfAbsent(key, it) }
        return observed?.mode == LinuxExecutorMode.CREST_NORMAL &&
            observed.capabilities["rewrite"] == Capability.AVAILABLE.name
    }

    fun crestMode(context: Context, root: File, executor: File,
        distro: LinuxTerminalRuntime? = null,
        plan: (Boolean, Boolean) -> LocalPtyLaunch): CrestObservation {
        val key = crestKey(context, root, executor)
        return crestModes.computeIfAbsent(key) {
            readResult(context, distro, "crest", key)?.let(::decodeCrestResult)?.let {
                return@computeIfAbsent it
            }
            val attempts = mutableListOf<String>()
            // Each candidate is freshly supervised. An uncertain cleanup
            // throws before another candidate can be attempted.
            for ((backed, rewrite) in CREST_PROBE_CANDIDATES) {
                val observation = probe(context, plan(backed, rewrite), distro, LinuxExecutor.CREST)
                val label = when {
                    backed -> "file-backed "
                    rewrite -> "normal+rewrite "
                    else -> "normal "
                }
                attempts += label + observation.detail()
                if (!observation.marker("agclio-filesystem=ready")) continue
                val encoded = "$backed,$rewrite\n" + observation.output
                val decoded = decodeCrestResult(encoded) ?: continue
                saveResult(context, distro, "crest", key, encoded)
                return@computeIfAbsent decoded
            }
            error("Crest rootfs preflight: " + attempts.joinToString("; "))
        }
    }

    fun burrowMode(context: Context, root: File, executor: File,
        distro: LinuxTerminalRuntime? = null,
        plan: () -> LocalPtyLaunch): BurrowObservation {
        val key = burrowKey(context, root, executor)
        return burrowModes.computeIfAbsent(key) {
            readResult(context, distro, "burrow", key)?.let(::decodeBurrowResult)?.let {
                return@computeIfAbsent it
            }
            val observation = probe(context, plan(), distro, LinuxExecutor.BURROW)
            val decoded = if (observation.marker("agclio-filesystem=ready")) decodeBurrowResult(observation.output) else null
            if (decoded != null) {
                saveResult(context, distro, "burrow", key, observation.output)
                return@computeIfAbsent decoded
            }
            error("Burrow rootfs preflight: " + observation.detail())
        }
    }

    fun rootMode(context: Context, root: File, executor: File,
        distro: LinuxTerminalRuntime? = null,
        plan: () -> LocalPtyLaunch): BurrowObservation {
        val key = burrowKey(context, root, executor)
        return rootModes.computeIfAbsent(key) {
            readResult(context, distro, "root", key)?.let(::decodeBurrowResult)?.let {
                return@computeIfAbsent it.copy(mode = LinuxExecutorMode.ROOT_NORMAL)
            }
            val observation = probe(context, plan(), distro, LinuxExecutor.ROOT)
            val decoded = if (observation.marker("agclio-filesystem=ready")) {
                decodeBurrowResult(observation.output)?.copy(mode = LinuxExecutorMode.ROOT_NORMAL)
            } else null
            if (decoded != null) {
                saveResult(context, distro, "root", key, observation.output)
                return@computeIfAbsent decoded
            }
            error("Root Chroot rootfs preflight: " + observation.detail())
        }
    }

    fun prootMode(context: Context, root: File, executor: File, loader: File,
        distro: LinuxTerminalRuntime? = null,
        probeSimulatedHardlinks: Boolean = false,
        plan: (Boolean, File?, List<String>) -> LocalPtyLaunch): Boolean {
        val key = prootKey(context, root, executor, loader)
        val observed = environmentModes.computeIfAbsent(key) {
            readResult(context, distro, "proot", key)?.let(::decodeProotResult)?.let {
                return@computeIfAbsent it
            }
            val argv = listOf("/bin/sh", "-ec", filesystemProbe)
            val attempts = mutableListOf<String>()
            var selected: ProbeObservation? = null
            val compatible = listOf(false, true).firstOrNull { mode ->
                val observation = probe(context, plan(mode, null, argv), distro, LinuxExecutor.PROOT)
                attempts += (if (mode) "compatible " else "normal ") + observation.detail()
                if (observation.marker("agclio-filesystem=ready")) {
                    selected = observation
                    true
                } else false
            } ?: error("PRoot rootfs preflight: " + attempts.joinToString("; "))
            val output = checkNotNull(selected).output
            val native = hardLinkResult(output)
            ProotCapabilities(compatible, native, HardLinks.UNKNOWN, result(output, "identity"),
                result(output, "permissions"), result(output, "flock"), result(output, "package-prerequisites"))
                .also { saveResult(context, distro, "proot", key, encodeProotResult(it)) }
        }
        // Do not run on ordinary terminal/Agent startup. Explicit diagnostics
        // can compare the packaged upstream extension against native links in
        // a private, disposable /tmp, without adopting an emulated rootfs.
        if (!probeSimulatedHardlinks || observed.hardLinks != HardLinks.UNAVAILABLE ||
            observed.simulatedHardLinks != HardLinks.UNKNOWN) return observed.compatibilityMode
        return environmentModes.compute(key) { _, previous ->
            val current = previous ?: observed
            if (current.simulatedHardLinks != HardLinks.UNKNOWN) return@compute current
            val backing = LinuxSystemBindings.hardlinkProbeDirectory(root)
            val simulated = try {
                val result = probe(context, plan(current.compatibilityMode, backing,
                    listOf("/bin/sh", "-ec", filesystemProbe)), distro, LinuxExecutor.PROOT)
                if (result.marker("agclio-filesystem=ready")) hardLinkResult(result.output) else HardLinks.UNAVAILABLE
            } catch (failure: ProbeCleanupUncertain) {
                throw failure
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                HardLinks.UNKNOWN
            } finally {
                // A nonempty backing may contain residual link chains. Never
                // recursively delete it or use it for a later probe.
                backing.delete()
            }
            current.copy(simulatedHardLinks = simulated).also {
                saveResult(context, distro, "proot", key, encodeProotResult(it))
            }
        }!!.compatibilityMode
    }

    /** Guest probes are real executions, not read-only health metadata. Hold
     * the same durable lease as an Agent, including crash recovery evidence. */
    private fun probe(context: Context, plan: LocalPtyLaunch,
        distro: LinuxTerminalRuntime? = null, executor: LinuxExecutor? = null): ProbeObservation {
        val lease = try {
            distro?.let { LinuxEnvironmentLease.use(context, it) }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw java.io.IOException(failureDetail("Guest execution lease preparation", failure), failure)
        }
        val recordId = lease?.let { RustTerminalRuntime.newId() }
        var handoffEntered = false
        var ticketPublished = false
        val handle = try {
            AndroidHostRuntime.startStdio(context, plan, true, recordId,
                runtimeId = distro?.let { "app:linux:" + it.container },
                environmentLock = lease?.supervisorUseLock(),
                beforeLaunch = lease?.let { owner ->
                    {
                        handoffEntered = true
                        owner.arm("stdio", checkNotNull(recordId), checkNotNull(executor).id)
                        ticketPublished = true
                    }
                })
        } catch (failure: Exception) {
            val confirmed = if (ticketPublished) {
                checkNotNull(lease).finishFromRecord(context, checkNotNull(recordId), true)
            } else {
                lease?.close()
                true // The supervisor received no launch frame.
            }
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            val stage = when {
                handoffEntered && !ticketPublished -> "Guest execution ticket publication"
                ticketPublished -> "Guest launch handoff"
                distro != null -> "Guest supervisor startup"
                else -> "Host supervisor startup"
            }
            val detail = failureDetail(stage, failure)
            if (!confirmed) throw ProbeCleanupUncertain(detail)
            throw java.io.IOException(detail, failure)
        }
        val process = handle.process
        val captured = java.io.ByteArrayOutputStream()
        val reader = Thread {
            try {
                val buffer = ByteArray(4096)
                while (true) {
                    val count = process.inputStream.read(buffer)
                    if (count < 0) break
                    synchronized(captured) {
                        val remaining = 65536 - captured.size()
                        if (remaining > 0) captured.write(buffer, 0, minOf(remaining, count))
                    }
                }
            } catch (_: java.io.IOException) { }
        }.apply { isDaemon = true; start() }
        return try {
            process.outputStream.close()
            if (!process.waitFor(18, TimeUnit.SECONDS)) {
                handle.terminateTree()
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    if (lease == null) {
                        val output = synchronized(captured) { captured.toByteArray().decodeToString() }
                        Log.w("LinuxCompatibility", "Host-only executor preflight timed out without clean termination")
                        return ProbeObservation(output, null, true)
                    }
                    throw ProbeCleanupUncertain("Preflight timed out and supervisor did not terminate")
                }
                reader.join(500)
                if (reader.isAlive) {
                    if (lease == null) {
                        val output = synchronized(captured) { captured.toByteArray().decodeToString() }
                        Log.w("LinuxCompatibility", "Host-only executor preflight timed out; output stream still open")
                        return ProbeObservation(output, null, true)
                    }
                    throw ProbeCleanupUncertain("Preflight output did not close")
                }
                val output = synchronized(captured) { captured.toByteArray().decodeToString() }
                Log.w("LinuxCompatibility", "Executor preflight timed out")
                return ProbeObservation(output, null, true)
            }
            reader.join(500)
            val output = synchronized(captured) { captured.toByteArray().decodeToString() }
            if (reader.isAlive) throw ProbeCleanupUncertain("Preflight output did not close; refusing retry")
            val result = ProbeObservation(output, process.exitValue())
            if (!result.passed) Log.w("LinuxCompatibility", "Executor preflight failed: " + result.detail())
            result
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ProbeCleanupUncertain("Preflight interrupted; process cleanup not confirmed")
        } finally {
            try {
                if (process.isAlive) handle.terminateTree()
            } finally {
                try {
                    process.inputStream.close()
                    process.errorStream.close()
                } finally {
                    if (lease != null) {
                        val confirmed = !process.isAlive &&
                            LinuxEnvironmentLease.confirmed(context, checkNotNull(recordId), process.exitValue(), true)
                        lease.complete(confirmed)
                        if (!confirmed) throw ProbeCleanupUncertain("Guest probe cleanup not attested; retained execution ticket")
                    }
                }
            }
        }
    }

    internal val filesystemProbe = """
        d=${'$'}(mktemp -d /tmp/agclio-probe.XXXXXX)
        trap 'rm -rf "${'$'}d"' EXIT
        (printf agclio > "${'$'}d/marker") & wait "${'$'}!"
        if (exit 23); then exit 1; else test "${'$'}?" = 23; fi
        if test "${'$'}(id -u)" = 0 && test "${'$'}(id -g)" = 0; then
            printf '%s\n' 'identity=available'
        else printf '%s\n' 'identity=unavailable'; fi
        if chmod 640 "${'$'}d/marker" && test "${'$'}(stat -c %a "${'$'}d/marker")" = 640; then
            printf '%s\n' 'permissions=available'
        else printf '%s\n' 'permissions=unavailable'; fi
        if ln "${'$'}d/marker" "${'$'}d/link" 2>/dev/null &&
            printf changed > "${'$'}d/link" &&
            test "${'$'}(cat "${'$'}d/marker")" = changed &&
            mv "${'$'}d/link" "${'$'}d/alias" &&
            rm "${'$'}d/marker" && test "${'$'}(cat "${'$'}d/alias")" = changed; then
            printf '%s\n' 'hardlink=available'
        else printf '%s\n' 'hardlink=unavailable'; fi
        if command -v flock >/dev/null 2>&1; then
            if (exec 9>"${'$'}d/lock"; flock -n 9 &&
                (flock -n "${'$'}d/lock" /bin/sh -c ':'; test "${'$'}?" = 1)); then
                printf '%s\n' 'flock=available'
            else printf '%s\n' 'flock=unavailable'; fi
        fi
        printf agclio > "${'$'}d/marker"
        printf old > "${'$'}d/renamed"
        mv -f "${'$'}d/marker" "${'$'}d/renamed"
        test "${'$'}(cat "${'$'}d/renamed")" = agclio
        if command -v apt-get >/dev/null 2>&1 && command -v dpkg >/dev/null 2>&1; then
            if test "${'$'}(id -u)" = 0 && test -w /var/lib/dpkg &&
                test -w /var/lib/apt && dpkg --version >/dev/null && apt-get --version >/dev/null; then
                printf '%s\n' 'package-prerequisites=available'
            else printf '%s\n' 'package-prerequisites=unavailable'; fi
        fi
        printf '%s\n' 'agclio-filesystem=ready'
    """.trimIndent()

}
