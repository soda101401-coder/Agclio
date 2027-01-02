package com.agclio.data.local

import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributes
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Linux system bindings, separate from user files and shared component projections. */
internal object LinuxSystemBindings {
    private val devices = listOf("null", "zero", "random", "urandom", "tty", "ptmx", "pts")
    private val lock = Any()
    private val preparedScratchDirs = ConcurrentHashMap<String, Boolean>()
    private val deviceBindsCache = ConcurrentHashMap<String, List<String>>()
    private data class CachedExecutorFormat(val owner: String, val modified: Long)
    private val verifiedExecutorFormatCache = ConcurrentHashMap<String, CachedExecutorFormat>()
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

    fun deviceBinds(hostDev: File): List<String> {
        val compute = {
            devices.mapNotNull { name ->
                val source = File(hostDev, name)
                if (source.exists()) "${source.absolutePath}:/dev/$name" else null
            }
        }
        return if (hostDev.absolutePath == "/dev") {
            deviceBindsCache.computeIfAbsent("/dev") { compute() }
        } else {
            compute()
        }
    }

    internal fun isVerifiedExecutorFormatCached(root: File, executor: LinuxExecutor): Boolean {
        val cached = verifiedExecutorFormatCache[root.absolutePath] ?: return false
        if (cached.owner != executor.name) return false
        val ownerFile = executorOwnerFile(root)
        val mtime = ownerFile.lastModified()
        return mtime > 0L && mtime == cached.modified
    }

    internal fun recordVerifiedExecutorFormat(root: File, executor: LinuxExecutor) {
        val mtime = executorOwnerFile(root).lastModified()
        if (mtime > 0L) {
            verifiedExecutorFormatCache[root.absolutePath] = CachedExecutorFormat(executor.name, mtime)
        }
    }

