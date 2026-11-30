package ai.antigem.data.local

import android.content.Context
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

/** JVM fcntl locks, not PRoot-Distro flock or Rust session lease files.
 * One channel per inode per process (closing any fcntl descriptor can release
 * process locks). The process-owner lock temporarily excludes other launch
 * processes while shared component projection is still process-local.
 * Unknown persisted execution tickets fail closed after process death. */
internal object LinuxEnvironmentLease {
    private val lock = Any()
    private val holders = mutableMapOf<File, Holder>()

    private class Holder(val use: HeldLock, val owner: HeldLock?, val exclusive: Boolean,
        val tickets: MutableSet<String> = mutableSetOf(), var refs: Int = 1)

    private class HeldLock(val channel: FileChannel, val lock: FileLock) : Closeable {
        override fun close() { try { lock.release() } finally { channel.close() } }
    }

    private fun acquire(file: File, shared: Boolean): HeldLock {
        val channel = FileChannel.open(file.toPath(), setOf(CREATE, READ, WRITE, NOFOLLOW_LINKS))
        try {
            val obtained = channel.tryLock(0L, Long.MAX_VALUE, shared)
                ?: throw IOException("Independent Linux environment is in use")
            if (shared && !obtained.isShared) {
                obtained.release()
                throw IOException("Filesystem does not support shared environment leases")
            }
            return HeldLock(channel, obtained)
        } catch (failure: Exception) {
            channel.close()
            throw failure
        }
    }

    private fun directory(context: Context, distro: LinuxTerminalRuntime): File {
        val root = context.noBackupFilesDir.canonicalFile
        val base = File(root, "linux-environment-leases-v1")
        val env = File(base, distro.container)
        for (dir in listOf(base, env)) {
            if (!dir.mkdir() && !Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS))
                throw IOException("Unsafe environment lease directory")
            require(dir.canonicalFile == dir.absoluteFile) { "Unsafe environment lease path" }
        }
        return env
    }

    private fun outstanding(directory: File): Set<String> =
        checkNotNull(directory.list()) { "Cannot inspect environment leases" }
            .filter { it != "use.lock" && it != "owner.lock" }.toSet()

    class Use internal constructor(private val directory: File, private val ticket: String) : Closeable {
        private var armed = false
        private var closed = false
        /** Record before the supervisor startup handoff. Do not erase on uncertainty. */
        fun arm(transport: String, recordId: String, executor: String) = synchronized(lock) {
            check(!closed && !armed)
            require(transport == "stdio" || transport == "pty")
            require(recordId.matches(Regex("[0-9a-f]{32}")))
            val path = File(directory, ticket).toPath()
            FileChannel.open(path, setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS)).use { channel ->
                val data = java.nio.ByteBuffer.wrap("$transport\n$recordId\n$executor\n".toByteArray())
                while (data.hasRemaining()) channel.write(data)
                channel.force(true)
            }
            armed = true
        }
        /** Only call after the Rust supervisor has exited and its terminal
         * status matches. A 125 exit is reserved/ambiguous and not proof. */
        fun complete(confirmed: Boolean) = synchronized(lock) {
            if (closed) return@synchronized
            try {
                if (confirmed && armed) Files.delete(File(directory, ticket).toPath())
            } finally { close() }
        }
        override fun close() = synchronized(lock) {
            if (closed) return@synchronized
            closed = true
            val holder = checkNotNull(holders[directory])
            holder.tickets.remove(ticket)
            release(directory, holder)
        }
    }

    private fun release(directory: File, holder: Holder) {
        if (--holder.refs == 0) {
            holders.remove(directory)
            try { holder.use.close() } finally { holder.owner?.close() }
        }
    }

    fun use(context: Context, distro: LinuxTerminalRuntime): Use = synchronized(lock) {
        useDirectory(directory(context, distro))
    }

    internal fun useDirectory(dir: File): Use = synchronized(lock) {
        val existing = holders[dir]
        val ticket = "execution-" + java.util.UUID.randomUUID().toString()
        if (existing != null) {
            check(!existing.exclusive) { "Environment maintenance is active" }
            check(outstanding(dir).all { it in existing.tickets }) { "Unconfirmed prior execution; maintenance/reuse requires verification" }
            existing.refs++
            existing.tickets.add(ticket)
        } else {
            val owner = acquire(File(dir, "owner.lock"), false)
            var use: HeldLock? = null
            try {
                use = acquire(File(dir, "use.lock"), true)
                check(outstanding(dir).isEmpty()) { "Unconfirmed prior execution; maintenance/reuse requires verification" }
                holders[dir] = Holder(use, owner, false, mutableSetOf(ticket))
            } catch (failure: Exception) {
                try { use?.close() } finally { owner.close() }
                throw failure
            }
        }
        Use(dir, ticket)
    }

    fun maintenance(context: Context, distro: LinuxTerminalRuntime): Closeable = synchronized(lock) {
        maintenanceDirectory(directory(context, distro))
    }

    internal fun maintenanceDirectory(dir: File): Closeable = synchronized(lock) {
        check(dir !in holders) { "Independent Linux environment is in use" }
        val owner = acquire(File(dir, "owner.lock"), false)
        var use: HeldLock? = null
        try {
            use = acquire(File(dir, "use.lock"), false)
            check(outstanding(dir).isEmpty()) { "Unconfirmed prior execution; maintenance refused" }
            val holder = Holder(use, owner, true)
            holders[dir] = holder
            var closed = false
            Closeable { synchronized(lock) {
                if (!closed) { closed = true; release(dir, holder) }
            } }
        } catch (failure: Exception) {
            try { use?.close() } finally { owner.close() }
            throw failure
        }
    }

    fun confirmed(context: Context, id: String, code: Int, stdio: Boolean): Boolean =
        if (code == 125) false else runCatching {
            val record = if (stdio) RustTerminalRuntime.inspectStdio(context, id) else RustTerminalRuntime.inspect(context, id)
            record != null && record.id == id && record.exitCode == code &&
                (record.phase == RuntimeExecutionPhase.CANCELLED ||
                    record.phase == RuntimeExecutionPhase.EXITED && code in 0..127)
        }.getOrDefault(false)
}
