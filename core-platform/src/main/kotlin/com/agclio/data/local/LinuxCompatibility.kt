package com.agclio.data.local

import com.agclio.domain.util.sha256Hex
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
    internal data class GuestObservation(val mode: LinuxExecutorMode, val capabilities: Map<String, String>)
    private val guestModes = ConcurrentHashMap<Key, GuestObservation>()
    private fun guestKey(context: Context, root: File, executor: File) = key(context, *rootFiles(root),
        LinuxSystemBindings.executorOwnerFile(root), executor, File(executor.parentFile, "libagclio_runtime_core.so"))

    private fun decodeFilesystemCapabilities(output: String): Map<String, String>? {
        if (output.lineSequence().none { it == "agclio-filesystem=ready" } ||
            result(output, "identity") != Capability.AVAILABLE) return null
        return mapOf(
            "hardlinks" to when (hardLinkResult(output)) {
                HardLinks.AVAILABLE -> HardLinks.AVAILABLE.name
                HardLinks.UNAVAILABLE -> HardLinks.UNAVAILABLE.name
                HardLinks.UNKNOWN -> HardLinks.UNKNOWN.name
            },
            "identity" to result(output, "identity").name,
            "permissions" to result(output, "permissions").name,
            "fileLocks" to result(output, "flock").name,
            "packagePrerequisites" to result(output, "package-prerequisites").name
        )
    }

    internal fun decodeGuestResult(output: String, mode: LinuxExecutorMode): GuestObservation? {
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
        return GuestObservation(mode, capabilities + ("readOnlyMappings" to roState))
    }
    internal class ProbeCleanupUncertain(message: String) : java.io.IOException(message)
    internal class HostProbeFailed(message: String) : java.io.IOException(message)
    private val hostChecks = ConcurrentHashMap<Key, String>()

    private val HOST_VERSION_REGEX = Regex("""(?i)\b(?:agclio-rt|agclio-root-chroot)(?:\s+version)?\s+v?[0-9]+(?:\.[0-9]+)+""")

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
            val result = probe(context, plan)
            if (!result.passed) throw HostProbeFailed("Host " + executor.id + " preflight: " + result.detail())
            mergeHostVersion(result.output, ::fetchFallbackVersion)
                .take(4096)
                .also { saveResult(context, null, kind, key, it) }
        }
    }

    enum class HardLinks { UNKNOWN, AVAILABLE, UNAVAILABLE }
    enum class Capability { UNKNOWN, AVAILABLE, UNAVAILABLE }

    // Isolated probe success is not permission to select the simulated mode.
    // No current packaged executor has passed the scoped/lifecycle acceptance.
    internal fun result(output: String, name: String): Capability = when {
        output.lineSequence().any { it == "$name=unavailable" } -> Capability.UNAVAILABLE
        output.lineSequence().any { it == "$name=available" } -> Capability.AVAILABLE
        else -> Capability.UNKNOWN
    }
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
        require(kind in setOf("host-agclio_rt", "host-root", "agclio_rt", "root"))
        if (distro == null && !kind.startsWith("host-")) return null
        val root = File(context.cacheDir.canonicalFile, "linux-probe-hints-v1")
        val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
        if (!root.mkdir() && !java.nio.file.Files.isDirectory(root.toPath(), nofollow)) return null
        if (root.canonicalFile != root.absoluteFile) return null
        return File(root, "${distro?.container ?: "host"}-$kind")
    }

    private fun resultKey(key: Any): String = sha256Hex("result-v2:" + key)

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

    /** Both retained engines have exactly one launch mode; diagnostics never choose it. */
    fun launchMode(executor: LinuxExecutor): LinuxExecutorMode = when (executor) {
        LinuxExecutor.AGCLIO_RT -> LinuxExecutorMode.AGCLIO_RT_NORMAL
        LinuxExecutor.ROOT -> LinuxExecutorMode.ROOT_NORMAL
        else -> error("Retired Linux executor")
    }

    fun guestMode(context: Context, root: File, binary: File,
        distro: LinuxTerminalRuntime?, executor: LinuxExecutor,
        plan: () -> LocalPtyLaunch): GuestObservation {
        val mode = launchMode(executor)
        val key = guestKey(context, root, binary)
        val kind = executor.id
        return guestModes.computeIfAbsent(key) {
            readResult(context, distro, kind, key)?.let { decodeGuestResult(it, mode) }?.let {
                return@computeIfAbsent it
            }
            val observation = probe(context, plan(), distro, executor)
            if (observation.passed) {
                val decoded = decodeGuestResult(observation.output, mode)
                if (decoded != null) {
                    saveResult(context, distro, kind, key, observation.output)
                    return@computeIfAbsent decoded
                }
                return@computeIfAbsent GuestObservation(mode, emptyMap())
            }
            error(executor.title + " rootfs preflight: " + observation.detail())
        }
    }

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
