package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

class LinuxEnvironmentBusyException internal constructor(message: String) : IOException(message)
class LinuxEnvironmentUnconfirmedException internal constructor() :
    IOException("Unconfirmed execution remains; maintenance refused")

/** JVM fcntl locks, not PRoot-Distro flock or Rust session lease files.
 * One channel per inode per process (closing any fcntl descriptor can release
 * process locks). Execution owners share owner/use; maintenance holds both
 * exclusively. Each durable ticket has an independent live-owner POSIX lock.
 * Unknown persisted execution tickets fail closed after process death. */
internal object LinuxEnvironmentLease {
    private val lock = Any()
    private val holders = mutableMapOf<File, Holder>()
    // The writer and recovery reader share the same executor IDs.
    private val ticketExecutorIds = LinuxExecutor.entries.mapTo(mutableSetOf("termux", "android")) { it.id }
    // Never reopen a ticket inode locked in this JVM. Closing ANY descriptor
    // for it would release its POSIX lock. Read local metadata from this map.
    private val liveTickets = mutableMapOf<java.nio.file.Path, Ticket>()

    private class Holder(val use: HeldLock, val owner: HeldLock?, val exclusive: Boolean,
        val tickets: MutableSet<String> = mutableSetOf(), var refs: Int = 1) {
        val switchStops = mutableMapOf<String, () -> Unit>()
        var onIdle: (() -> Unit)? = null
    }

    private class HeldLock(val channel: FileChannel, val lock: FileLock) : Closeable {
        override fun close() { try { lock.release() } finally { channel.close() } }
    }

