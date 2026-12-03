package ai.antigem.data.local

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.system.Os
import java.io.File

/** Process information visible to the Android application UID. */
object AppRuntimeProcesses {
    val ownerUid: Int get() = Process.myUid()

    class Entry internal constructor(val pid: Int, private val directory: File) {
        fun title(): String? = runCatching {
            File(directory, "cmdline").readBytes().toString(Charsets.UTF_8).trim('\u0000', ' ')
        }.getOrNull()

        fun environment(name: String): String? = runCatching {
            File(directory, "environ").readBytes().toString(Charsets.UTF_8).split('\u0000')
                .firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.takeIf(String::isNotBlank)
        }.getOrNull()
    }

    fun find(pid: Int): Entry? = ownedEntry(File("/proc", pid.toString()))

    fun list(): Sequence<Entry> = File("/proc").listFiles().orEmpty().asSequence().mapNotNull(::ownedEntry)

    private fun ownedEntry(directory: File): Entry? {
        val pid = directory.name.toIntOrNull() ?: return null
        return runCatching {
            Entry(pid, directory).takeIf { Os.stat(directory.absolutePath).st_uid == ownerUid }
        }.getOrNull()
    }

    /**
     * Bind a PID to the actual registered Rust stdio process tree, not merely
     * a same-UID process or an inherited environment value. The registered
     * supervisor is a direct child of this app process and its argv contains
     * the exact app-private registration directory used by the Rust lease.
     * Re-read the chain to reject PID reuse or reparenting during discovery.
     *
     * Process.pid() is unavailable on older Android releases. Do not use
     * reflection into the Java Process object or scan unrelated process trees.
     */
    fun registeredStdioAncestor(context: Context, pid: Int, registrationId: String): Boolean = runCatching {
        if (!registrationId.matches(Regex("[0-9a-f]{32}"))) return false
        val binary = RustProcessRuntime.executable(context)?.canonicalFile ?: return false
        val record = File(context.filesDir, "runtime-stdio/$registrationId").canonicalFile
        val expectedRecord = File(context.filesDir.canonicalFile, "runtime-stdio/$registrationId")
        if (record != expectedRecord || !record.isDirectory) return false
        val appPid = Process.myPid()
        val chain = ArrayList<ProcIdentity>()
        val seen = HashSet<Int>()
        var next = pid
        repeat(64) {
            if (next <= 1 || next == appPid || !seen.add(next)) return false
            val current = readIdentity(next) ?: return false
            if (chain.lastOrNull()?.let { it.startTicks < current.startTicks } == true) return false
            chain.add(current)
            if (current.parent == appPid) {
                if (chain.size < 2) return false
                val argv = File("/proc/${current.pid}/cmdline").readBytes()
                    .toString(Charsets.UTF_8).trimEnd('\u0000').split('\u0000')
                if (argv.size != 5 || File(argv[0]).canonicalFile != binary ||
                    argv[1] != "stdio-v1" || !argv[2].matches(Regex("[0-9a-f]{32}")) ||
                    argv[3] != appPid.toString() || File(argv[4]).canonicalFile != record) return false
                return chain.all { readIdentity(it.pid) == it }
            }
            next = current.parent
        }
        false
    }.getOrDefault(false)

    private data class ProcIdentity(val pid: Int, val parent: Int, val startTicks: Long)

    private fun readIdentity(pid: Int): ProcIdentity? = runCatching {
        if (find(pid) == null) return null
        // Field 2 (comm) can contain spaces and parentheses.
        val fields = File("/proc/$pid/stat").readText().substringAfterLast(')').trim().split(Regex("\\s+"))
        if (fields.size < 20 || fields[0] in setOf("Z", "X", "x")) return null
        ProcIdentity(pid, fields[1].toInt(), fields[19].toLong())
    }.getOrNull()

    fun bootId(): String? = runCatching {
        File("/proc/sys/kernel/random/boot_id").readText().trim()
    }.getOrNull()

    fun bootTimeMillis(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    fun hasPrivatePermissions(path: File): Boolean {
        val stat = Os.stat(path.absolutePath)
        return stat.st_uid == ownerUid && stat.st_mode and 0x3f == 0
    }
}
