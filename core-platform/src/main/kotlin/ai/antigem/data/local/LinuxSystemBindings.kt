package ai.antigem.data.local

import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.ConcurrentHashMap

/** PRoot system bindings, separate from user files and shared component projections. */
internal object LinuxSystemBindings {
    private val devices = listOf("null", "zero", "random", "urandom", "tty", "ptmx", "pts")
    private val lock = Any()
    private val preparedScratchDirs = ConcurrentHashMap<String, Boolean>()
    private data class CachedPasswdIdentity(val length: Long, val modified: Long, val home: String, val shell: String)
    private val passwdIdentityCache = ConcurrentHashMap<String, CachedPasswdIdentity>()
    private val preparedProcFallbackCache = ConcurrentHashMap<String, List<Pair<java.nio.file.Path, Long>>>()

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
    fun executorScratch(cache: File, environment: String): File {
        require(environment.matches(Regex("[a-zA-Z0-9_-]+")))
        val base = File(cache, "lx")
        val dir = File(base, environment)
        val cacheKey = dir.absolutePath
        if (preparedScratchDirs.containsKey(cacheKey) &&
            Files.isDirectory(base.toPath(), NOFOLLOW_LINKS) &&
            Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) {
            return dir
        }
        return synchronized(lock) {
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
            preparedScratchDirs[cacheKey] = true
            dir
        }
    }