    private fun acquire(file: File, shared: Boolean): HeldLock {
        val channel = FileChannel.open(file.toPath(), setOf(CREATE, READ, WRITE, NOFOLLOW_LINKS))
        try {
            val obtained = channel.tryLock(0L, Long.MAX_VALUE, shared)
                ?: throw LinuxEnvironmentBusyException(when (file.name) {
                    "owner.lock" -> "Independent Linux environment has another execution or maintenance owner"
                    "dns.lock" -> "Independent Linux resolver writer is in use"
                    else -> "Independent Linux environment is in use"
                })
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

    private fun directory(context: Context, distro: LinuxTerminalRuntime): File = directory(context, distro.container)

    private fun directory(context: Context, environment: String): File {
        val root = context.noBackupFilesDir.canonicalFile
        val base = File(root, "linux-environment-leases-v1")
        val env = File(base, environment)
        // Serialize new directory publication with Rust's global restore gate.
        // Existing directories are pinned by their own owner/use locks, so the
        // root admission file is never held for the lifetime of a task.
        synchronized(lock) {
            if (!base.mkdir() && !Files.isDirectory(base.toPath(), NOFOLLOW_LINKS))
                throw IOException("Unsafe environment lease root")
            require(base.canonicalFile == base.absoluteFile)
            if (Files.notExists(env.toPath(), NOFOLLOW_LINKS)) {
                acquire(File(root, "linux-environment-admission-v1.lock"), true).use {
                    if (!env.mkdir() && !Files.isDirectory(env.toPath(), NOFOLLOW_LINKS))
                        throw IOException("Unsafe environment lease directory")
                }
            }
            require(Files.isDirectory(env.toPath(), NOFOLLOW_LINKS) &&
                env.canonicalFile == env.absoluteFile) { "Unsafe environment lease path" }
        }
        return env
    }

    /** Prepare the existing lease directory without taking a JVM process-owner lock.
     * The authenticated Rust host takes the same POSIX shared use.lock itself. */
    internal fun preparePersistenceLease(context: Context, distro: LinuxTerminalRuntime) = synchronized(lock) {
        directory(context, distro)
    }

    /** Termux and native Android share the host worktree and the same execution lease. */
    internal fun prepareTermuxPersistenceLease(context: Context): File = synchronized(lock) {
        directory(context, "termux")
    }

    internal fun useTermux(context: Context): Use = synchronized(lock) {
        val dir = directory(context, "termux")
        // Historical receipts are maintenance work, not launch admission.
        // The shared owner/use locks protect active execution independently.
        useDirectory(dir)
    }

    /** Optional preflight for an explicit shared-worktree restore. This only
     * recovers attested idle tickets. The Rust worker still acquires every
     * exclusive guard again; this method is never an authorization receipt.
     * Call off Main and before sending a mutation, not under a shared lease. */
    internal fun prepareSharedRestore(context: Context) {
        prepareTermuxPersistenceLease(context)
        LinuxTerminalRuntime.entries.forEach { preparePersistenceLease(context, it) }
        recoverTermuxTickets(context)
        LinuxTerminalRuntime.entries.forEach { recoverTickets(context, it) }
    }

    internal fun recoverTermuxTickets(context: Context) {
        val dir = directory(context, "termux")
        acquireMaintenanceDirectory(dir, allowTickets = true).use {
            recoverDirectoryTickets(dir, cleanupAttestation(context))
        }
    }

    private val stagedTicketName = Regex("\\.pending-execution-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    // A staged file cannot authorize a launch: the owner must first publish
    // its locked, fully written inode under the final execution name.
    private fun isStagedTicket(directory: File, name: String): Boolean =
        stagedTicketName.matches(name) && Files.isRegularFile(File(directory, name).toPath(), NOFOLLOW_LINKS)

    private fun outstanding(directory: File): Set<String> =
        checkNotNull(directory.list()) { "Cannot inspect environment leases" }
            .filter { it != "use.lock" && it != "owner.lock" && it != "dns.lock" && !isStagedTicket(directory, it) }.toSet()

    /** Called only with both environment locks held exclusively. */
    private fun discardUnpublishedTickets(directory: File) {
        checkNotNull(directory.list()).filter { isStagedTicket(directory, it) }.forEach {
            Files.deleteIfExists(File(directory, it).toPath())
        }
    }

    class Use internal constructor(private val directory: File, internal val ticket: String) : Closeable {
        private val useLock = Any()
        private var armed = false
        private var ticketLock: HeldLock? = null
        private var closed = false
        internal fun supervisorUseLock(): File = synchronized(lock) {
            check(!closed)
            File(directory, "use.lock").canonicalFile
        }
        /** A transport may finish connecting after the drain has already started. */
        internal fun onExecutorSwitch(stop: () -> Unit) {
            synchronized(lock) {
                if (closed) return
                if (directory !in draining) {
                    checkNotNull(holders[directory]).switchStops[ticket] = stop
                    return
                }
            }
            stop()
        }

        /** Record before the supervisor startup handoff. Do not erase on uncertainty. */
        fun arm(transport: String, recordId: String, executor: String) = synchronized(useLock) {
            synchronized(lock) {
                check(!closed && !armed)
            }
            require(transport == "stdio" || transport == "pty")
            require(recordId.matches(Regex("[0-9a-f]{32}")))
            require(executor in ticketExecutorIds)
            val path = File(directory, ticket).toPath()
            val stage = File(directory, ".pending-$ticket").toPath()
            // Perform file creation, locking, fsync and atomic publish outside the
            // global lease lock so concurrent Agent launches do not serialize on
            // flash fsync. This Use instance already holds a shared environment
            // lease, so maintenance cannot interfere until close().
            val channel = FileChannel.open(stage, setOf(CREATE_NEW, READ, WRITE, NOFOLLOW_LINKS))
            var localLock: HeldLock? = null
            var published = false
            try {
                val held = channel.tryLock() ?: throw IOException("Cannot claim execution ticket")
                localLock = HeldLock(channel, held)
                val data = java.nio.ByteBuffer.wrap("$transport\n$recordId\n$executor\n".toByteArray())
                while (data.hasRemaining()) channel.write(data)
                channel.force(true)
                // CREATE_NEW on the deterministic stage name serializes every
                // publisher of this ticket ID across processes. Maintenance
                // cannot remove the stage while a shared environment lease is held.
                // ATOMIC_MOVE alone can replace a target, so check it while
                // holding that reservation. Rename preserves the locked inode.
                if (!Files.notExists(path, NOFOLLOW_LINKS)) throw FileAlreadyExistsException(path.toString())
                Files.move(stage, path, ATOMIC_MOVE)
                synchronized(lock) {
                    check(!closed && !armed)
                    ticketLock = localLock
                    liveTickets[path] = Ticket(transport, recordId, executor)
                    armed = true
                }
                published = true
            } catch (failure: Exception) {
                // arm has not returned; no supervisor may have been launched.
                // A published ticket, if any, stays protected conservatively.
                try { localLock?.close() ?: channel.close() } finally {
                    synchronized(lock) { if (ticketLock === localLock) ticketLock = null }
                }
                throw failure
            } finally {
                // Crash leftovers are removed under exclusive maintenance.
                if (!published) runCatching { Files.deleteIfExists(stage) }
            }
        }
        /** The Claude control host sealed this exact unused record while holding
         * its admission gate. No native supervisor was started or may start.
         * This is distinct from a supervisor cleanup receipt. */
        internal fun abandonClaudeBeforeLaunch(recordId: String) = synchronized(useLock) {
            synchronized(lock) {
                check(!closed && armed)
                val owned = liveTickets[File(directory, ticket).toPath()]
                require(owned != null && owned.transport == "stdio" && owned.id == recordId)
                val app = checkNotNull(directory.parentFile?.parentFile?.parentFile)
                val record = File(app, "files/runtime-stdio/$recordId")
                val seal = File(record, "claude-unstarted")
                require(record.canonicalFile == record && Files.isRegularFile(seal.toPath(), NOFOLLOW_LINKS) &&
                    Files.size(seal.toPath()) == recordId.length.toLong() && seal.readText() == recordId &&
                    record.list()?.toSet() == setOf("environment-use", "claude-unstarted"))
                Files.delete(File(directory, ticket).toPath())
                closeLocked()
            }
        }

        /** Failed launch or disconnected collector: release only against
         * the exact native receipt, never against a missing process handle.
         * An uncertain published ticket remains for exclusive recovery. */
        internal fun finishFromRecord(context: Context, recordId: String, stdio: Boolean): Boolean {
            val receipt = runCatching {
                if (stdio) RustTerminalRuntime.inspectStdio(context, recordId)
                else RustTerminalRuntime.inspect(context, recordId)
            }.getOrNull()
            return synchronized(useLock) {
                synchronized(lock) {
                    if (closed) return@synchronized false
                    val owned = liveTickets[File(directory, ticket).toPath()]
                    val confirmed = owned != null && owned.id == recordId && owned.transport == (if (stdio) "stdio" else "pty") &&
                        receipt?.let { it.confirmsCleanup(recordId, it.exitCode, stdio) } == true
                    completeLocked(confirmed)
                    confirmed
                }
            }
        }

        /** Only call after the Rust supervisor has exited and its terminal
         * status matches. Exit code alone is not proof of cleanup. */
        fun complete(confirmed: Boolean) = synchronized(useLock) {
            synchronized(lock) { completeLocked(confirmed) }
        }

        private fun completeLocked(confirmed: Boolean) {
            if (closed) return
            try {
                if (confirmed && armed) Files.delete(File(directory, ticket).toPath())
            } finally { closeLocked() }
        }

        override fun close() = synchronized(useLock) {
            synchronized(lock) { closeLocked() }
        }

        private fun closeLocked() {
            if (closed) return
            closed = true
            val holder = checkNotNull(holders[directory])
            holder.switchStops.remove(ticket)
            holder.tickets.remove(ticket)
            liveTickets.remove(File(directory, ticket).toPath())
            try { ticketLock?.close() } finally {
                ticketLock = null
                release(directory, holder)
            }
        }
    }

    private fun release(directory: File, holder: Holder) {
        if (--holder.refs == 0) {
            holders.remove(directory)
            try { holder.use.close() } finally { holder.owner?.close() }
            holder.onIdle?.invoke()
        }
    }

    fun use(context: Context, distro: LinuxTerminalRuntime): Use = synchronized(lock) {
        val dir = directory(context, distro)
        val lease = useDirectory(dir)
        val app = context.applicationContext
        checkNotNull(holders[dir]).onIdle = { ManagedCliStorage.schedulePending(app, distro) }
        if (LinuxMaintenanceTransaction.pending(context, distro)) {
            android.util.Log.w("LinuxEnvironmentLease", "Stale maintenance marker present for ${distro.container}; continuing under active fcntl lease")
        }
        lease
    }

    private val draining = mutableSetOf<File>()

    /** Prevent new app-side uses of just this environment during an explicit
     * executor change. The cross-process exclusive lease still decides whether
     * format migration can actually proceed. */
    internal fun beginExecutorSwitch(context: Context, distro: LinuxTerminalRuntime): Closeable =
        beginExecutorSwitchDirectory(directory(context, distro))

    internal fun beginExecutorSwitchDirectory(dir: File): Closeable {
        val stops = synchronized(lock) {
            if (!draining.add(dir)) throw LinuxEnvironmentBusyException("Executor change already in progress")
            holders[dir]?.switchStops?.values?.toList().orEmpty()
        }
        // Never close a socket under the lease lock. Only native receipts release armed tickets.
        try {
            stops.forEach { it() }
        } catch (failure: Throwable) {
            synchronized(lock) { draining.remove(dir) }
            throw failure
        }
        var closed = false
        return Closeable { synchronized(lock) {
            if (!closed) { closed = true; draining.remove(dir) }
        } }
    }

    internal fun useDirectory(dir: File): Use = synchronized(lock) {
        if (dir in draining) throw LinuxEnvironmentBusyException("Executor change in progress")
        val existing = holders[dir]
        val ticket = "execution-" + java.util.UUID.randomUUID().toString()
        if (existing != null) {
            check(!existing.exclusive) { "Environment maintenance is active" }
            existing.refs++
            existing.tickets.add(ticket)
        } else {
            val owner = acquire(File(dir, "owner.lock"), true)
            var use: HeldLock? = null
            try {
                use = acquire(File(dir, "use.lock"), true)
                holders[dir] = Holder(use, owner, false, mutableSetOf(ticket))
            } catch (failure: Exception) {
                try { use?.close() } finally { owner.close() }
                throw failure
            }
        }
        Use(dir, ticket)
    }

    private val dnsHolders = mutableSetOf<File>()

    /** Separate short writer gate: resolver writes may coexist with executing guests,
     * but not with maintenance, even when the runtime service lives in another process. */
    fun dnsWrite(context: Context, distro: LinuxTerminalRuntime): Closeable =
        dnsWriteDirectory(directory(context, distro))

    internal fun dnsWriteTermux(context: Context): Closeable =
        dnsWriteDirectory(prepareTermuxPersistenceLease(context))

    private fun dnsWriteDirectory(dir: File): Closeable = synchronized(lock) {
        if (dir in dnsHolders) throw LinuxEnvironmentBusyException("Independent Linux resolver writer is in use")
        val held = acquire(File(dir, "dns.lock"), false)
        dnsHolders.add(dir)
        var closed = false
        Closeable { synchronized(lock) {
            if (!closed) {
                closed = true
                try { held.close() } finally { dnsHolders.remove(dir) }
            }
        } }
    }

    fun maintenance(context: Context, distro: LinuxTerminalRuntime): Closeable = maintenance(context, distro.container)

    internal fun maintenance(context: Context, environment: String): Closeable = synchronized(lock) {
        require(environment.matches(Regex("[a-z0-9][a-z0-9-]{0,79}")))
        val dir = directory(context, environment)
        val lease = maintenanceDirectory(dir)
        try {
            val dns = dnsWriteDirectory(dir)
            Closeable { try { dns.close() } finally { lease.close() } }
        } catch (failure: Exception) {
            lease.close()
            throw failure
        }
    }

    internal data class Admission(val state: String, val tickets: List<String>)

    fun admission(context: Context, distro: LinuxTerminalRuntime): Admission = synchronized(lock) {
        admissionDirectory(directory(context, distro))
    }

    internal fun admissionDirectory(dir: File): Admission = synchronized(lock) {
        val local = holders[dir]
        if (local != null) return@synchronized Admission(
            if (local.exclusive) "MAINTENANCE" else "IN_USE",
            unconfirmed(dir))
        // Never open a second fcntl descriptor for a lock held in this process.
        // Contended listings are advisory; only a listing under both exclusive
        // locks can prove that no unconfirmed ticket remains. A pre-lock
        // listing could miss a ticket armed by a process that then exited.
        val owner = try { acquire(File(dir, "owner.lock"), false) }
        catch (_: Exception) {
            // A foreign shared owner is not maintenance. Acquire a compatible
            // read admission briefly to distinguish the two, without claiming
            // an idle state or stopping any execution.
            return@synchronized try {
                acquire(File(dir, "owner.lock"), true).use {
                    acquire(File(dir, "use.lock"), true).use {
                        Admission("IN_USE", unconfirmed(dir))
                    }
                }
            } catch (_: Exception) {
                Admission("IN_USE_OR_MAINTENANCE", outstanding(dir).sorted())
            }
        }
        try {
            val use = try { acquire(File(dir, "use.lock"), false) }
            catch (_: Exception) {
                return@synchronized Admission("IN_USE_OR_MAINTENANCE", outstanding(dir).sorted())
            }
            use.use {
                val tickets = outstanding(dir).sorted()
                Admission(if (tickets.isEmpty()) "IDLE" else "UNCONFIRMED", tickets)
            }
        } finally { owner.close() }
    }

    private data class Ticket(val transport: String, val id: String, val executor: String)

    /** A valid foreign ticket is live only while its exact inode is locked
     * by another JVM. A released lock is never cleanup proof; native recovery
     * still needs an inactive session lease and outer-supervisor attestation.
     * Publication exposes only the completely written, already locked inode. */
    private fun unconfirmed(directory: File): List<String> = outstanding(directory).sorted().filter { name ->
        val path = File(directory, name).toPath()
        if (path in liveTickets) return@filter false
        if (Files.notExists(path, NOFOLLOW_LINKS)) return@filter false
        val live = runCatching {
            require(name.matches(Regex("execution-[0-9a-f-]{36}")) && Files.isRegularFile(path, NOFOLLOW_LINKS))
            FileChannel.open(path, setOf(READ, WRITE, NOFOLLOW_LINKS)).use { channel ->
                val acquired = channel.tryLock()
                if (acquired != null) {
                    acquired.release()
                    false
                } else {
                    readTicket(path) // malformed locked tickets are still unknown
                    true
                }
            }
        }.getOrDefault(false)
        !live && !Files.notExists(path, NOFOLLOW_LINKS)
    }

    private fun readTicket(path: java.nio.file.Path): Ticket {
        synchronized(lock) { liveTickets[path]?.let { return it } }
        require(path.fileName.toString().matches(Regex("execution-[0-9a-f-]{36}")) &&
            Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) in 1..512)
        val lines = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(513).decodeToString().lines() }
            .dropLastWhile { it.isEmpty() }
        require(lines.size == 3 && lines[0] in setOf("stdio", "pty") &&
            lines[1].matches(Regex("[0-9a-f]{32}")) && lines[2] in ticketExecutorIds)
        return Ticket(lines[0], lines[1], lines[2])
    }

    private fun inspectTicket(context: Context, ticket: Ticket): PersistedRuntimeExecution? =
        if (ticket.transport == "stdio") RustTerminalRuntime.inspectStdio(context, ticket.id)
        else RustTerminalRuntime.inspect(context, ticket.id)

    private fun canRecover(ticket: Ticket, record: PersistedRuntimeExecution?): Boolean =
        record?.confirmsCleanup(ticket.id, record.exitCode, ticket.transport == "stdio") == true

    /** Do not prune evidence while any distribution ticket references it.
     * Unknown or malformed ticket files conservatively retain evidence. */
    fun hasExecutionTicket(context: Context, id: String): Boolean = synchronized(lock) {
        (LinuxTerminalRuntime.entries.map { it.container } + "termux").any { environment ->
            val dir = File(context.noBackupFilesDir.canonicalFile, "linux-environment-leases-v1/$environment")
            if (Files.notExists(dir.toPath(), NOFOLLOW_LINKS)) false
            else runCatching {
                require(dir.canonicalFile == dir.absoluteFile && Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS))
                outstanding(dir).any { name ->
                    runCatching { readTicket(File(dir, name).toPath()).id == id }.getOrDefault(true)
                }
            }.getOrDefault(true)
        }
    }