    internal fun invalidateExecutorFormatCache(root: File) {
        verifiedExecutorFormatCache.remove(root.absolutePath)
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
            "XDG_STATE_HOME" to "$home/.local/state",
            "XDG_CACHE_HOME" to "$home/.cache") + overrides
    }

    enum class HardlinkMetadata { CLEAR, AGCLIO_RT, CREST, PROOT, BURROW, LEGACY, MANAGED, UNKNOWN }

    internal fun executorOwnerFile(root: File) = File(requireNotNull(root.parentFile), "executor-format-v1")

    internal fun executorOwner(root: File): String? {
        val file = executorOwnerFile(root).toPath()
        if (Files.notExists(file, NOFOLLOW_LINKS)) return null
        require(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) in 1L..16L) {
            "Invalid Linux executor format marker"
        }
        val owner = Files.readString(file)
        require(owner == "PROOT" || LinuxExecutor.entries.any { it.name == owner }) {
            "Unknown Linux executor format marker"
        }
        return owner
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
        invalidateExecutorFormatCache(root)
    }

    internal fun ensureL2sStore(root: File) {
        val store = File(root, ".l2s")
        val path = store.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) {
            try { Files.createDirectory(path, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))) }
            catch (_: java.nio.file.FileAlreadyExistsException) { }
        }
        require(Files.isDirectory(path, NOFOLLOW_LINKS)) { "Unsafe Linux hardlink store" }
    }

    // A legacy scoped store can contain absolute host paths in its link chains.
    // The record and backing must travel together, and a relocated store must
    // not be silently treated as compatible. Neither is created on normal launch.
    internal fun hardlinkStore(root: File): File =
        File(requireNotNull(root.parentFile), "proot-hardlinks-v1")

    internal fun hardlinkRecord(root: File): String =
        "agclio-proot-l2s-v1\nroot=${root.canonicalPath}\nbacking=${File(hardlinkStore(root), "backing").canonicalPath}\n"

    internal fun hardlinkMetadata(root: File, readOwner: () -> String? = { executorOwner(root) }): HardlinkMetadata = runCatching {
        val parent = requireNotNull(root.parentFile).toPath()
        if (!Files.isDirectory(parent, NOFOLLOW_LINKS) ||
            !Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) return@runCatching HardlinkMetadata.UNKNOWN
        val legacy = File(root, ".l2s").toPath()
        val agclioStore = File(root, ".agclio-l2s").toPath()
        val store = hardlinkStore(root).toPath()
        val legacyPresent = if (Files.notExists(legacy, NOFOLLOW_LINKS)) false else {
            if (!Files.isDirectory(legacy, NOFOLLOW_LINKS)) return@runCatching HardlinkMetadata.UNKNOWN
            Files.newDirectoryStream(legacy).use { it.iterator().hasNext() }
        }
        val agclioPresent = if (Files.notExists(agclioStore, NOFOLLOW_LINKS)) false else {
            if (!Files.isDirectory(agclioStore, NOFOLLOW_LINKS)) return@runCatching HardlinkMetadata.UNKNOWN
            Files.newDirectoryStream(agclioStore).use { it.iterator().hasNext() }
        }
        val owner = readOwner()
        if (Files.notExists(store, NOFOLLOW_LINKS)) {
            // Executors write their own persistent link groups into this rootfs.
            // A store is created before the first emulated launch; a mere
            // preference change does not create it.
            return@runCatching when {
                legacyPresent && agclioPresent -> HardlinkMetadata.UNKNOWN
                agclioPresent -> HardlinkMetadata.AGCLIO_RT
                owner == LinuxExecutor.CREST.name && legacyPresent -> HardlinkMetadata.CREST
                owner == "PROOT" && legacyPresent -> HardlinkMetadata.PROOT
                owner == LinuxExecutor.BURROW.name && legacyPresent -> HardlinkMetadata.BURROW
                legacyPresent -> HardlinkMetadata.LEGACY
                else -> HardlinkMetadata.CLEAR
            }
        }
        if (!Files.isDirectory(store, NOFOLLOW_LINKS)) return@runCatching HardlinkMetadata.UNKNOWN
        val record = store.resolve("format")
        val backing = store.resolve("backing")
        if (legacyPresent || agclioPresent || !Files.isRegularFile(record, NOFOLLOW_LINKS) ||
            !Files.isDirectory(backing, NOFOLLOW_LINKS) || Files.size(record) !in 1..16384 ||
            Files.readString(record) != hardlinkRecord(root)) return@runCatching HardlinkMetadata.UNKNOWN
        // Even an empty, registered store is executor-owned. A crash or stale
        // member can leave references not visible in the backing directory.
        HardlinkMetadata.MANAGED
    }.getOrDefault(HardlinkMetadata.UNKNOWN)

    /** Host-native backup still requires clear metadata. */
    internal fun hasHardlinkMetadata(root: File): Boolean =
        hardlinkMetadata(root) != HardlinkMetadata.CLEAR

    internal fun deleteEmptyL2sStore(root: File) {
        for (name in listOf(".l2s", ".agclio-l2s")) {
            val dir = File(root, name).toPath()
            if (Files.isDirectory(dir, NOFOLLOW_LINKS)) {
                val empty = Files.newDirectoryStream(dir).use { !it.iterator().hasNext() }
                if (empty) Files.deleteIfExists(dir)
            }
        }
    }

    /** Rootfs-local backing store shared by every packaged link2symlink executor. */
    internal fun l2sStore(root: File): File = File(root, ".l2s")

    /** Executor links found in persistent data and the ones whose backing is gone. */
    internal data class PersistentLinkResidue(val links: Int, val dangling: List<String>) {
        val repairable: Int get() = links - dangling.size
        val damaged: Boolean get() = dangling.isNotEmpty()
    }

    /** [materialized] links became real files; [dangling] lost their backing. */
    internal data class PersistentLinkResult(val materialized: Int, val dangling: List<String>)

    private class PersistentLinks {
        val byBacking = LinkedHashMap<Path, MutableList<Path>>()
        val dangling = mutableListOf<String>()
        val total: Int get() = byBacking.values.sumOf { it.size } + dangling.size
    }

    /** Persistent bind sources outlive the rootfs, so a link into the rootfs
     *  store there loses its content whenever the rootfs is replaced. Nested
     *  directories are dropped so that one file is never visited twice. */
    private fun persistentRoots(dirs: Collection<File>): List<Path> {
        val canonical = dirs.mapNotNull { dir ->
            runCatching { dir.canonicalFile.toPath() }.getOrNull()
        }.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }.distinct()
        return canonical.filter { candidate ->
            canonical.none { other -> other != candidate && candidate.startsWith(other) }
        }
    }

    /** The store entry an executor link in persistent data points at. Backing
     *  entries always carry the ".l2s." prefix, so an unrelated guest symlink
     *  that merely lands in the store is never claimed as executor output. */
    private fun storeTarget(canonicalRoot: Path, store: Path, link: Path, raw: Path): Path? {
        val target = if (raw.isAbsolute) {
            val text = raw.toString()
            // Guest-absolute links name the store through the guest root.
            if (text.startsWith("/.l2s/")) canonicalRoot.resolve(text.removePrefix("/")).normalize()
            else raw.normalize()
        } else {
            (link.parent ?: return null).resolve(raw).normalize()
        }
        return target.takeIf {
            it != store && it.startsWith(store) && it.fileName.toString().startsWith(".l2s.")
        }
    }

    /** Follow an executor chain to its backing file, or null when it is broken. */
    private fun backingFile(canonicalRoot: Path, store: Path, start: Path): Path? {
        var current = start
        repeat(8) {
            if (!current.startsWith(store) || current == store) return null
            if (Files.isSymbolicLink(current)) {
                val next = resolveL2sTarget(canonicalRoot, store, current, Files.readSymbolicLink(current))
                    ?: return null
                if (next == current) return null
                current = next
                return@repeat
            }
            val real = runCatching { current.toRealPath() }.getOrNull()
            return if (Files.isRegularFile(current, NOFOLLOW_LINKS) && real != null &&
                real.startsWith(store)) current else null
        }
        return null
    }

    private fun describe(root: Path, file: Path): String =
        runCatching { if (file.startsWith(root)) root.relativize(file).toString() else file.toString() }
            .getOrDefault(file.toString())

    /** [access] is only supplied on the maintenance path, where directory
     *  modes may be widened and restored; a status scan passes null and never
     *  touches the tree. [deadlineNanos] bounds a status scan so it cannot
     *  stall on a large workspace. */
    private fun collectPersistentLinks(canonicalRoot: Path, dirs: Collection<File>,
        access: MigrationDirectoryAccess?, deadlineNanos: Long? = null): PersistentLinks {
        val store = canonicalRoot.resolve(".l2s")
        val links = PersistentLinks()
        fun expired() = deadlineNanos != null && System.nanoTime() > deadlineNanos
        for (dir in persistentRoots(dirs)) {
            Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(current: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (expired()) return FileVisitResult.TERMINATE
                    if (current == store) return FileVisitResult.SKIP_SUBTREE
                    // Guest-owned modes can survive in a shared directory.
                    if (access != null && !Files.isExecutable(current)) access.grant(current, 320)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (expired()) return FileVisitResult.TERMINATE
                    if (!attrs.isSymbolicLink) return FileVisitResult.CONTINUE
                    val target = storeTarget(canonicalRoot, store, file, Files.readSymbolicLink(file))
                        ?: return FileVisitResult.CONTINUE
                    val backing = backingFile(canonicalRoot, store, target)
                    if (backing == null) links.dangling += describe(canonicalRoot, file)
                    else links.byBacking.getOrPut(backing) { mutableListOf() }.add(file)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    if (access != null && exc is AccessDeniedException &&
                        Files.isDirectory(file, NOFOLLOW_LINKS) && access.grant(file, 320)) {
                        Files.walkFileTree(file, this)
                        return FileVisitResult.CONTINUE
                    }
                    // An unreadable subtree only hides a status hint; conversion
                    // must not delete the store on an incomplete traversal.
                    if (access == null) return FileVisitResult.CONTINUE
                    throw IOException("Cannot inspect persistent path: ${describe(canonicalRoot, file)}", exc)
                }
            })
        }
        return links
    }

    /**
     * Report executor link2symlink residue in persistent bind directories.
     * Read-only and best effort: no directory modes change, unreadable
     * subtrees are skipped, and [budgetMillis] bounds the walk.
     */
    internal fun scanPersistentLinks(root: File, dirs: Collection<File>,
        budgetMillis: Long? = null): PersistentLinkResidue {
        val canonicalRoot = root.canonicalFile.toPath()
        val deadlineNanos = budgetMillis?.let { System.nanoTime() + it * 1_000_000L }
        val links = collectPersistentLinks(canonicalRoot, dirs, null, deadlineNanos)
        return PersistentLinkResidue(links.total, links.dangling.toList())
    }

    /**
     * Replace executor links in persistent bind directories with real files
     * before the rootfs store can be replaced. The store itself is kept: a
     * running executor may still resolve other members during its lifetime.
     * Members whose backing is already gone cannot be recovered and are left
     * untouched for inspection and backup recovery.
     */
    internal fun dematerializePersistentLinks(root: File, dirs: Collection<File>): PersistentLinkResult {
        val canonicalRoot = root.canonicalFile.toPath()
        return MigrationDirectoryAccess().use { access ->
            val links = collectPersistentLinks(canonicalRoot, dirs, access)
            PersistentLinkResult(materializeBackings(links.byBacking, access), links.dangling.toList())
        }
    }

    /**
     * Safely converts executor-simulated `.l2s` hardlink symlinks back into standard files
     * so the rootfs becomes format-neutral ([HardlinkMetadata.CLEAR]) and can switch between
     * PRoot and Crest without data loss. Must be called under the exclusive maintenance lease.
     *
     * Crash-safe & idempotent: `.l2s` is removed only after every symlink pointing into it
     * has been atomically replaced on disk.
     */
    internal fun dematerializeHardlinkMetadata(root: File): Int =
        MigrationDirectoryAccess().use { access -> dematerializeHardlinkMetadata(root, access) }

    /** Guest permissions can deny traversal to the Android UID, including
     * PRoot's /dev/pts bind placeholder. Under exclusive maintenance only,
     * temporarily grant owner access and restore every original mode in
     * reverse order, including on an unsuccessful conversion. */
    private class MigrationDirectoryAccess : java.io.Closeable {
        private val original = LinkedHashMap<Path, Int>()

        fun grant(dir: Path, bits: Int): Boolean {
            require(Files.isDirectory(dir, NOFOLLOW_LINKS)) { "Unsafe migration directory: " + dir }
            val mode = (Files.getAttribute(dir, "unix:mode", NOFOLLOW_LINKS) as Int) and 4095
            val updated = mode or bits
            if (updated == mode) return false
            original.putIfAbsent(dir, mode)
            // chmod by pathname is required for mode-000 directories; opening
            // them for a no-follow fchmod could itself fail with EACCES.
            Files.setAttribute(dir, "unix:mode", updated)
            return true
        }

        override fun close() {
            var failure: Exception? = null
            for ((dir, mode) in original.entries.toList().asReversed()) {
                try {
                    if (!Files.notExists(dir, NOFOLLOW_LINKS)) {
                        require(Files.isDirectory(dir, NOFOLLOW_LINKS))
                        Files.setAttribute(dir, "unix:mode", mode)
                    }
                } catch (error: Exception) {
                    val previous = failure
                    if (previous == null) failure = error else previous.addSuppressed(error)
                }
            }
            failure?.let { throw it }
        }
    }

    private fun dematerializeHardlinkMetadata(root: File, access: MigrationDirectoryAccess): Int {
        val metadata = hardlinkMetadata(root)
        require(metadata in setOf(
            HardlinkMetadata.CLEAR,
            HardlinkMetadata.CREST,
            HardlinkMetadata.PROOT,
            HardlinkMetadata.BURROW,
            HardlinkMetadata.LEGACY,
        )) { "Unsupported hardlink format for migration: $metadata" }
        if (metadata == HardlinkMetadata.CLEAR) {
            deleteEmptyL2sStore(root)
            return 0
        }

        val canonicalRoot = root.canonicalFile.toPath()
        val l2sDir = canonicalRoot.resolve(".l2s")
        require(Files.isDirectory(l2sDir, NOFOLLOW_LINKS)) { "Missing .l2s directory during migration" }

        val linksByTarget = LinkedHashMap<Path, MutableList<Path>>()
        Files.walkFileTree(canonicalRoot, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir == l2sDir) return FileVisitResult.SKIP_SUBTREE
                // Reading a directory does not imply permission to inspect its children.
                if (!Files.isExecutable(dir)) access.grant(dir, 320) // owner r+x (0500)
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isSymbolicLink) return FileVisitResult.CONTINUE
                val rawTarget = Files.readSymbolicLink(file)
                val resolved = resolveL2sTarget(canonicalRoot, l2sDir, file, rawTarget) ?: return FileVisitResult.CONTINUE
                linksByTarget.getOrPut(resolved) { mutableListOf() }.add(file)
                return FileVisitResult.CONTINUE
            }

            // walkFileTree opens a directory before preVisitDirectory. Retry
            // inaccessible guest-owned directories without following symlinks.
            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                if (exc is AccessDeniedException && Files.isDirectory(file, NOFOLLOW_LINKS) &&
                    access.grant(file, 320)) {
                    Files.walkFileTree(file, this)
                    return FileVisitResult.CONTINUE
                }
                // Incomplete traversal cannot prove the backing store is disposable.
                throw IOException("Cannot inspect guest path during executor conversion: " +
                    canonicalRoot.relativize(file), exc)
            }
        })

        // PRoot link2symlink uses guest link -> intermediate symlink -> regular
        // backing file with a link-count suffix. Older/direct links remain valid.
        // Validate the complete chain before replacing any guest link.
        val linksByBacking = LinkedHashMap<Path, MutableList<Path>>()
        for ((target, links) in linksByTarget) {
            val backing = if (Files.isSymbolicLink(target)) {
                require(target.parent == l2sDir) {
                    "Invalid hardlink intermediate: ${target.fileName}"
                }
                val resolved = resolveL2sTarget(canonicalRoot, l2sDir, target, Files.readSymbolicLink(target))
                require(resolved != null && resolved.parent == l2sDir) {
                    "Hardlink intermediate points outside backing store: ${target.fileName}"
                }
                resolved
            } else target
            require(Files.isRegularFile(backing, NOFOLLOW_LINKS) &&
                backing.toRealPath().startsWith(l2sDir)) {
                "Missing or invalid hardlink backing: ${backing.fileName} (via ${target.fileName})"
            }
            linksByBacking.getOrPut(backing) { mutableListOf() }.addAll(links)
        }
        val materialized = materializeBackings(linksByBacking, access)

        // Remove .l2s only after every symlink has been atomically replaced.
        Files.walkFileTree(l2sDir, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })

        require(hardlinkMetadata(root) == HardlinkMetadata.CLEAR) {
            "Hardlink metadata was not cleared after migration"
        }
        return materialized
    }

    /** Replace validated executor links with real files, sharing one copy when
     *  the platform allows hardlinks. Called under the migration lease only. */
    private fun materializeBackings(linksByBacking: Map<Path, MutableList<Path>>,
        access: MigrationDirectoryAccess): Int {
        var materialized = 0
        for ((backing, links) in linksByBacking) {
            val posixAttrs = runCatching {
                Files.readAttributes(backing, PosixFileAttributes::class.java, NOFOLLOW_LINKS)
            }.getOrNull()
            var primaryTarget: Path? = null
            for (link in links) {
                val parentDir = checkNotNull(link.parent)
                if (!Files.isWritable(parentDir)) access.grant(parentDir, 448) // owner rwx (0700)
                var linked = false
                if (primaryTarget != null) {
                    val tempLink = parentDir.resolve(".agclio-l2s-${UUID.randomUUID()}.tmp")
                    try {
                        Files.createLink(tempLink, primaryTarget)
                        Files.move(tempLink, link, ATOMIC_MOVE, REPLACE_EXISTING)
                        linked = true
                    } catch (_: Exception) {
                        runCatching { Files.deleteIfExists(tempLink) }
                    }
                }
                if (!linked) {
                    val tempFile = Files.createTempFile(parentDir, ".agclio-l2s-", ".tmp")
                    try {
                        Files.copy(backing, tempFile, REPLACE_EXISTING)
                        if (posixAttrs != null) {
                            runCatching { Files.setPosixFilePermissions(tempFile, posixAttrs.permissions()) }
                            runCatching { Files.setLastModifiedTime(tempFile, posixAttrs.lastModifiedTime()) }
                        }
                        Files.move(tempFile, link, ATOMIC_MOVE, REPLACE_EXISTING)
                    } finally {
                        runCatching { Files.deleteIfExists(tempFile) }
                    }
                    if (primaryTarget == null) primaryTarget = link
                }
                materialized++
            }
        }
        return materialized
    }

    private fun resolveL2sTarget(canonicalRoot: Path, l2sDir: Path, linkPath: Path, rawTarget: Path): Path? {
        val candidate = if (rawTarget.isAbsolute) {
            val rawStr = rawTarget.toString()
            if (rawStr.startsWith("/.l2s/")) {
                canonicalRoot.resolve(rawStr.removePrefix("/")).normalize()
            } else {
                rawTarget.normalize()
            }
        } else {
            (linkPath.parent ?: canonicalRoot).resolve(rawTarget).normalize()
        }
        return candidate.takeIf { it.startsWith(l2sDir) && it != l2sDir }
    }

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
