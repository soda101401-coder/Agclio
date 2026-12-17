package ai.antigcn.rootchroot

import ai.antigem.data.local.ExternalPtyEvent
import ai.antigem.data.local.ExternalPtyTransport
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.UUID
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import javax.net.ssl.HttpsURLConnection

/** Owned by the separate same-signature companion, never registered as an Agent runtime. */
internal class RootUbuntuInstaller(private val context: Context) {
    private enum class Operation(val arg: String) { STATUS("status"), INSTALL("install"), OPEN("open") }

    /** Only from the user's foreground Start button. Never used by discovery. */
    suspend fun prepare(): Int = withContext(Dispatchers.IO) {
        val probe = spawn(Operation.STATUS)
        probe.outputStream.close()
        val installed = runInterruptible { probe.waitFor() }
        if (installed == 78) install() else installed
    }

    /** Called only by the companion's explicit local install action. Native code checks the exact digest. */
    suspend fun install(): Int = withContext(Dispatchers.IO) {
        val archive = URI.create(
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz"
        ).toURL().openConnection() as HttpsURLConnection
        archive.instanceFollowRedirects = false
        archive.connectTimeout = 15_000
        archive.readTimeout = 30_000
        try {
            if (archive.responseCode != 200) throw IOException("Canonical Ubuntu download failed")
            val process = spawn(Operation.INSTALL)
            try {
                archive.inputStream.use { source -> process.outputStream.use { target -> source.copyTo(target) } }
                runInterruptible { process.waitFor() }
            } finally {
                if (process.isAlive) process.destroy()
            }
        } finally {
            archive.disconnect()
        }
    }

    /** Called only by the companion's explicit local terminal action; the Root manager can deny it. */
    fun open(scope: CoroutineScope): RootUbuntuPty = RootUbuntuPty(spawn(Operation.OPEN), scope)

    private fun spawn(operation: Operation): Process {
        check(context.packageName == "ai.antigcn.rootchroot")
        val installDir = File(context.applicationInfo.nativeLibraryDir).canonicalFile
        val helper = File(installDir, "libagclio_root_ubuntu.so")
        check(helper.canonicalFile == helper && helper.isFile && helper.canExecute())
        val perms = Files.getPosixFilePermissions(helper.toPath())
        check(PosixFilePermission.GROUP_WRITE !in perms && PosixFilePermission.OTHERS_WRITE !in perms)
        check(!Files.isWritable(helper.toPath()) && !Files.isWritable(installDir.toPath()))
        // Only Android's immutable installed path and one private enum literal enter the standard Root-manager command.
        check(helper.path.matches(Regex("/data/app/[A-Za-z0-9_./=+~:-]+")))
        return ProcessBuilder("/system/bin/su", "-c", "${helper.path} ${operation.arg}")
             .apply { if (operation != Operation.OPEN) redirectError(File("/dev/null")) }
            .start()
    }
}

internal data class NativeRootReceipt(val boot: UUID, val pid: Int, val start: Long, val mount: Long)
internal enum class NativeRootEvent { READY, CLEAN }
internal data class NativeStatus(val event: NativeRootEvent, val receipt: NativeRootReceipt)

internal fun parseNativeStatus(line: String): NativeStatus? {
    val fields = line.split(' ')
    if (fields.size != 6 || fields[0] != "AGCLIO_ROOT_V1") return null
    val event = NativeRootEvent.entries.firstOrNull { it.name == fields[1] } ?: return null
    val boot = runCatching { UUID.fromString(fields[2]) }.getOrNull()
        ?.takeIf { it.toString() == fields[2] } ?: return null
    val pid = fields[3].toIntOrNull()?.takeIf { it > 1 } ?: return null
    val start = fields[4].toLongOrNull()?.takeIf { it > 0 } ?: return null
    val mount = fields[5].toLongOrNull()?.takeIf { it > 0 } ?: return null
    return NativeStatus(event, NativeRootReceipt(boot, pid, start, mount))
}

/** An in-process adapter for this exact native supervisor process. Its PTY stdout is never control data. */
internal class RootUbuntuPty(private val process: Process, scope: CoroutineScope) : ExternalPtyTransport {
    private val lock = Mutex()
    private val inputLock = Mutex()
    private val input = DataOutputStream(process.outputStream)
    private val transcript = ArrayDeque<ByteArray>()
    private var bytes = 0
    private var truncated = false
    private var attached: Channel<ExternalPtyEvent>? = null
    private var exited: ExternalPtyEvent.Exited? = null
    private val startup = CompletableDeferred<NativeRootReceipt?>()
    private val cleaned = CompletableDeferred<NativeRootReceipt?>()