    /** Explicit recovery takes the same exclusive owner/use locks and the DNS
     * writer gate. Only native outer-cleanup proof plus an inactive lease admits
     * deletion of that exact ticket. Explicit historical recovery may archive inactive records. */
    fun recoverTickets(context: Context, distro: LinuxTerminalRuntime, retireHistorical: Boolean = false) {
        val dir = directory(context, distro)
        val archive: ((File) -> Unit)? = if (retireHistorical) { file ->
            // Both current environment locks are exclusive. Retire an existing
            // native record under its own lock before releasing historical admission.
            val ticket = runCatching { readTicket(file.toPath()) }.getOrNull()
            if (ticket != null && !RustTerminalRuntime.retireInactive(context, ticket.id, ticket.transport == "stdio"))
                throw LinuxEnvironmentBusyException("Historical execution is still active or cannot be retired: " + ticket.id)
            archiveHistoricalTicket(dir, file)
        } else null
        withRecoveredMaintenanceDirectory(dir, cleanupAttestation(context), archive) {}
    }

    internal fun archiveHistoricalTicket(dir: File, file: File) {
        synchronized(lock) { check(holders[dir]?.exclusive == true) }
        require(file.parentFile == dir && file.name in outstanding(dir))
        val root = File(checkNotNull(dir.parentFile?.parentFile), "linux-environment-lease-history-v1")
        val target = File(root, dir.name)
        Files.createDirectories(target.toPath())
        require(target.canonicalFile == target.absoluteFile)
        val batch = Files.createTempDirectory(target.toPath(), "retired-")
        Files.move(file.toPath(), batch.resolve(file.name), ATOMIC_MOVE)
    }

