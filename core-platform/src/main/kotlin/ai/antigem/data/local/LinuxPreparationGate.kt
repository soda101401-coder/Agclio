package ai.antigem.data.local

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/** Short-lived cross-process coordination for app-generated launch files.
 * Not a session lock. Existing environment use/maintenance leases still own
 * the rootfs lifetime. Kept outside the legacy ticket directory so native
 * persistence and backup enumeration keep the same ticket format.
 *
 * Each environment has a reentrant JVM gate: launch planning can call
 * component binding, CLI reuse and preflight without reopening a POSIX inode.
 * No asynchronous/suspending callback may escape this scope. */
internal object LinuxPreparationGate {
    private const val WAIT_MS = 90_000L
    private val gates = ConcurrentHashMap<File, ReentrantLock>()

    internal fun lockFile(context: Context, distro: LinuxTerminalRuntime): File {
        val base = File(context.noBackupFilesDir.canonicalFile, "linux-preparation-locks-v1")
        if (!base.mkdir() && !Files.isDirectory(base.toPath(), NOFOLLOW_LINKS))
            throw IOException("Unsafe Linux preparation lock directory")
        require(base.canonicalFile == base.absoluteFile)
        return File(base, distro.container + ".lock")
    }

    fun <T> withLock(context: Context, distro: LinuxTerminalRuntime, block: () -> T): T {
        // Existing synchronous renderer construction must never wait on a
        // foreign process on the UI thread. Worker callers wait boundedly.
        val onMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        return withFile(lockFile(context, distro), if (onMain) 0L else WAIT_MS, block)
    }

    internal fun <T> withFile(file: File, waitMillis: Long = WAIT_MS, block: () -> T): T {
        require(file.canonicalFile == file.absoluteFile && waitMillis in 0..WAIT_MS)
        val gate = gates.computeIfAbsent(file) { ReentrantLock(true) }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis)
        if (!gate.tryLock(waitMillis, TimeUnit.MILLISECONDS))
            throw IOException("Linux environment preparation is busy; retry")
        return try {
            if (gate.holdCount > 1) return block()
            FileChannel.open(file.toPath(), setOf(CREATE, READ, WRITE, NOFOLLOW_LINKS)).use { channel ->
                var acquired = channel.tryLock()
                while (acquired == null) {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0L)
                        throw IOException("Linux environment preparation is busy; retry")
                    // Interruptible wait; never force-unlock another owner or
                    // retry a command that has already been launched.
                    TimeUnit.NANOSECONDS.sleep(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(50)))
                    acquired = channel.tryLock()
                }
                acquired.use { block() }
            }
        } finally { gate.unlock() }
    }
}
