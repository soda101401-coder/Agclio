package ai.antigem.data.local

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
            val env = File(directory, "environ").readBytes().toString(Charsets.UTF_8)
            val prefix = "$name="
            var start = 0
            while (start < env.length) {
                val separator = env.indexOf('\u0000', start)
                val end = if (separator < 0) env.length else separator
                if (end - start >= prefix.length && env.startsWith(prefix, start)) {
                    return@runCatching env.substring(env.indexOf('=', start) + 1, end).takeIf(String::isNotBlank)
                }
                if (separator < 0) break
                start = separator + 1
            }
            null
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

    fun bootId(): String? = runCatching {
        File("/proc/sys/kernel/random/boot_id").readText().trim()
    }.getOrNull()

    fun bootTimeMillis(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    fun hasPrivatePermissions(path: File): Boolean {
        val stat = Os.stat(path.absolutePath)
        return stat.st_uid == ownerUid && stat.st_mode and 0x3f == 0
    }
}