    /** Keep the environment exclusive from recovery through conversion and preference publication.
     * Unlike standalone manual maintenance, a switch never archives unreadable or unbound tickets. */
    internal fun <T> withExecutorSwitch(context: Context, distro: LinuxTerminalRuntime,
        recoverInactive: Boolean, onRecovering: () -> Unit, action: () -> T): T {
        val dir = directory(context, distro)
        val retire: ((String, Boolean) -> Boolean)? = if (recoverInactive) { id, stdio ->
            RustTerminalRuntime.retireInactive(context, id, stdio, expectedUseLock = File(dir, "use.lock"))
        } else null
        val attest = cleanupAttestation(context)
        return withSwitchMaintenanceDirectory(dir, { id, stdio ->
            onRecovering()
            attest(id, stdio)
        }, retire, action)
    }

    internal fun <T> withSwitchMaintenanceDirectory(dir: File, confirmsCleanup: (String, Boolean) -> Boolean,
        retireInactive: ((String, Boolean) -> Boolean)?, action: () -> T): T {
        val archive: ((File) -> Unit)? = if (retireInactive != null) { file ->
            val path = file.toPath()
            val ticket = runCatching { readTicket(path) }.getOrNull()
            if (ticket == null || !retireInactive(ticket.id, ticket.transport == "stdio") ||
                runCatching { readTicket(path) }.getOrNull() != ticket) {
                throw LinuxEnvironmentUnconfirmedException()
            }
            archiveHistoricalTicket(dir, file)
        } else null
        return withRecoveredMaintenanceDirectory(dir, confirmsCleanup, archive, action)
    }

