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

    private val environmentModes = ConcurrentHashMap<Key, Boolean>()
    private data class NodeResult(val flags: Map<String, String>?)
    private val nodeModes = ConcurrentHashMap<Key, NodeResult>()

    private fun key(vararg files: File) = Key(
        Build.FINGERPRINT, System.getProperty("os.version"), Build.SUPPORTED_ABIS.toList(),
        runCatching { android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) }.getOrNull(),
        files.map { Stamp(it.absolutePath, it.length(), it.lastModified()) }
    )

    fun prootMode(context: Context, root: File, executor: File, loader: File,
        plan: (Boolean, List<String>) -> LocalPtyLaunch): Boolean {
        val key = key(root, File(root, "etc/os-release"), File(root, "usr/bin/env"), executor, loader)
        return environmentModes.computeIfAbsent(key) {
            val argv = listOf("/bin/sh", "-ec", """
                d=${'$'}(mktemp -d /tmp/agclio-probe.XXXXXX)
                trap 'rm -rf "${'$'}d"' EXIT
                (printf agclio > "${'$'}d/marker") & wait "${'$'}!"
                if ! ln "${'$'}d/marker" "${'$'}d/link" 2>/dev/null; then
                    printf '%s\n' 'hardlink=unavailable'
                fi
                mv "${'$'}d/marker" "${'$'}d/renamed"
                test "${'$'}(cat "${'$'}d/renamed")" = agclio
            """.trimIndent())
            if (passes(context, plan(false, argv))) false
            else if (passes(context, plan(true, argv))) true
            else error("PRoot could not run the Linux file and child-process probe")
        }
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

    private fun passes(context: Context, plan: LocalPtyLaunch): Boolean {
        val handle = AndroidHostRuntime.startStdio(context, plan, true)
        val process = handle.process
        return try {
            process.outputStream.close()
            if (!process.waitFor(8, TimeUnit.SECONDS)) return false
            val output = process.inputStream.readNBytes(1024).decodeToString()
            if ("hardlink=unavailable" in output) Log.i("LinuxCompatibility", "Guest hard links are unavailable")
            process.exitValue() == 0
        } finally {
            try {
                if (process.isAlive) handle.terminateTree()
            } finally {
                process.inputStream.close()
                process.errorStream.close()
            }
        }
    }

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
