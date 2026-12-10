package ai.antigem.data.local

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Unified persistent storage root for Agent native data, decoupled from Linux rootfs,
 * executor choice (PRoot/Crest), CLI installs, and temporary caches.
 *
 * Host layout (Android private filesDir — survives cache clear, distro reinstall, executor switch):
 * - `<filesDir>/agent-data/profiles/<profile>/codex`       -> `CODEX_HOME`
 * - `<filesDir>/agent-data/profiles/<profile>/claude`      -> `CLAUDE_CONFIG_DIR`
 * - `<filesDir>/agent-data/profiles/<profile>/dsh`         -> `DSH_HOME`
 * - `<filesDir>/agent-data/profiles/<profile>/paseo`       -> `PASEO_HOME`
 * - `<filesDir>/agent-data/profiles/<profile>/agy-home/.gemini` -> bind-mounted to `/root/.gemini` in Linux
 * - `<filesDir>/agent-data/profiles/<profile>/xdg/{config,data,state}` -> `XDG_{CONFIG,DATA,STATE}_HOME`
 *
 * Reclaimable CLI cache layout (Android cacheDir — safe to clear and rebuild):
 * - `<cacheDir>/agent-xdg-cache` -> `XDG_CACHE_HOME` & `NODE_COMPILE_CACHE`
 *
 * Independent Linux guests always mount these at canonical fixed paths (`/opt/agclio/agent-data`
 * and `/opt/agclio/agent-cache`) so absolute paths recorded by upstream CLIs (e.g. Codex SQLite
 * rollout paths) remain valid across distros and PRoot/Crest switches.
 */
object AgentPersistentStorage {
    private const val TAG = "AgentPersistentStorage"
    const val HOST_DIR_NAME = "agent-data"
    const val HOST_CACHE_DIR_NAME = "agent-xdg-cache"
    const val GUEST_AGENT_DATA = "/opt/agclio/agent-data"
    const val GUEST_AGENT_CACHE = "/opt/agclio/agent-cache"
    const val DEFAULT_PROFILE = "default"
    private const val OPENCODE_CONFIG_SUBDIR = "opencode-agclio"
    private const val DSH_NODE_CACHE_SUBDIR = "dsh-node-compile-cache"
    private val PROFILE_PATTERN = Regex("[a-z0-9][a-z0-9_-]{0,47}")

    enum class AgentScope(val dirName: String) {
        CODEX("codex"),
        CLAUDE("claude"),
        DSH("dsh"),
        PASEO("paseo"),
        AGY("agy-home"),
        OPENCODE("xdg"),
    }

    data class MigrationReceipt(
        val sourcePath: String,
        val targetPath: String,
        val copiedFiles: Int,
        val skippedFiles: Int,
        val totalBytes: Long,
        val verified: Boolean,
        val sourcePreserved: Boolean,
        val migratedAt: Long,
    )

    private val migrationLock = Any()
    private val completedMigrations = ConcurrentHashMap<String, Boolean>()

    fun normalizeProfile(profile: String?): String {
        val candidate = profile?.trim()?.lowercase().orEmpty()
        if (candidate.isEmpty()) return DEFAULT_PROFILE
        require(PROFILE_PATTERN.matches(candidate)) { "Invalid agent storage profile: $profile" }
        return candidate
    }

    /** Root directory of decoupled persistent Agent data under Android `filesDir`. */
    fun hostRoot(context: Context): File =
        ensurePrivateDir(File(context.applicationContext.filesDir, HOST_DIR_NAME))

    /** Root directory of rebuildable Agent XDG cache under Android `cacheDir`. */
    fun hostCacheRoot(context: Context): File =
        ensurePrivateDir(File(context.applicationContext.cacheDir, HOST_CACHE_DIR_NAME))

    fun hostProfileRoot(context: Context, profile: String = DEFAULT_PROFILE): File =
        ensurePrivateDir(File(ensurePrivateDir(File(hostRoot(context), "profiles")), normalizeProfile(profile)))