    internal fun <T> withRecoveredMaintenanceDirectory(dir: File, confirmsCleanup: (String, Boolean) -> Boolean,
        archiveUnconfirmed: ((File) -> Unit)? = null, action: () -> T): T =
        acquireMaintenanceDirectory(dir, allowTickets = true).use {
            dnsWriteDirectory(dir).use {
                recoverDirectoryTickets(dir, confirmsCleanup, archiveUnconfirmed)
                action()
            }
        }

    private fun cleanupAttestation(context: Context): (String, Boolean) -> Boolean = { id, stdio ->
        val record = if (stdio) RustTerminalRuntime.inspectStdio(context, id)
            else RustTerminalRuntime.inspect(context, id)
        record?.confirmsCleanup(id, record.exitCode, stdio) == true ||
            (record == null && RustTerminalRuntime.sealUnstarted(context, id, stdio))
    }

    /** Called with exclusive owner/use locks held. */
    private fun recoverDirectoryTickets(dir: File, confirmsCleanup: (String, Boolean) -> Boolean,
        archiveUnconfirmed: ((File) -> Unit)? = null) {
        // Check native evidence even when many historical tickets have accumulated.
        for (name in outstanding(dir)) {
            val path = File(dir, name).toPath()
            runCatching {
                val ticket = readTicket(path)
                if (confirmsCleanup(ticket.id, ticket.transport == "stdio") && readTicket(path) == ticket) {
                    Files.delete(path)
                }
            }
        }
        // Normal maintenance remains strict. Only explicit recovery archives
        // historical evidence; current environment locks remain mandatory.
        if (archiveUnconfirmed != null) outstanding(dir).sorted().forEach { name ->
            archiveUnconfirmed(File(dir, name))
        }
        if (outstanding(dir).isNotEmpty()) throw LinuxEnvironmentUnconfirmedException()
    }

