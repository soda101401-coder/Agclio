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
        val packageName: String, val targetSdk: Int, val apk: List<Stamp>,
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
    private fun prootKey(context: Context, root: File, executor: File, loader: File) = key(context, *rootFiles(root), executor, loader,
        File(executor.parentFile, "libagclio_proot_talloc.so"), File(executor.parentFile, "libagclio_proot_shmem.so"), File(executor.parentFile, "libagclio_runtime_core.so"))
    private val crestModes = ConcurrentHashMap<Key, LinuxExecutorMode>()
    internal class ProbeCleanupUncertain(message: String) : java.io.IOException(message)
    internal class HostProbeFailed(message: String) : java.io.IOException(message)
    private val hostChecks = ConcurrentHashMap<Key, String>()

    fun observedHostVersion(context: Context, files: List<File>): String? {
        if (files.isEmpty()) return null
        val key = key(context, *(files + File(files.first().parentFile, "libagclio_runtime_core.so")).toTypedArray())
        return hostChecks[key]?.lineSequence()?.firstOrNull { line ->
            line.contains("version", ignoreCase = true) || Regex("(?i)\\b(?:proot|crest)\\s+v?[0-9]+\\.[0-9]+").containsMatchIn(line)
        }?.take(256)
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

    fun hostCheck(context: Context, executor: LinuxExecutor, files: List<File>, plan: LocalPtyLaunch) {
        val key = key(context, *(files + File(files.first().parentFile, "libagclio_runtime_core.so")).toTypedArray())
        hostChecks.computeIfAbsent(key) {
            val result = probe(context, plan)
            val ok = if (executor == LinuxExecutor.CREST)
                result.marker("  filter RET_ERRNO    WORKS") else result.passed
            if (!ok) throw HostProbeFailed("Host " + executor.id + " preflight: " + result.detail())
            result.output.take(4096)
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
    private data class NodeResult(val flags: Map<String, String>?)
    private data class NodeKey(val key: Key, val mode: LinuxExecutorMode?)
    private val nodeModes = ConcurrentHashMap<NodeKey, NodeResult>()

    private fun key(context: Context, vararg files: File) = Key(
        Build.FINGERPRINT, System.getProperty("os.version"), Build.SUPPORTED_ABIS.toList(),
        runCatching { android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) }.getOrNull(),
        context.packageName, context.applicationInfo.targetSdkVersion,
        (listOf(context.applicationInfo.sourceDir) + context.applicationInfo.splitSourceDirs.orEmpty()).map { stamp(File(it)) },
        files.map(::stamp)
    )

    // The shared cache is a short-lived selection hint, never a substitute
    // for a successful probe in the current process. Host security context,
    // guest package state, and transient resources may have changed.
    private const val HINT_TTL_MS = 5 * 60 * 1000L

    internal fun <T> preferredFirst(candidates: List<T>, hint: T?): List<T> =
        if (hint != null && hint in candidates) listOf(hint) + candidates.filterNot { it == hint }
        else candidates

    private fun hintFile(context: Context, distro: LinuxTerminalRuntime?, kind: String): File? {
        if (distro == null) return null
        require(kind in setOf("crest", "proot", "node"))
        val root = File(context.cacheDir.canonicalFile, "linux-probe-hints-v1")
        val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
        if (!root.mkdir() && !java.nio.file.Files.isDirectory(root.toPath(), nofollow)) return null
        if (root.canonicalFile != root.absoluteFile) return null
        return File(root, "${distro.container}-$kind")
    }

    private fun hintKey(key: Any): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(key.toString().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun readHint(context: Context, distro: LinuxTerminalRuntime?, kind: String, key: Any): String? =
        runCatching {
            val file = hintFile(context, distro, kind) ?: return@runCatching null
            val path = file.toPath()
            val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
            if (!java.nio.file.Files.isRegularFile(path, nofollow) ||
                java.nio.file.Files.size(path) !in 1..256) return@runCatching null
            val lines = java.nio.file.Files.newInputStream(path, nofollow).use {
                // Avoid the newer InputStream.readNBytes API on older Android.
                val buffer = ByteArray(257)
                var count = 0
                while (count < buffer.size) {
                    val n = it.read(buffer, count, buffer.size - count)
                    if (n <= 0) break
                    count += n
                }
                if (count > 256) return@runCatching null
                buffer.decodeToString(endIndex = count).lines()
            }
            if (lines.size != 3 || lines[0] != hintKey(key)) return@runCatching null
            val saved = lines[1].toLongOrNull() ?: return@runCatching null
            if (System.currentTimeMillis() - saved !in 0..HINT_TTL_MS) return@runCatching null
            lines[2]
        }.getOrNull()

    private fun saveHint(context: Context, distro: LinuxTerminalRuntime?, kind: String, key: Any, value: String) {
        // Existing preparation gate serializes the callers. The cache is
        // optional and atomic, so failure cannot invalidate a successful probe.
        runCatching {
            val file = hintFile(context, distro, kind) ?: return@runCatching
            val parent = checkNotNull(file.parentFile).toPath()
            val stage = java.nio.file.Files.createTempFile(parent, ".hint-", ".tmp")
            try {
                java.nio.file.Files.write(stage,
                    ("${hintKey(key)}\n${System.currentTimeMillis()}\n$value").toByteArray(Charsets.UTF_8))
                java.nio.file.Files.move(stage, file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } finally { java.nio.file.Files.deleteIfExists(stage) }
        }
    }

    fun crestMode(context: Context, root: File, executor: File,
        distro: LinuxTerminalRuntime? = null,
        plan: (Boolean) -> LocalPtyLaunch): LinuxExecutorMode {
        val key = key(context, *rootFiles(root), executor, File(executor.parentFile, "libagclio_runtime_core.so"))
        return crestModes.computeIfAbsent(key) {
            val hint = readHint(context, distro, "crest", key)?.toBooleanStrictOrNull()
            val attempts = mutableListOf<String>()
            // Each candidate is freshly supervised. An uncertain cleanup
            // throws before another candidate can be attempted.
            val selected = preferredFirst(listOf(true, false), hint).firstOrNull { backed ->
                val observation = probe(context, plan(backed), distro, LinuxExecutor.CREST)
                attempts += (if (backed) "file-backed " else "normal ") + observation.detail()
                observation.marker("agclio-crest=ready")
            } ?: error("Crest rootfs preflight: " + attempts.joinToString("; "))
            saveHint(context, distro, "crest", key, selected.toString())
            if (selected) LinuxExecutorMode.CREST_FILE_BACKED else LinuxExecutorMode.CREST_NORMAL
        }
    }

    fun prootMode(context: Context, root: File, executor: File, loader: File,
        distro: LinuxTerminalRuntime? = null,
        plan: (Boolean, File?, List<String>) -> LocalPtyLaunch): Boolean {
        val key = prootKey(context, root, executor, loader)
        return environmentModes.computeIfAbsent(key) {
            val argv = listOf("/bin/sh", "-ec", filesystemProbe)
            val hint = readHint(context, distro, "proot", key)?.toBooleanStrictOrNull()
            val attempts = mutableListOf<String>()
            var selected: ProbeObservation? = null
            val compatible = preferredFirst(listOf(false, true), hint).firstOrNull { mode ->
                val observation = probe(context, plan(mode, null, argv), distro, LinuxExecutor.PROOT)
                attempts += (if (mode) "compatible " else "normal ") + observation.detail()
                if (observation.marker("agclio-filesystem=ready")) {
                    selected = observation
                    true
                } else false
            } ?: error("PRoot rootfs preflight: " + attempts.joinToString("; "))
            val output = checkNotNull(selected).output
            val native = hardLinkResult(output)
            // The extension is global to a tracer tree. Do not expose shared
            // project files to simulated links or silently migrate the rootfs.
            val simulated = if (native == HardLinks.UNAVAILABLE) {
                try {
                    val backing = LinuxSystemBindings.hardlinkProbeDirectory(root)
                    val result = probe(context, plan(compatible, backing, argv), distro, LinuxExecutor.PROOT)
                    // Only remove an empty directory; never discard residual backing.
                    if (result.marker("agclio-filesystem=ready")) {
                        backing.delete()
                        hardLinkResult(result.output)
                    } else HardLinks.UNKNOWN
                } catch (failure: ProbeCleanupUncertain) {
                    throw failure
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) { HardLinks.UNKNOWN }
            } else HardLinks.UNKNOWN
            saveHint(context, distro, "proot", key, compatible.toString())
            ProotCapabilities(compatible, native, simulated, result(output, "identity"),
                result(output, "permissions"), result(output, "flock"), result(output, "package-prerequisites"))
        }.compatibilityMode
    }

    fun nodeEnvironment(context: Context, root: File, executor: File, component: File, guest: String,
        mode: LinuxExecutorMode? = null, required: Boolean = false,
        distro: LinuxTerminalRuntime? = null,
        plan: (List<String>, Map<String, String>) -> LocalPtyLaunch): Map<String, String> {
        val key = if (executor.name == "libagclio_proot.so")
            key(context, *rootFiles(root), executor, File(executor.parentFile, "libagclio_proot_loader.so"),
                File(executor.parentFile, "libagclio_proot_talloc.so"),
                File(executor.parentFile, "libagclio_proot_shmem.so"), File(executor.parentFile, "libagclio_runtime_core.so"), component)
            else key(context, *rootFiles(root), executor, File(executor.parentFile, "libagclio_runtime_core.so"), component)
        val nodeKey = NodeKey(key, mode)
        nodeModes[nodeKey]?.flags?.let { return it }
        val crypto = mapOf("OPENSSL_armcap" to "0")
        val threads = mapOf("UV_THREADPOOL_SIZE" to "1")
        val argv = listOf(guest, "-e", nodeProbe)
        val candidates = listOf(emptyMap<String, String>(), crypto, threads, crypto + threads)
        val sharedKey = nodeKey to guest
        val hint = readHint(context, distro, "node", sharedKey)?.toIntOrNull()?.let(candidates::getOrNull)
        val flags = preferredFirst(candidates, hint)
            .firstOrNull {
                probe(context, plan(argv, it), distro,
                    if (executor.name == "libagclio_proot.so") LinuxExecutor.PROOT else LinuxExecutor.CREST)
                    .marker("agclio-node=ready")
            }
        if (flags == null) {
            Log.w("LinuxCompatibility", "Shared Node.js failed all four probes")
            check(!required) { "Required shared Node.js failed its runtime probe" }
            // Cache the negative result per (rootfs, executor, component, mode) so subsequent CLI launches
            // do not re-run 4 failing Node.js probes until the environment or component changes.
            nodeModes[nodeKey] = NodeResult(emptyMap())
            return emptyMap()
        }
        nodeModes[nodeKey] = NodeResult(flags)
        saveHint(context, distro, "node", sharedKey, candidates.indexOf(flags).toString())
        return flags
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
                    throw ProbeCleanupUncertain("Preflight timed out and supervisor did not terminate")
                }
                reader.join(500)
                if (reader.isAlive) throw ProbeCleanupUncertain("Preflight output did not close")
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

    private val nodeProbe = """
        const fs = require('node:fs/promises'), crypto = require('node:crypto');
        const {execFile} = require('node:child_process'), net = require('node:net');
        const {Worker} = require('node:worker_threads'), dns = require('node:dns/promises');
        (async () => {
            await new Promise((ok, fail) => crypto.pbkdf2('a', 'b', 8, 8, 'sha256', err => err ? fail(err) : ok()));
            await dns.lookup('localhost');
            const shared = new Int32Array(new SharedArrayBuffer(4));
            await new Promise((ok, fail) => {
                const worker = new Worker("Atomics.store(require('node:worker_threads').workerData, 0, 1)", {
                    eval: true, workerData: shared
                });
                worker.once('error', fail).once('exit', code => code === 0 && Atomics.load(shared, 0) === 1
                    ? ok() : fail(Error('worker')));
            });
            const dir = await fs.mkdtemp('/tmp/agclio-node-probe-');
            try {
                await fs.writeFile(dir + '/first', 'agclio');
                await fs.rename(dir + '/first', dir + '/second');
                if (await fs.readFile(dir + '/second', 'utf8') !== 'agclio') throw Error('file');
                await new Promise((ok, fail) => execFile('/bin/sh', ['-c', ':'], err => err ? fail(err) : ok()));
                const server = net.createServer(socket => socket.end('ok'));
                await new Promise((ok, fail) => server.once('error', fail).listen(0, '127.0.0.1', ok));
                try {
                    await new Promise((ok, fail) => {
                        const client = net.connect(server.address().port, '127.0.0.1');
                        let payload = '';
                        client.setEncoding('utf8').on('data', data => payload += data);
                        client.on('error', fail).once('end', () => payload === 'ok' ? ok() : fail(Error('socket')));
                    });
                } finally { server.close(); }
            } finally { await fs.rm(dir, {recursive:true, force:true}); }
            console.log("agclio-node=ready");
        })().catch(() => { process.exitCode = 1; });
    """.trimIndent()
}
