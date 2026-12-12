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

    fun bootId(): String? = runCatching {
        File("/proc/sys/kernel/random/boot_id").readText().trim()
    }.getOrNull()

    fun bootTimeMillis(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    fun hasPrivatePermissions(path: File): Boolean {
        val stat = Os.stat(path.absolutePath)
        return stat.st_uid == ownerUid && stat.st_mode and 0x3f == 0
    }
}