    fun hostAgentDir(context: Context, scope: AgentScope, profile: String = DEFAULT_PROFILE): File =
        ensurePrivateDir(File(hostProfileRoot(context, profile), scope.dirName))

    fun hostAgyHome(context: Context, profile: String = DEFAULT_PROFILE): File {
        val home = hostAgentDir(context, AgentScope.AGY, profile)
        ensurePrivateDir(File(home, ".gemini"))
        return home
    }

    fun hostAgyGeminiDir(context: Context, profile: String = DEFAULT_PROFILE): File =
        ensurePrivateDir(File(hostAgyHome(context, profile), ".gemini"))

    fun hostXdgConfigDir(context: Context, profile: String = DEFAULT_PROFILE): File =
        ensurePrivateDir(File(hostAgentDir(context, AgentScope.OPENCODE, profile), "config"))

    fun hostXdgDataDir(context: Context, profile: String = DEFAULT_PROFILE): File =
        ensurePrivateDir(File(hostAgentDir(context, AgentScope.OPENCODE, profile), "data"))

    fun hostXdgStateDir(context: Context, profile: String = DEFAULT_PROFILE): File =
        ensurePrivateDir(File(hostAgentDir(context, AgentScope.OPENCODE, profile), "state"))

    fun hostOpenCodeConfigDir(context: Context, profile: String = DEFAULT_PROFILE): File =
        ensurePrivateDir(File(hostXdgConfigDir(context, profile), OPENCODE_CONFIG_SUBDIR))

    fun hostDshNodeCompileCacheDir(context: Context): File =
        ensurePrivateDir(File(hostCacheRoot(context), DSH_NODE_CACHE_SUBDIR))

