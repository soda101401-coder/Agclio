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
        val files: List<Stamp>
    )
    private data class Stamp(val path: String, val length: Long, val modified: Long)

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
    fun prootCapabilities(root: File, executor: File, loader: File): ProotCapabilities? =
        environmentModes[key(root, File(root, "etc/os-release"), File(root, "usr/bin/env"), executor, loader)]

    internal fun hardLinkResult(output: String): HardLinks = when {
        output.lineSequence().any { it == "hardlink=available" } -> HardLinks.AVAILABLE
        output.lineSequence().any { it == "hardlink=unavailable" } -> HardLinks.UNAVAILABLE
        else -> HardLinks.UNKNOWN
    }
    private data class NodeResult(val flags: Map<String, String>?)
    private val nodeModes = ConcurrentHashMap<Key, NodeResult>()

    private fun key(vararg files: File) = Key(
        Build.FINGERPRINT, System.getProperty("os.version"), Build.SUPPORTED_ABIS.toList(),
        runCatching { android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) }.getOrNull(),
        files.map { Stamp(it.absolutePath, it.length(), it.lastModified()) }
    )

    fun prootMode(context: Context, root: File, executor: File, loader: File,
        plan: (Boolean, File?, List<String>) -> LocalPtyLaunch): Boolean {
        val key = key(root, File(root, "etc/os-release"), File(root, "usr/bin/env"), executor, loader)
        return environmentModes.computeIfAbsent(key) {
            val argv = listOf("/bin/sh", "-ec", filesystemProbe)
            val normal = probe(context, plan(false, null, argv))
            val compatible = normal == null
            val output = normal ?: probe(context, plan(true, null, argv))
                ?: error("PRoot could not run the Linux file and child-process probe")
            val native = hardLinkResult(output)
            // The extension is global to a tracer tree. Do not expose shared
            // project files to simulated links or silently migrate the rootfs.
            val simulated = if (native == HardLinks.UNAVAILABLE) {
                runCatching {
                    val backing = LinuxSystemBindings.hardlinkProbeDirectory(root)
                    val result = probe(context, plan(compatible, backing, argv))
                    // Only remove an empty directory; never discard a residual
                    // backing chain after a timeout or failed cleanup.
                    if (result != null) backing.delete()
                    result?.let(::hardLinkResult) ?: HardLinks.UNKNOWN
                }.getOrDefault(HardLinks.UNKNOWN)
            } else HardLinks.UNKNOWN
            ProotCapabilities(compatible, native, simulated, result(output, "identity"),
                result(output, "permissions"), result(output, "flock"), result(output, "package-prerequisites"))
        }.compatibilityMode
    }

    fun nodeEnvironment(context: Context, root: File, executor: File, component: File, guest: String,
        plan: (List<String>, Map<String, String>) -> LocalPtyLaunch): Map<String, String> {
        val key = key(root, File(root, "etc/os-release"), executor, component)
        return nodeModes.computeIfAbsent(key) {
            val crypto = mapOf("OPENSSL_armcap" to "0")
            val threads = mapOf("UV_THREADPOOL_SIZE" to "1")
            val argv = listOf(guest, "-e", nodeProbe)
            val flags = listOf(emptyMap(), crypto, threads, crypto + threads)
                .firstOrNull { passes(context, plan(argv, it)) }
            if (flags == null) Log.w("LinuxCompatibility", "Shared Node.js failed all four probes")
            NodeResult(flags)
        }.flags.orEmpty()
    }

    private fun passes(context: Context, plan: LocalPtyLaunch): Boolean = probe(context, plan) != null

    private fun probe(context: Context, plan: LocalPtyLaunch): String? {
        val handle = AndroidHostRuntime.startStdio(context, plan, true)
        val process = handle.process
        return try {
            process.outputStream.close()
            if (!process.waitFor(8, TimeUnit.SECONDS)) return null
            val output = process.inputStream.readNBytes(1024).decodeToString()
            if ("hardlink=unavailable" in output) Log.i("LinuxCompatibility", "Guest hard links are unavailable")
            output.takeIf { process.exitValue() == 0 }
        } finally {
            try {
                if (process.isAlive) handle.terminateTree()
            } finally {
                process.inputStream.close()
                process.errorStream.close()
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
        })().catch(() => { process.exitCode = 1; });
    """.trimIndent()
}