    init {
        scope.launch(Dispatchers.IO) {
            var ready: NativeRootReceipt? = null
            var clean: NativeRootReceipt? = null
            try {
                process.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        val status = parseNativeStatus(line) ?: return@forEach
                        when (status.event) {
                            NativeRootEvent.READY -> if (ready == null && clean == null) {
                                ready = status.receipt
                                startup.complete(ready)
                            }
                            NativeRootEvent.CLEAN -> if (clean == null && ready == status.receipt) {
                                clean = ready
                            }
                        }
                    }
                }
            } finally {
                startup.complete(null)
                val code = runCatching { process.waitFor() }.getOrNull()
                cleaned.complete(clean.takeIf { code == 0 })
            }
        }
        scope.launch(Dispatchers.IO) {
            val chunk = ByteArray(4096)
            try {
                if (startup.await() == null) return@launch
                process.inputStream.use { source ->
                    while (true) {
                        val count = source.read(chunk)
                        if (count < 0) break
                        if (count == 0) continue
                        val data = chunk.copyOf(count)
                        lock.withLock {
                            transcript.addLast(data)
                            bytes += count
                            while (bytes > 65_536) {
                                bytes -= transcript.removeFirst().size
                                truncated = true
                            }
                            attached?.let { if (!it.trySend(ExternalPtyEvent.Output(data)).isSuccess) it.close() }
                        }
                    }
                }
            } finally {
                val state = ExternalPtyEvent.Exited(runCatching { process.waitFor() }.getOrNull())
                lock.withLock {
                    exited = state
                    attached?.let { it.trySend(state); it.close() }
                }
            }
        }
    }

    suspend fun awaitReady(): NativeRootReceipt? = withTimeoutOrNull(30_000) { startup.await() }
        ?.takeIf { process.isAlive }

    fun stillOwns(receipt: NativeRootReceipt): Boolean =
        process.isAlive && startup.getCompletedOrNull() == receipt

    fun provedClean(receipt: NativeRootReceipt): Boolean =
        !process.isAlive && cleaned.getCompletedOrNull() == receipt

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun <T> CompletableDeferred<T>.getCompletedOrNull(): T? =
        if (isCompleted && !isCancelled) getCompleted() else null

    override suspend fun attach(consume: suspend (ExternalPtyEvent) -> Unit) {
        if (startup.await() == null) {
            consume(ExternalPtyEvent.Exited(null))
            return
        }
        val next = Channel<ExternalPtyEvent>(64)
        val snapshot = lock.withLock {
            check(attached == null) { "Root terminal already attached" }
            attached = next
            Triple(transcript.toList(), truncated, exited)
        }
        try {
            snapshot.first.forEach { consume(ExternalPtyEvent.Output(it)) }
            consume(ExternalPtyEvent.Ready(snapshot.second))
            snapshot.third?.let { consume(it); return }
            for (event in next) {
                consume(event)
                if (event is ExternalPtyEvent.Exited) break
            }
        } finally {
            withContext(NonCancellable) { lock.withLock { if (attached === next) attached = null } }
            next.close()
        }
    }

    override suspend fun write(bytes: ByteArray) = runInterruptible(Dispatchers.IO) {
        require(bytes.size in 1..16_384)
        synchronized(input) {
            input.writeByte(1)
            input.writeShort(bytes.size)
            input.write(bytes)
            input.flush()
        }
    }

    override suspend fun resize(rows: Int, cols: Int) = runInterruptible(Dispatchers.IO) {
        require(rows in 1..1000 && cols in 1..1000)
        synchronized(input) {
            input.writeByte(2)
            input.writeShort(4)
            input.writeShort(rows)
            input.writeShort(cols)
            input.flush()
        }
    }

    suspend fun closeInput() = inputLock.withLock {
        runInterruptible(Dispatchers.IO) { synchronized(input) { runCatching { input.close() }; Unit } }
    }

    suspend fun stop(expected: NativeRootReceipt): Boolean {
        if (startup.getCompletedOrNull() != expected) return false
        closeInput()
        return withTimeoutOrNull(6_000) { cleaned.await() } == expected && !process.isAlive
    }
}
