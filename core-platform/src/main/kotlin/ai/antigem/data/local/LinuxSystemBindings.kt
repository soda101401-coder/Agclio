package ai.antigem.data.local

import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** PRoot system bindings, separate from user files and shared component projections. */
internal object LinuxSystemBindings {
    private val devices = listOf("null", "zero", "random", "urandom", "tty", "ptmx", "pts")
    private val lock = Any()

    val bootTimeSeconds: Long by lazy {
        (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 1000L
    }

    fun validInstalledImage(record: String, catalog: String): Boolean {
        // A catalog digest update is not an uninstall. Still reject a record
        // from another distribution/tag or a malformed digest.
        return record.substringBefore('@') == catalog.substringBefore('@') &&
            record.count { it == '@' } == 1 &&
            record.substringAfter('@').matches(Regex("sha256:[0-9a-f]{64}"))
    }

    fun deviceBinds(hostDev: File): List<String> = devices.mapNotNull { name ->
        val source = File(hostDev, name)
        if (source.exists()) "${source.absolutePath}:/dev/$name" else null
    }

    /** Host scratch directories are scoped to the installed environment. */
    fun executorScratch(cache: File, environment: String): File = synchronized(lock) {
        require(environment.matches(Regex("[a-zA-Z0-9_-]+")))
        val base = File(cache, "lx")
        val dir = File(base, environment)
        for (entry in listOf(base, dir)) {
            if (!Files.exists(entry.toPath(), NOFOLLOW_LINKS)) {
                try { Files.createDirectory(entry.toPath()) }
                catch (_: java.nio.file.FileAlreadyExistsException) { }
            }
            require(Files.isDirectory(entry.toPath(), NOFOLLOW_LINKS)) {
                "Unsafe Linux executor scratch directory"
            }
            Files.setPosixFilePermissions(entry.toPath(),
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        }
        dir
    }

    /** Default identity for guest root, with explicit request overrides. */
    internal fun guestIdentity(root: File, overrides: Map<String, String>): Map<String, String> {
        val etc = File(root, "etc")
        val passwd = File(etc, "passwd")
        val entry = if (Files.isDirectory(etc.toPath(), NOFOLLOW_LINKS) &&
            Files.isRegularFile(passwd.toPath(), NOFOLLOW_LINKS) && passwd.length() <= 1024 * 1024)
            runCatching { passwd.useLines { lines -> lines.map { it.split(':') }
                .firstOrNull { it.size == 7 && it[0] == "root" && it[2] == "0" && it[3] == "0" } } }.getOrNull()
        else null
        fun guestPath(value: String?, fallback: String): String =
            value?.takeIf { it.startsWith("/") && it.none { c -> c == '\u0000' || c == '\n' || c == '\r' } } ?: fallback
        val home = overrides["HOME"] ?: guestPath(entry?.get(5), "/root")
        return mapOf("HOME" to home, "USER" to "root", "LOGNAME" to "root",
            "SHELL" to guestPath(entry?.get(6), "/bin/sh"), "LANG" to "C.UTF-8",
            "XDG_CONFIG_HOME" to "$home/.config", "XDG_DATA_HOME" to "$home/.local/share",
            "XDG_CACHE_HOME" to "$home/.cache") + overrides
    }

    /** The probe uses persistent private storage, never cache or shared projects.
     * Each probe gets a separate directory; failure never removes user metadata. */
    internal fun hardlinkProbeDirectory(root: File): File = synchronized(lock) {
        val parent = requireNotNull(root.parentFile)
        require(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS) &&
            Files.isDirectory(parent.toPath(), NOFOLLOW_LINKS))
        val dir = File(parent, "hardlink-probes")
        if (!Files.exists(dir.toPath(), NOFOLLOW_LINKS)) {
            try { Files.createDirectory(dir.toPath()) } catch (_: java.nio.file.FileAlreadyExistsException) { }
        }
        require(Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) { "Unsafe PRoot hardlink probe directory" }
        Files.setPosixFilePermissions(dir.toPath(),
            java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        Files.createTempDirectory(dir.toPath(), "probe-").toFile().canonicalFile
    }

    enum class HardlinkMetadata { CLEAR, LEGACY, MANAGED, UNKNOWN }

    // A future scoped executor stores absolute host paths in its link chains.
    // The record and backing must travel together, and a relocated store must
    // not be silently treated as compatible. Neither is created on normal launch.
    internal fun hardlinkStore(root: File): File =
        File(requireNotNull(root.parentFile), "proot-hardlinks-v1")

    internal fun hardlinkRecord(root: File): String =
        "agclio-proot-l2s-v1\nroot=${root.canonicalPath}\nbacking=${File(hardlinkStore(root), "backing").canonicalPath}\n"

    internal fun hardlinkMetadata(root: File): HardlinkMetadata = runCatching {
        val parent = requireNotNull(root.parentFile).toPath()
        if (!Files.isDirectory(parent, NOFOLLOW_LINKS) ||
            !Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) return@runCatching HardlinkMetadata.UNKNOWN
        val legacy = File(root, ".l2s").toPath()
        val store = hardlinkStore(root).toPath()
        val legacyPresent = if (Files.notExists(legacy, NOFOLLOW_LINKS)) false else {
            if (!Files.isDirectory(legacy, NOFOLLOW_LINKS)) return@runCatching HardlinkMetadata.UNKNOWN
            Files.newDirectoryStream(legacy).use { it.iterator().hasNext() }
        }
        if (Files.notExists(store, NOFOLLOW_LINKS)) {
            return@runCatching if (legacyPresent) HardlinkMetadata.LEGACY else HardlinkMetadata.CLEAR
        }
        if (!Files.isDirectory(store, NOFOLLOW_LINKS)) return@runCatching HardlinkMetadata.UNKNOWN
        val record = store.resolve("format")
        val backing = store.resolve("backing")
        if (legacyPresent || !Files.isRegularFile(record, NOFOLLOW_LINKS) ||
            !Files.isDirectory(backing, NOFOLLOW_LINKS) || Files.size(record) !in 1..16384 ||
            Files.readString(record) != hardlinkRecord(root)) return@runCatching HardlinkMetadata.UNKNOWN
        // Even an empty, registered store is executor-owned. A crash or stale
        // member can leave references not visible in the backing directory.
        HardlinkMetadata.MANAGED
    }.getOrDefault(HardlinkMetadata.UNKNOWN)

    /** Retain the existing fail-closed guard for both stable executors. */
    internal fun hasHardlinkMetadata(root: File): Boolean =
        hardlinkMetadata(root) != HardlinkMetadata.CLEAR

    /** Fill only missing paths. Never follow or replace guest-created links. */
    fun prepareGuestDevices(root: File) = synchronized(lock) {
        require(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
        fun directory(parent: File, name: String, permissions: String, sticky: Boolean = false): File {
            val dir = File(parent, name)
            if (!Files.exists(dir.toPath(), NOFOLLOW_LINKS)) {
                try {
                    Files.createDirectory(dir.toPath())
                    Files.setPosixFilePermissions(dir.toPath(),
                        java.nio.file.attribute.PosixFilePermissions.fromString(permissions))
                    if (sticky) Files.setAttribute(dir.toPath(), "unix:mode", 1023)
                } catch (_: java.nio.file.FileAlreadyExistsException) { }
            }
            return dir
        }
        directory(root, "tmp", "rwxrwxrwx", true)
        directory(root, "run", "rwxr-xr-x")
        val dev = directory(root, "dev", "rwxr-xr-x")
        if (Files.isDirectory(dev.toPath(), NOFOLLOW_LINKS)) {
            // A directory is not evidence that POSIX or System V IPC works.
            directory(dev, "shm", "rwxrwxrwx", true)
            for ((name, target) in mapOf("fd" to "../proc/self/fd", "stdin" to "fd/0",
                "stdout" to "fd/1", "stderr" to "fd/2")) {
                val path = File(dev, name).toPath()
                if (!Files.exists(path, NOFOLLOW_LINKS)) {
                    try { Files.createSymbolicLink(path, java.nio.file.Paths.get(target)) }
                    catch (_: java.nio.file.FileAlreadyExistsException) { }
                }
            }
        }
    }

    private fun readable(file: File): Boolean = try {
        file.inputStream().use { it.read() >= 0 }
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    // Process tools require btime and parsable CPU/load fields. These are
    // compatibility placeholders, NOT device CPU/load telemetry.
    internal fun procFallbacks(hostProc: File, bootSeconds: Long): Map<String, String> =
        linkedMapOf(
            "stat" to ("cpu  0 0 0 0 0 0 0 0 0 0\n" +
                "cpu0 0 0 0 0 0 0 0 0 0 0\n" +
                "intr 0\nctxt 0\nbtime $bootSeconds\nprocesses 0\n" +
                "procs_running 0\nprocs_blocked 0\nsoftirq 0 0 0 0 0 0 0 0 0 0 0\n"),
            "loadavg" to "0.00 0.00 0.00 0/0 0\n"
        ).filterKeys { !readable(File(hostProc, it)) }

    // Android's proc readability is a host-process capability, not a guest check.
    private val hostProcFallbacks by lazy { procFallbacks(File("/proc"), bootTimeSeconds) }

    fun prepareProcFallbacks(root: File, hostProc: File, bootSeconds: Long): List<String> = synchronized(lock) {
        val fallbacks = if (hostProc.path == "/proc" && bootSeconds == bootTimeSeconds)
            hostProcFallbacks else procFallbacks(hostProc, bootSeconds)
        if (fallbacks.isEmpty()) return@synchronized emptyList()
        val parent = requireNotNull(root.parentFile).absoluteFile
        // Android may spell app data through /data/user/0 or /data/data.
        // Check the environment directory itself and its private parent, not
        // string equality of the framework-supplied absolute and canonical paths.
        require(Files.isDirectory(parent.toPath(), NOFOLLOW_LINKS) &&
            Files.isDirectory(requireNotNull(parent.parentFile).toPath(), NOFOLLOW_LINKS) &&
            Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) {
            "Linux compatibility directory has an unsafe parent"
        }
        val dir = File(parent, "proc-compat").toPath()
        if (!Files.exists(dir, NOFOLLOW_LINKS)) {
            try { Files.createDirectory(dir) } catch (_: java.nio.file.FileAlreadyExistsException) { }
        }
        require(Files.isDirectory(dir, NOFOLLOW_LINKS)) { "Linux proc compatibility path is not a directory" }
        fallbacks.map { (name, content) ->
            val destination = dir.resolve(name)
            require(!Files.exists(destination, NOFOLLOW_LINKS) ||
                Files.isRegularFile(destination, NOFOLLOW_LINKS)) { "Unsafe proc compatibility file: $name" }
            if (!Files.isRegularFile(destination, NOFOLLOW_LINKS) ||
                Files.size(destination) != content.toByteArray().size.toLong() ||
                Files.readString(destination) != content) {
                val temp = Files.createTempFile(dir, ".$name-", ".tmp")
                try {
                    Files.writeString(temp, content)
                    Files.move(temp, destination, ATOMIC_MOVE, REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temp)
                }
            }
            "${destination.toAbsolutePath()}:/proc/$name"
        }
    }
}
