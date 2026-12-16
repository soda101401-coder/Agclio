package ai.agclio.rootterminal

import ai.agclio.rootterminal.RootTerminalLifecycle.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/** Companion-only. Pass a dedicated, existing app-private directory, never an external path. */
class FileRootTerminalState(directory: Path) : StateStore, OwnerLock {
    private val root = directory.toAbsolutePath().normalize()
    private val key = attrs(root).fileKey().also {
        require(attrs(root).isDirectory && root.toRealPath() == root && it != null)
    }

    override fun acquire(registration: Registration): AutoCloseable? =
        guard(leaf(registration, "owner.lock"))

    override fun load(registration: Registration): Snapshot? = runCatching {
        val file = leaf(registration, "state")
        read(file)?.takeIf { it.registration == registration }
    }.getOrNull()

    /** Trusted explicit provisioning only. Existing files (even unreadable/corrupt) are never reset. */
    fun provision(registration: Registration): Boolean = serial(registration) {
        val target = leaf(registration, "state")
        if (!Files.notExists(target, NOFOLLOW_LINKS)) return@serial false
        publish(target, Snapshot(registration, UUID.randomUUID(), State.Idle))
        true
    }

    override fun compareAndSet(previous: Snapshot, next: Snapshot): Boolean = serial(previous.registration) {
        if (previous.registration != next.registration || previous.revision == next.revision ||
            !valid(next)) return@serial false
        val target = leaf(previous.registration, "state")
        if (read(target) != previous) return@serial false
        publish(target, next)
        true
    }

    private inline fun serial(registration: Registration, work: () -> Boolean): Boolean = runCatching {
        guard(leaf(registration, "state.lock"))?.use { work() } ?: false
    }.getOrDefault(false)

    private fun checkRoot() {
        val current = attrs(root)
        check(current.isDirectory && current.fileKey() == key && root.toRealPath() == root)
    }

    private fun leaf(registration: Registration, suffix: String): Path {
        checkRoot()
        return root.resolve("${registration.instance}.$suffix")
    }

    private fun guard(file: Path): AutoCloseable? {
        // Acquire before opening a channel: closing another same-inode FD may drop
        // a POSIX lock held by the current process. Stripes affect availability only.
        val group = if (file.fileName.toString().endsWith(".owner.lock")) ownerStripes else stateStripes
        val local = group[Math.floorMod(file.hashCode(), group.size)]
        if (!local.tryAcquire()) return null
        var channel: FileChannel? = null
        var transferred = false
        try {
            checkRoot()
            if (!Files.notExists(file, NOFOLLOW_LINKS)) check(attrs(file).isRegularFile)
            val opened = FileChannel.open(file, CREATE, WRITE, NOFOLLOW_LINKS)
            channel = opened
            val lock = opened.tryLock() ?: return null
            val closed = AtomicBoolean()
            transferred = true
            return AutoCloseable {
                if (closed.compareAndSet(false, true)) {
                    try { lock.release() } finally {
                        try { opened.close() } finally { local.release() }
                    }
                }
            }
        } finally {
            if (!transferred) try { channel?.close() } finally { local.release() }
        }
    }

    private fun publish(target: Path, snap: Snapshot) {
        checkRoot()
        val tmp = Files.createTempFile(root, ".state-", ".tmp")
        try {
            val data = encode(snap)
            FileChannel.open(tmp, WRITE, NOFOLLOW_LINKS).use { channel ->
                val buffer = ByteBuffer.wrap(data)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            checkRoot()
            FileChannel.open(root, READ, NOFOLLOW_LINKS).use { directory ->
                // Reject filesystems/providers with no directory fsync before replacing a receipt.
                directory.force(true)
                checkRoot()
                Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING)
                directory.force(true)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun read(file: Path): Snapshot? {
        if (!attrs(file).isRegularFile) return null
        val buffer = ByteBuffer.allocate(256)
        FileChannel.open(file, READ, NOFOLLOW_LINKS).use { channel ->
            while (buffer.hasRemaining()) if (channel.read(buffer) < 0) break
        }
        if (!buffer.hasRemaining()) return null
        val input = DataInputStream(ByteArrayInputStream(buffer.array(), 0, buffer.position()))
        return input.use {
            check(it.readInt() == MAGIC)
            val registration = Registration(it.uuid(), it.uuid())
            val revision = it.uuid()
            fun receipt() = Receipt(registration, it.uuid(), it.readInt(), it.readLong(), it.uuid())
            val state = when (it.readUnsignedByte()) {
                0 -> State.Idle
                1 -> State.Starting(it.uuid())
                2 -> State.Running(receipt())
                3 -> State.Stopping(it.uuid(), receipt())
                else -> error("unknown state")
            }
            check(it.read() == -1)
            Snapshot(registration, revision, state)
        }
    }

    private fun valid(snap: Snapshot): Boolean = when (val state = snap.state) {
        is State.Running -> state.receipt.registration == snap.registration
        is State.Stopping -> state.receipt.registration == snap.registration
        else -> true
    }

    private fun encode(snap: Snapshot): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.writeInt(MAGIC)
            it.uuid(snap.registration.instance)
            it.uuid(snap.registration.generation)
            it.uuid(snap.revision)
            fun receipt(r: Receipt) {
                it.uuid(r.boot); it.writeInt(r.pid); it.writeLong(r.processStart); it.uuid(r.privateMount)
            }
            when (val state = snap.state) {
                State.Idle -> it.writeByte(0)
                is State.Starting -> { it.writeByte(1); it.uuid(state.operation) }
                is State.Running -> { it.writeByte(2); receipt(state.receipt) }
                is State.Stopping -> { it.writeByte(3); it.uuid(state.operation); receipt(state.receipt) }
            }
        }
        return bytes.toByteArray()
    }

    private fun DataInputStream.uuid() = UUID(readLong(), readLong())
    private fun DataOutputStream.uuid(value: UUID) { writeLong(value.mostSignificantBits); writeLong(value.leastSignificantBits) }

    private companion object {
        const val MAGIC = 0x41525431
        val ownerStripes = Array(256) { Semaphore(1) }
        val stateStripes = Array(256) { Semaphore(1) }
        fun attrs(path: Path): BasicFileAttributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    }
}
