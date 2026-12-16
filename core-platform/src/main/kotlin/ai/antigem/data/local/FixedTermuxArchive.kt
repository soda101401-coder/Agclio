package ai.antigem.data.local

import android.content.Context
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** Optional first install from the original, pinned Agclio Android 17 Termux archive. */
object FixedTermuxArchive {
    private const val SIZE = 329_327_616L
    private const val SHA = "7e8668d2a3c3490d4feb1d61f6238be4cbe57cfa0cf4e3cc3cf0e0b027266886"
    private const val MARKER = ".agclio-termux-pinned"
    private const val LIMIT = 3L * 1024 * 1024 * 1024
    private val installLock = Mutex()

    class StartupCheckFailed internal constructor(
        val cleanupUnconfirmed: Boolean = false,
        cause: Exception? = null,
    ) : IOException("The Termux shell did not pass its startup check.", cause)

    fun supported(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 37 && Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" &&
            context.packageName == "ai.antigcn" && RustProcessRuntime.packaged(context)

    internal fun installed(context: Context): Boolean {
        if (!supported(context)) return false
        return installedIn(context.filesDir)
    }

    internal fun installedIn(filesDir: File): Boolean {
        return runCatching {
            val root = File(filesDir.canonicalFile, "usr")
            val marker = File(root, MARKER)
            Files.isDirectory(root.toPath(), NOFOLLOW_LINKS) && Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) &&
                marker.readText() == SHA && File(root, "bin/bash").canExecute()
        }.getOrDefault(false)
    }

    /** Import intentionally omits the archived HOME; first launch must still have a private cwd. */
    internal fun prepareTerminalHome(filesDir: File): File {
        val home = File(filesDir.canonicalFile, "home")
        try {
            Files.createDirectory(home.toPath())
        } catch (_: FileAlreadyExistsException) {
            // Reopening the terminal must preserve the user's existing home.
        }
        check(Files.isDirectory(home.toPath(), NOFOLLOW_LINKS) && home.canExecute()) {
            "The Termux home directory is unavailable."
        }
        return home
    }

    internal suspend fun activateVerifiedPrefix(staged: Path, prefix: Path, verify: suspend () -> Unit) {
        check(Files.notExists(prefix, NOFOLLOW_LINKS))
        Files.move(staged, prefix, ATOMIC_MOVE)
        try {
            verify()
            coroutineContext.ensureActive()
            val verified = Files.writeString(staged.parent.resolve(MARKER), SHA, java.nio.file.StandardOpenOption.CREATE_NEW)
            Files.move(verified, prefix.resolve(MARKER), ATOMIC_MOVE)
        } catch (failure: Exception) {
            if (failure is StartupCheckFailed && failure.cleanupUnconfirmed) throw failure
            try {
                // Only this install's prefix moved here; the caller owns the maintenance lease.
                Files.move(prefix, staged, ATOMIC_MOVE)
            } catch (rollback: IOException) {
                failure.addSuppressed(rollback)
                if (failure !is kotlinx.coroutines.CancellationException) throw StartupCheckFailed(true, failure)
            }
            throw failure
        }
    }