    /** A worker's terminal record does not by itself prove that the outer Rust
     * subreaper completed its final descendant cleanup. */
    suspend fun diagnoseTickets(context: Context, distro: LinuxTerminalRuntime,
        names: List<String>? = null): List<String> {
        // Snapshot metadata under the JVM lock, but never hold it while starting
        // native status processes (each can take seconds).
        val tickets = synchronized(lock) {
            val dir = directory(context, distro)
            val present = outstanding(dir)
            (names?.filter { it in present } ?: present.sorted()).take(64).map { name ->
                name to runCatching { readTicket(File(dir, name).toPath()) }.getOrNull()
            }
        }
        return tickets.map { (name, ticket) ->
            currentCoroutineContext().ensureActive()
            if (ticket == null) "$name: invalid or unreadable ticket; preserved"
            else runCatching {
                val record = inspectTicket(context, ticket)
                "${ticket.transport} ${ticket.id} ${ticket.executor}: ${record?.phase ?: "UNKNOWN"} / ${record?.exitCode ?: "?"}; " +
                    if (canRecover(ticket, record)) "native cleanup attested; recover when idle" else "cleanup not confirmed"
            }.getOrElse { "$name: native cleanup status unavailable; preserved" }
        }
    }

    internal fun maintenanceDirectory(dir: File): Closeable =
        acquireMaintenanceDirectory(dir, allowTickets = false)

    private fun acquireMaintenanceDirectory(dir: File, allowTickets: Boolean): Closeable = synchronized(lock) {
        if (dir in holders) throw LinuxEnvironmentBusyException("Independent Linux environment is in use")
        val owner = acquire(File(dir, "owner.lock"), false)
        var use: HeldLock? = null
        try {
            use = acquire(File(dir, "use.lock"), false)
            discardUnpublishedTickets(dir)
            check(allowTickets || outstanding(dir).isEmpty()) { "Unconfirmed prior execution; maintenance refused" }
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
        runCatching {
            val record = if (stdio) RustTerminalRuntime.inspectStdio(context, id) else RustTerminalRuntime.inspect(context, id)
            record?.confirmsCleanup(id, code, stdio) == true
        }.getOrDefault(false)
}