    /** Default identity for guest root, with explicit request overrides. */
    internal fun guestIdentity(root: File, overrides: Map<String, String>): Map<String, String> {
        fun guestPath(value: String?, fallback: String): String =
            value?.takeIf { it.startsWith("/") && it.none { c -> c == '\u0000' || c == '\n' || c == '\r' } } ?: fallback
        val etc = File(root, "etc")
        val passwd = File(etc, "passwd")
        val passwdPath = passwd.absolutePath
        var resolvedHome = "/root"
        var resolvedShell = "/bin/sh"
        if (Files.isDirectory(etc.toPath(), NOFOLLOW_LINKS) &&
            Files.isRegularFile(passwd.toPath(), NOFOLLOW_LINKS)) {
            val length = passwd.length()
            val modified = passwd.lastModified()
            val cached = passwdIdentityCache[passwdPath]
            if (cached != null && cached.length == length && cached.modified == modified) {
                resolvedHome = cached.home
                resolvedShell = cached.shell
            } else if (length <= 1024 * 1024) {
                val entry = runCatching {
                    passwd.useLines { lines ->
                        lines.map { it.split(':') }
                            .firstOrNull { it.size == 7 && it[0] == "root" && it[2] == "0" && it[3] == "0" }
                    }
                }.getOrNull()
                resolvedHome = guestPath(entry?.get(5), "/root")
                resolvedShell = guestPath(entry?.get(6), "/bin/sh")
                passwdIdentityCache[passwdPath] = CachedPasswdIdentity(length, modified, resolvedHome, resolvedShell)
            }
        }
        val home = overrides["HOME"] ?: resolvedHome
        return mapOf("HOME" to home, "USER" to "root", "LOGNAME" to "root",
            "SHELL" to resolvedShell, "LANG" to "C.UTF-8",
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

    enum class HardlinkMetadata { CLEAR, CREST, PROOT, LEGACY, MANAGED, UNKNOWN }

    internal fun executorOwnerFile(root: File) = File(requireNotNull(root.parentFile), "executor-format-v1")

    internal fun executorOwner(root: File): LinuxExecutor? {
        val file = executorOwnerFile(root).toPath()
        if (Files.notExists(file, NOFOLLOW_LINKS)) return null
        require(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) in 1L..8L) {
            "Invalid Linux executor format marker"
        }
        return LinuxExecutor.valueOf(Files.readString(file))
    }

    /** Called under the existing preparation gate or exclusive maintenance lease. */
    internal fun writeExecutorOwner(root: File, executor: LinuxExecutor) {
        require(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
        val file = executorOwnerFile(root).toPath()
        val stage = Files.createTempFile(file.parent, ".executor-format-", ".tmp")
        try {
            Files.write(stage, executor.name.toByteArray(Charsets.UTF_8))
            Files.move(stage, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(stage) }
    }

    internal fun ensureCrestStore(root: File) {
        val store = File(root, ".l2s").toPath()
        if (Files.notExists(store, NOFOLLOW_LINKS)) {
            try { Files.createDirectory(store, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))) }
            catch (_: java.nio.file.FileAlreadyExistsException) { }
        }
        require(Files.isDirectory(store, NOFOLLOW_LINKS)) { "Unsafe Crest hardlink store" }
    }

    internal fun ensureProotL2sStore(root: File): File {
        val store = File(root, ".l2s")
        val path = store.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) {
            try { Files.createDirectory(path, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))) }
            catch (_: java.nio.file.FileAlreadyExistsException) { }
        }
        require(Files.isDirectory(path, NOFOLLOW_LINKS)) { "Unsafe PRoot hardlink store" }
        return store.canonicalFile
    }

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
        val owner = executorOwner(root)
        if (Files.notExists(store, NOFOLLOW_LINKS)) {
            // Crest writes its own persistent link groups into this rootfs.
            // A store is created before the first emulated launch; a mere
            // preference change does not create it.
            return@runCatching when {
                owner == LinuxExecutor.CREST && !Files.notExists(legacy, NOFOLLOW_LINKS) -> HardlinkMetadata.CREST
                owner == LinuxExecutor.PROOT && legacyPresent -> HardlinkMetadata.PROOT
                legacyPresent -> HardlinkMetadata.LEGACY
                else -> HardlinkMetadata.CLEAR
            }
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

    /** Host-native backup and destructive maintenance still require clear metadata. */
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

    fun prepareProcFallbacks(root: File, hostProc: File, bootSeconds: Long): List<String> {
        val fallbacks = if (hostProc.path == "/proc" && bootSeconds == bootTimeSeconds)
            hostProcFallbacks else procFallbacks(hostProc, bootSeconds)
        if (fallbacks.isEmpty()) return emptyList()
        val parent = requireNotNull(root.parentFile).absoluteFile
        val cacheKey = "${parent.absolutePath}|${hostProc.path}|$bootSeconds"
        preparedProcFallbackCache[cacheKey]?.let { entries ->
            val valid = entries.size == fallbacks.size && entries.all { (dest, size) ->
                Files.isRegularFile(dest, NOFOLLOW_LINKS) && runCatching { Files.size(dest) == size }.getOrDefault(false)
            }
            if (valid) {
                return entries.map { (dest, _) -> "${dest.toAbsolutePath()}:/proc/${dest.fileName}" }
            }
        }
        return synchronized(lock) {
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
            val verified = mutableListOf<Pair<java.nio.file.Path, Long>>()
            val binds = fallbacks.map { (name, content) ->
                val destination = dir.resolve(name)
                val expectedSize = content.toByteArray().size.toLong()
                require(!Files.exists(destination, NOFOLLOW_LINKS) ||
                    Files.isRegularFile(destination, NOFOLLOW_LINKS)) { "Unsafe proc compatibility file: $name" }
                if (!Files.isRegularFile(destination, NOFOLLOW_LINKS) ||
                    Files.size(destination) != expectedSize ||
                    Files.readString(destination) != content) {
                    val temp = Files.createTempFile(dir, ".$name-", ".tmp")
                    try {
                        Files.writeString(temp, content)
                        Files.move(temp, destination, ATOMIC_MOVE, REPLACE_EXISTING)
                    } finally {
                        Files.deleteIfExists(temp)
                    }
                }
                verified.add(destination to expectedSize)
                "${destination.toAbsolutePath()}:/proc/$name"
            }
            preparedProcFallbackCache[cacheKey] = verified
            binds
        }
    }
}
