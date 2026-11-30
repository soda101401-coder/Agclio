package ai.antigem.data.local

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.*

/** Short-lived cross-process coordination for app-generated launch files.
 * Not a session lock. Existing environment use/maintenance leases still own
 * the rootfs lifetime. Kept outside the legacy ticket directory so native
 * persistence and backup enumeration keep the same ticket format.
 *
 * The JVM monitor is reentrant: launch planning can call component binding,
 * CLI reuse and executor preflight without reopening a POSIX lock inode.
 * No asynchronous/suspending callback may escape this scope. */
internal object LinuxPreparationGate {
    private val monitor = Any()
    private val held = mutableSetOf<File>()

    fun <T> withLock(context: Context, distro: LinuxTerminalRuntime, block: () -> T): T {
        val base = File(context.noBackupFilesDir.canonicalFile, "linux-preparation-locks-v1")
        if (!base.mkdir() && !Files.isDirectory(base.toPath(), NOFOLLOW_LINKS))
            throw IOException("Unsafe Linux preparation lock directory")
        require(base.canonicalFile == base.absoluteFile)
        return withFile(File(base, distro.container + ".lock"), block)
    }

    internal fun <T> withFile(file: File, block: () -> T): T = synchronized(monitor) {
        require(file.canonicalFile == file.absoluteFile)
        if (file in held) return@synchronized block()
        FileChannel.open(file.toPath(), setOf(CREATE, READ, WRITE, NOFOLLOW_LINKS)).use { channel ->
            val lock = channel.tryLock() ?: throw IOException("Another process is preparing this Linux environment; retry")
            lock.use {
                held.add(file)
                try { block() } finally { held.remove(file) }
            }
        }
    }
}