    fun guestProfileRoot(context: Context, runtime: RuntimeEnvironment, profile: String = DEFAULT_PROFILE): String {
        val norm = normalizeProfile(profile)
        return when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> "$GUEST_AGENT_DATA/profiles/$norm"
            else -> hostProfileRoot(context, norm).absolutePath
        }
    }

    fun guestAgentDir(
        context: Context,
        runtime: RuntimeEnvironment,
        scope: AgentScope,
        profile: String = DEFAULT_PROFILE,
    ): String = when (runtime) {
        is RuntimeEnvironment.IndependentLinux -> "${guestProfileRoot(context, runtime, profile)}/${scope.dirName}"
        else -> hostAgentDir(context, scope, profile).absolutePath
    }

    fun guestXdgConfigDir(context: Context, runtime: RuntimeEnvironment, profile: String = DEFAULT_PROFILE): String =
        when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> "${guestAgentDir(context, runtime, AgentScope.OPENCODE, profile)}/config"
            else -> hostXdgConfigDir(context, profile).absolutePath
        }

    fun guestXdgDataDir(context: Context, runtime: RuntimeEnvironment, profile: String = DEFAULT_PROFILE): String =
        when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> "${guestAgentDir(context, runtime, AgentScope.OPENCODE, profile)}/data"
            else -> hostXdgDataDir(context, profile).absolutePath
        }

    fun guestXdgStateDir(context: Context, runtime: RuntimeEnvironment, profile: String = DEFAULT_PROFILE): String =
        when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> "${guestAgentDir(context, runtime, AgentScope.OPENCODE, profile)}/state"
            else -> hostXdgStateDir(context, profile).absolutePath
        }

    fun guestXdgCacheDir(context: Context, runtime: RuntimeEnvironment): String =
        when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> GUEST_AGENT_CACHE
            else -> hostCacheRoot(context).absolutePath
        }

    fun guestOpenCodeConfigFile(
        context: Context,
        runtime: RuntimeEnvironment,
        profile: String = DEFAULT_PROFILE,
    ): String {
        hostOpenCodeConfigDir(context, profile)
        return "${guestXdgConfigDir(context, runtime, profile)}/$OPENCODE_CONFIG_SUBDIR/opencode.json"
    }

    fun guestDshNodeCompileCacheDir(context: Context, runtime: RuntimeEnvironment): String {
        hostDshNodeCompileCacheDir(context)
        return "${guestXdgCacheDir(context, runtime)}/$DSH_NODE_CACHE_SUBDIR"
    }

    /** Standard XDG Base Directory environment variables for the target runtime. */
    fun guestXdgEnvironment(
        context: Context,
        runtime: RuntimeEnvironment,
        profile: String = DEFAULT_PROFILE,
    ): Map<String, String> = mapOf(
        "XDG_CONFIG_HOME" to guestXdgConfigDir(context, runtime, profile),
        "XDG_DATA_HOME" to guestXdgDataDir(context, runtime, profile),
        "XDG_STATE_HOME" to guestXdgStateDir(context, runtime, profile),
        "XDG_CACHE_HOME" to guestXdgCacheDir(context, runtime),
    )

    /** Full native persistent environment variables injected into Linux/Termux processes. */
    fun guestAgentEnvironment(
        context: Context,
        runtime: RuntimeEnvironment,
        profile: String = DEFAULT_PROFILE,
    ): Map<String, String> = guestXdgEnvironment(context, runtime, profile) + mapOf(
        "CODEX_HOME" to guestAgentDir(context, runtime, AgentScope.CODEX, profile),
        "CLAUDE_CONFIG_DIR" to guestAgentDir(context, runtime, AgentScope.CLAUDE, profile),
        "DSH_HOME" to guestAgentDir(context, runtime, AgentScope.DSH, profile),
        "PASEO_HOME" to guestAgentDir(context, runtime, AgentScope.PASEO, profile),
    )

    /**
     * Prepare persistent directories and perform idempotent non-destructive migration from a Linux
     * distro's legacy `/root` before bind-mounting `/opt/agclio/agent-data`, `/opt/agclio/agent-cache`,
     * and `/root/.gemini`.
     */
    fun prepareForLinuxLaunch(
        context: Context,
        distro: LinuxTerminalRuntime,
        profile: String = DEFAULT_PROFILE,
    ): Pair<File, File> {
        val dataRoot = hostRoot(context)
        val cacheRoot = hostCacheRoot(context)
        val norm = normalizeProfile(profile)
        // Ensure all profile subdirectories exist before mounting.
        AgentScope.entries.forEach { hostAgentDir(context, it, norm) }
        hostAgyGeminiDir(context, norm)
        hostXdgConfigDir(context, norm)
        hostXdgDataDir(context, norm)
        hostXdgStateDir(context, norm)
        hostOpenCodeConfigDir(context, norm)

        val rootfs = LinuxEnvironmentManager.rootfs(context, distro)
        val legacyHome = File(rootfs, "root")
        if (legacyHome.isDirectory) {
            migrateLegacyHome(context, legacyHome, "linux:${distro.container}", norm)
        }
        val legacyPaseo = File(rootfs, "opt/agclio/services/paseo-${distro.container}/state")
        if (legacyPaseo.isDirectory) {
            migrateDirectoryNonDestructive(
                context = context,
                sourceDir = legacyPaseo,
                targetDir = hostAgentDir(context, AgentScope.PASEO, norm),
                sourceKey = "linux:${distro.container}:paseo-service:$norm",
            )
        }
        return dataRoot to cacheRoot
    }

    /** Idempotent non-destructive migration for Termux or Linux runtime on demand. */
    fun ensureMigrated(
        context: Context,
        runtime: RuntimeEnvironment,
        scope: AgentScope? = null,
        profile: String = DEFAULT_PROFILE,
    ) {
        val norm = normalizeProfile(profile)
        val legacyHome = when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> File(LinuxEnvironmentManager.rootfs(context, runtime.distro), "root")
            is RuntimeEnvironment.Termux -> File(runtime.homePath)
            else -> return
        }
        if (!legacyHome.isDirectory) return
        val runtimeKey = when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> "linux:${runtime.distro.container}"
            is RuntimeEnvironment.Termux -> "termux"
            else -> runtime.id
        }
        if (scope == null) {
            migrateLegacyHome(context, legacyHome, runtimeKey, norm)
        } else {
            migrateScopeFromHome(context, legacyHome, runtimeKey, scope, norm)
        }
    }

    private fun migrateLegacyHome(context: Context, legacyHome: File, runtimeKey: String, profile: String) {
        AgentScope.entries.forEach { scope ->
            migrateScopeFromHome(context, legacyHome, runtimeKey, scope, profile)
        }
    }

    private fun migrateScopeFromHome(
        context: Context,
        legacyHome: File,
        runtimeKey: String,
        scope: AgentScope,
        profile: String,
    ) {
        when (scope) {
            AgentScope.CODEX -> migrateDirectoryNonDestructive(
                context, File(legacyHome, ".codex"), hostAgentDir(context, AgentScope.CODEX, profile),
                "$runtimeKey:codex:$profile",
            )
            AgentScope.CLAUDE -> migrateDirectoryNonDestructive(
                context, File(legacyHome, ".claude"), hostAgentDir(context, AgentScope.CLAUDE, profile),
                "$runtimeKey:claude:$profile",
            )
            AgentScope.DSH -> migrateDirectoryNonDestructive(
                context, File(legacyHome, ".dsh"), hostAgentDir(context, AgentScope.DSH, profile),
                "$runtimeKey:dsh:$profile",
            )
            AgentScope.AGY -> migrateDirectoryNonDestructive(
                context, File(legacyHome, ".gemini"), hostAgyGeminiDir(context, profile),
                "$runtimeKey:agy:$profile",
            )
            AgentScope.PASEO -> {
                val legacyPaseo = File(legacyHome, ".paseo")
                if (legacyPaseo.isDirectory) {
                    migrateDirectoryNonDestructive(
                        context, legacyPaseo, hostAgentDir(context, AgentScope.PASEO, profile),
                        "$runtimeKey:paseo-home:$profile",
                    )
                }
            }
            AgentScope.OPENCODE -> {
                migrateDirectoryNonDestructive(
                    context, File(legacyHome, ".config/opencode"),
                    ensurePrivateDir(File(hostXdgConfigDir(context, profile), "opencode")),
                    "$runtimeKey:opencode-config:$profile",
                )
                migrateDirectoryNonDestructive(
                    context, File(legacyHome, ".local/share/opencode"),
                    ensurePrivateDir(File(hostXdgDataDir(context, profile), "opencode")),
                    "$runtimeKey:opencode-data:$profile",
                )
                migrateDirectoryNonDestructive(
                    context, File(legacyHome, ".local/state/opencode"),
                    ensurePrivateDir(File(hostXdgStateDir(context, profile), "opencode")),
                    "$runtimeKey:opencode-state:$profile",
                )
                migrateDirectoryNonDestructive(
                    context, File(legacyHome, ".antigem_bridge/opencode"),
                    hostOpenCodeConfigDir(context, profile),
                    "$runtimeKey:opencode-bridge:$profile",
                )
            }
        }
    }

    /**
     * Lossless, non-destructive directory migration:
     * 1. Never deletes or modifies any source file.
     * 2. Never overwrites any already-existing target file (preserving newer persistent data).
     * 3. Copies each file atomically via temp file + rename and verifies byte length + SHA-256.
     * 4. Writes a verified receipt only after every copied file passes checksum verification.
     */
    fun migrateDirectoryNonDestructive(
        context: Context,
        sourceDir: File,
        targetDir: File,
        sourceKey: String,
    ): MigrationReceipt? {
        if (completedMigrations.containsKey(sourceKey)) return null
        if (!sourceDir.isDirectory || Files.isSymbolicLink(sourceDir.toPath())) return null
        val sourceCanonical = runCatching { sourceDir.canonicalFile }.getOrNull() ?: return null
        val targetCanonical = runCatching { ensurePrivateDir(targetDir).canonicalFile }.getOrNull() ?: return null
        if (sourceCanonical == targetCanonical) {
            completedMigrations[sourceKey] = true
            return null
        }

        val receiptFile = migrationReceiptFile(context, sourceKey)
        if (isReceiptVerified(receiptFile)) {
            completedMigrations[sourceKey] = true
            return null
        }

        return synchronized(migrationLock) {
            if (completedMigrations.containsKey(sourceKey) || isReceiptVerified(receiptFile)) {
                completedMigrations[sourceKey] = true
                return@synchronized null
            }
            val lockFile = File(ensurePrivateDir(File(hostRoot(context), "locks")), "migration-${sha256Hex(sourceKey).take(16)}.lock")
            val receipt = migrateTreeNonDestructive(
                sourceDir = sourceCanonical,
                targetDir = targetCanonical,
                receiptFile = receiptFile,
                lockFile = lockFile,
                onFailure = { failure ->
                    runCatching {
                        Log.w(TAG, "Non-destructive migration failed for $sourceKey (original data preserved): ${failure.message}")
                    }
                },
            )
            if (receipt?.verified == true) {
                completedMigrations[sourceKey] = true
            }
            receipt
        }
    }

    /** Advisory cross-process file lock for coordinating concurrent writes to persistent Agent data. */
    fun <T> withAgentLock(
        context: Context,
        scope: AgentScope,
        profile: String = DEFAULT_PROFILE,
        action: () -> T,
    ): T = withFileLock(context, "${scope.dirName}-${normalizeProfile(profile)}", action)

    private fun <T> withFileLock(context: Context, lockName: String, action: () -> T): T {
        val locksDir = ensurePrivateDir(File(hostRoot(context), "locks"))
        val lockFile = File(locksDir, "$lockName.lock")
        RandomAccessFile(lockFile, "rw").use { raf ->
            val channel: FileChannel = raf.channel
            var lock: FileLock? = null
            try {
                lock = channel.lock()
                return action()
            } finally {
                runCatching { lock?.release() }
            }
        }
    }

    private fun migrationReceiptFile(context: Context, sourceKey: String): File {
        val dir = ensurePrivateDir(File(hostRoot(context), "migrations"))
        return File(dir, "${sha256Hex(sourceKey).take(32)}.json")
    }

    internal fun migrateTreeNonDestructive(
        sourceDir: File,
        targetDir: File,
        receiptFile: File,
        lockFile: File,
        onFailure: ((Exception) -> Unit)? = null,
    ): MigrationReceipt? {
        if (!sourceDir.isDirectory || Files.isSymbolicLink(sourceDir.toPath())) return null
        val sourceCanonical = runCatching { sourceDir.canonicalFile }.getOrNull() ?: return null
        val targetCanonical = runCatching { ensurePrivateDir(targetDir).canonicalFile }.getOrNull() ?: return null
        if (sourceCanonical == targetCanonical) return null

        return withLockFile(lockFile) {
            if (isReceiptVerified(receiptFile)) return@withLockFile null
            val sourceRoot = sourceCanonical.toPath()
            val targetRoot = targetCanonical.toPath()
            var copied = 0
            var skipped = 0
            var totalBytes = 0L
            val copiedPairs = mutableListOf<Pair<Path, Path>>()

            try {
                Files.walkFileTree(sourceRoot, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                        val rel = sourceRoot.relativize(dir)
                        val dest = if (rel.toString().isEmpty()) targetRoot else targetRoot.resolve(rel)
                        if (Files.notExists(dest, NOFOLLOW_LINKS)) {
                            Files.createDirectories(dest)
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                        val rel = sourceRoot.relativize(file)
                        val dest = targetRoot.resolve(rel)
                        if (Files.exists(dest, NOFOLLOW_LINKS)) {
                            skipped++
                            return FileVisitResult.CONTINUE
                        }
                        dest.parent?.let { if (Files.notExists(it, NOFOLLOW_LINKS)) Files.createDirectories(it) }
                        val temp = Files.createTempFile(dest.parent, ".agclio-mig-", ".tmp")
                        try {
                            val srcDigest = copyWithSha256(file, temp)
                            val destDigest = fileSha256(temp)
                            if (srcDigest != destDigest || Files.size(temp) != Files.size(file)) {
                                throw IOException("Migration checksum mismatch for $rel")
                            }
                            Files.move(temp, dest, ATOMIC_MOVE, REPLACE_EXISTING)
                            runCatching { Files.setLastModifiedTime(dest, attrs.lastModifiedTime()) }
                            copied++
                            totalBytes += Files.size(dest)
                            copiedPairs.add(file to dest)
                        } finally {
                            runCatching { Files.deleteIfExists(temp) }
                        }
                        return FileVisitResult.CONTINUE
                    }
                })

                val allVerified = copiedPairs.all { (src, dst) ->
                    Files.isRegularFile(dst, NOFOLLOW_LINKS) &&
                        Files.size(dst) == Files.size(src) &&
                        fileSha256(dst) == fileSha256(src)
                }
                val receipt = MigrationReceipt(
                    sourcePath = sourceCanonical.absolutePath,
                    targetPath = targetCanonical.absolutePath,
                    copiedFiles = copied,
                    skippedFiles = skipped,
                    totalBytes = totalBytes,
                    verified = allVerified,
                    sourcePreserved = true,
                    migratedAt = System.currentTimeMillis(),
                )
                writeReceiptAtomically(receiptFile, receipt)
                receipt
            } catch (failure: Exception) {
                onFailure?.invoke(failure)
                val failedReceipt = MigrationReceipt(
                    sourcePath = sourceCanonical.absolutePath,
                    targetPath = targetCanonical.absolutePath,
                    copiedFiles = copied,
                    skippedFiles = skipped,
                    totalBytes = totalBytes,
                    verified = false,
                    sourcePreserved = true,
                    migratedAt = System.currentTimeMillis(),
                )
                runCatching { writeReceiptAtomically(receiptFile, failedReceipt) }
                failedReceipt
            }
        }
    }

    private fun <T> withLockFile(lockFile: File, action: () -> T): T {
        lockFile.parentFile?.let(::ensurePrivateDir)
        RandomAccessFile(lockFile, "rw").use { raf ->
            val channel: FileChannel = raf.channel
            var lock: FileLock? = null
            try {
                lock = channel.lock()
                return action()
            } finally {
                runCatching { lock?.release() }
            }
        }
    }

    internal fun isReceiptVerified(receiptFile: File): Boolean = runCatching {
        if (!receiptFile.isFile) return false
        Regex("\"verified\"\s*:\s*true").containsMatchIn(receiptFile.readText(Charsets.UTF_8))
    }.getOrDefault(false)

    private fun jsonEscape(value: String): String = buildString(value.length + 2) {
        append('"')
        value.forEach { ch ->
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }

    private fun writeReceiptAtomically(receiptFile: File, receipt: MigrationReceipt) {
        val parent = receiptFile.parentFile ?: return
        ensurePrivateDir(parent)
        val payload = buildString {
            append("{\n")
            append("  \"source_path\": ").append(jsonEscape(receipt.sourcePath)).append(",\n")
            append("  \"target_path\": ").append(jsonEscape(receipt.targetPath)).append(",\n")
            append("  \"copied_files\": ").append(receipt.copiedFiles).append(",\n")
            append("  \"skipped_files\": ").append(receipt.skippedFiles).append(",\n")
            append("  \"total_bytes\": ").append(receipt.totalBytes).append(",\n")
            append("  \"verified\": ").append(receipt.verified).append(",\n")
            append("  \"source_preserved\": ").append(receipt.sourcePreserved).append(",\n")
            append("  \"migrated_at\": ").append(receipt.migratedAt).append("\n")
            append("}")
        }
        val temp = Files.createTempFile(parent.toPath(), ".receipt-", ".tmp")
        try {
            Files.write(temp, payload.toByteArray(Charsets.UTF_8))
            Files.move(temp, receiptFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    private fun ensurePrivateDir(dir: File): File {
        val path = dir.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) {
            Files.createDirectories(path)
            runCatching {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
            }
        }
        require(Files.isDirectory(path, NOFOLLOW_LINKS)) { "Unsafe persistent directory: ${dir.name}" }
        return dir
    }

    private fun copyWithSha256(src: Path, dst: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        Files.newInputStream(src, NOFOLLOW_LINKS).use { input ->
            Files.newOutputStream(dst).use { output ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    md.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                }
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun fileSha256(file: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                md.update(buffer, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
}