    suspend fun install(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        installLock.withLock {
            check(supported(context)) { "This archive requires Agclio ARM64 on Android 17 or newer." }
            val prefix = LocalEnvironmentManager.getPrefixDir(context).toPath()
            check(Files.notExists(prefix, NOFOLLOW_LINKS)) { "An existing Termux directory was left unchanged." }
            val work = Files.createTempDirectory(context.filesDir.canonicalFile.toPath(), ".termux-import-").toFile()
            try {
                val zip = File(work, "archive.zip")
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(128 * 1024)
                val input = checkNotNull(context.contentResolver.openInputStream(uri))
                var total = 0L
                input.use { source ->
                    zip.outputStream().use { sink ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = source.read(buffer)
                            if (n < 0) break
                            total += n
                            check(total <= SIZE) { "Not the pinned Termux archive." }
                            digest.update(buffer, 0, n)
                            sink.write(buffer, 0, n)
                        }
                    }
                }
                check(total == SIZE && digest.digest().joinToString("") { "%02x".format(it) } == SHA) {
                    "Not the pinned Termux archive."
                }
                val staged = Files.createDirectory(File(work, "usr").toPath())
                val links = mutableListOf<Pair<Path, Path>>()
                var expanded = 0L
                val seen = mutableSetOf<Path>()
                ZipFile.builder().setFile(zip).get().use { entries ->
                    for (entry in entries.entries) {
                        coroutineContext.ensureActive()
                        val name = entry.name.trimEnd('/')
                        if (!name.startsWith("usr/")) continue // No archive home or credentials.
                        val sub = name.removePrefix("usr/")
                        check(sub.split('/').all { it.isNotEmpty() && it != "." && it != ".." && 92.toChar() !in it })
                        val dest = staged.resolve(sub)
                        check(seen.add(dest) && sub != MARKER)
                        Files.createDirectories(dest.parent)
                        when {
                            entry.isDirectory -> Files.createDirectories(dest)
                            entry.isUnixSymlink -> {
                                check(entry.size in 1L..4096L)
                                val raw = Path.of(entries.getUnixSymlink(entry))
                                val link = if (raw.isAbsolute) {
                                    val normalized = raw.normalize()
                                    val original = PinnedTermuxPrefix.archivePrefixes.firstOrNull(normalized::startsWith)
                                    val rel = when {
                                        normalized.startsWith(prefix) -> prefix.relativize(normalized)
                                        original != null -> original.relativize(normalized)
                                        else -> error("The archived link is outside the supported prefix.")
                                    }
                                    dest.parent.relativize(staged.resolve(rel))
                                } else raw
                                check(dest.parent.resolve(link).normalize().startsWith(staged))
                                links += dest to link
                            }
                            else -> {
                                check(entry.size in 0L..LIMIT && entry.size <= LIMIT - expanded)
                                expanded += entry.size
                                entries.getInputStream(entry).use { member ->
                                    Files.newOutputStream(dest, java.nio.file.StandardOpenOption.CREATE_NEW).use { out ->
                                        var left = entry.size
                                        while (true) {
                                            coroutineContext.ensureActive()
                                            val n = member.read(buffer)
                                            if (n < 0) break
                                            left -= n
                                            check(left >= 0)
                                            out.write(buffer, 0, n)
                                        }
                                        check(left == 0L)
                                    }
                                }
                                // Same-size path relocation from the former installer, only after
                                // verification and before activating this copy of the fixed ZIP.
                                PinnedTermuxPrefix.relocate(dest.toFile())
                                if (entry.unixMode and 0b001001001 != 0) check(dest.toFile().setExecutable(true, true))
                            }
                        }
                    }
                }
                links.forEach { (dest, link) -> Files.createSymbolicLink(dest, link) }
                for (command in listOf("bash", "sh", "tmux")) {
                    val bin = staged.resolve("bin/$command")
                    check(Files.isExecutable(bin) && bin.toRealPath().startsWith(staged)) {
                        "The archive does not contain a usable $command."
                    }
                }
                Files.createDirectories(staged.resolve("tmp"))
                val lease = LinuxEnvironmentLease.prepareTermuxPersistenceLease(context)
                LinuxEnvironmentLease.maintenanceDirectory(lease).use {
                    coroutineContext.ensureActive()
                    check(Files.notExists(prefix, NOFOLLOW_LINKS)) { "An existing Termux directory was left unchanged." }
                    val home = prepareTerminalHome(context.filesDir)
                    val projects = File(home, "projects").toPath()
                    if (Files.notExists(projects, NOFOLLOW_LINKS)) {
                        try { Files.createDirectory(projects) } catch (_: FileAlreadyExistsException) {}
                    }
                    activateVerifiedPrefix(staged, prefix) {
                        TermuxBootstrapHealth.verify(context, prefix.toFile(), home)
                    }
                }
            } finally {
                // Kotlin File.deleteRecursively follows directory links; use the non-following NIO walk.
                Files.walk(work.toPath()).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
                }
            }
        }
    }
}
