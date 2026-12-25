package ai.antigem.data.local

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.FileAlreadyExistsException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/** Application-private token lease shared by the App and the one Android native
 * host. Rust receives no physical path. A producer cannot remove its stage
 * while the consuming executor owns the same OS file lock. */
object AgyNativePluginImportScope {
    private val hex = Regex("[a-f0-9]{32}")
    private val stageName = Regex("[a-f0-9]{32}/[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
    private const val MAX_BYTES = 16 * 1024L
    private const val LEASE_MS = 300_000L
    private val privateMode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
    // POSIX locks are per process: never open/close a second descriptor for
    // the same token in this process while the first descriptor owns a lock.
    private val localTurns = Array(32) { Mutex() }
    private fun localTurn(token: String) = localTurns[token.hashCode() and 31]

    private fun directoryIdentity(file: File): Pair<Long, Long> {
        check(file.absoluteFile == file.canonicalFile && Files.isDirectory(file.toPath(), NOFOLLOW_LINKS))
        return Os.lstat(file.path).let { it.st_dev to it.st_ino }
    }

    private fun leasePath(context: Context, token: String, createRoot: Boolean): File {
        require(hex.matches(token))
        val root = File(context.applicationContext.noBackupFilesDir.canonicalFile, "native-plugin-stage-v1")
        if (createRoot && !root.exists()) try {
            Files.createDirectory(root.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        } catch (_: FileAlreadyExistsException) { /* Verify the winner below. */ }
        directoryIdentity(root)
        val info = Os.lstat(root.path)
        check(info.st_uid == Process.myUid() && (info.st_mode and 0b000111111) == 0) {
            "Native plugin lease directory is not app-private"
        }
        return File(root, token)
    }

    private fun leaseIdentity(file: File): Pair<Long, Long> {
        check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) { "Native plugin source expired" }
        val info = Os.lstat(file.path)
        check(info.st_uid == Process.myUid() && (info.st_mode and 0b000111111) == 0 && info.st_nlink == 1L) {
            "Native plugin lease is not app-private"
        }
        return info.st_dev to info.st_ino
    }

    private fun verifyFeedback(file: File) {
        val expected = AgyNativeFeedbackLease.pluginFiles()
        check(file.list()?.toSet() == expected.keys)
        expected.forEach { (name, text) ->
            val source = File(file, name)
            check(Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS) &&
                source.length() == text.toByteArray(Charsets.UTF_8).size.toLong() && source.readText() == text)
        }
    }

    private fun locate(context: Context, runtime: RuntimeEnvironment, path: String, feedback: Boolean): File =
        if (feedback) {
            check(runtime is RuntimeEnvironment.Termux)
            File(path).absoluteFile.also {
                check(it.parentFile?.canonicalFile == context.cacheDir.canonicalFile &&
                    it.name.startsWith("agy-feedback-plugin-"))
                verifyFeedback(it)
            }
        } else {
            val home = if (runtime is RuntimeEnvironment.Termux) File(runtime.homePath).canonicalPath else runtime.homePath
            val prefix = "$home/.agclio/plugin-staging/"
            check(path.startsWith(prefix) && stageName.matches(path.removePrefix(prefix)))
            val mappedHome = checkNotNull(RuntimeEnvironments.guestHostFile(context, runtime, home)).canonicalFile
            File(mappedHome, path.removePrefix("$home/")).also {
                check(RuntimeEnvironments.guestHostFile(context, runtime, path)?.canonicalFile == it)
            }
        }

    private suspend fun lock(channel: FileChannel): FileLock {
        while (true) {
            try { channel.tryLock()?.let { return it } } catch (_: OverlappingFileLockException) { /* Same process. */ }
            delay(25)
        }
    }

    private fun write(channel: FileChannel, payload: JSONObject) {
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BYTES)
        val data = ByteBuffer.wrap(bytes)
        while (data.hasRemaining()) channel.write(data)
        channel.force(true)
    }

    private fun read(channel: FileChannel): JSONObject {
        val size = channel.size()
        require(size in 1..MAX_BYTES)
        val data = ByteBuffer.allocate(size.toInt())
        while (data.hasRemaining()) if (channel.read(data) < 0) throw EOFException("Native plugin lease ended")
        return JSONObject(data.array().decodeToString(throwOnInvalidSequence = true))
    }

    suspend fun <T> register(context: Context, runtime: RuntimeEnvironment, profile: String,
        path: String, feedback: Boolean, operation: suspend (String) -> T): T {
        val app = context.applicationContext
        val token = UUID.randomUUID().toString().replace("-", "")
        val (file, identity) = withContext(Dispatchers.IO) {
            check(RuntimeEnvironments.current(app).identity == runtime.identity &&
                AgentPersistentStorage.configuredProfile(app) == profile)
            val generation = checkNotNull(LocalServerManager.rustHostConnection().generation)
            val physical = locate(app, runtime, path, feedback)
            val (device, inode) = directoryIdentity(physical)
            val file = leasePath(app, token, createRoot = true)
            var created = false
            try {
                FileChannel.open(file.toPath(), setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS), privateMode).use {
                    created = true
                    write(it, JSONObject().put("runtime", runtime.id).put("profile", profile)
                        .put("generation", generation).put("path", path).put("device", device)
                        .put("inode", inode).put("feedback", feedback).put("expires", SystemClock.elapsedRealtime() + LEASE_MS))
                }
                file to leaseIdentity(file)
            } catch (failure: Throwable) {
                if (created) runCatching { Files.deleteIfExists(file.toPath()) }
                throw failure
            }
        }
        try { return operation(token) } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                // Failure to confirm cleanup must not allow the caller's
                // finally block to silently remove a stage under a live tool.
                localTurn(token).withLock {
                    FileChannel.open(file.toPath(), READ, WRITE, NOFOLLOW_LINKS).use { channel ->
                        lock(channel).use {
                            check(leaseIdentity(file) == identity) { "Native plugin stage lease changed" }
                            Files.delete(file.toPath())
                        }
                    }
                }
            }
        }
    }

    suspend fun <T> use(context: Context, runtime: RuntimeEnvironment, profile: String,
        generation: String, token: String, feedback: Boolean, operation: suspend (String) -> T): T =
        withContext(Dispatchers.IO) {
            val file = leasePath(context, token, createRoot = false)
            localTurn(token).withLock {
                val initial = leaseIdentity(file)
                FileChannel.open(file.toPath(), READ, WRITE, NOFOLLOW_LINKS).use { channel ->
                    lock(channel).use {
                        check(leaseIdentity(file) == initial)
                        val lease = read(channel)
                        val now = SystemClock.elapsedRealtime()
                        val expires = lease.getLong("expires")
                        check(lease.getString("runtime") == runtime.id && lease.getString("profile") == profile &&
                            lease.getString("generation") == generation && lease.getBoolean("feedback") == feedback &&
                            expires in now..(now + LEASE_MS))
                        val path = lease.getString("path")
                        val physical = locate(context, runtime, path, feedback)
                        check(directoryIdentity(physical) == (lease.getLong("device") to lease.getLong("inode")))
                        operation(path)
                    }
                }
            }
        }
}
