package com.agclio.data.files

import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.LocalServerManager
import android.content.Context
import java.io.File
import java.nio.file.Files

/**
 * Unified cache and temporary-file janitor with strict separation between:
 * 1. Rebuildable previews & thumbnails ([PREVIEW_FOLDERS])
 * 2. Temporary downloads & transfer staging ([TRANSFER_FOLDERS] + loose temp files)
 * 3. Rebuildable CLI/runtime caches ([AGENT_CACHE_FOLDERS], `codeCacheDir`)
 *
 * Protected runtime state under `cacheDir` (active Linux scratch `lx/`, rootfs image cache
 * `linux-image-cache-v1/`, and live `rust-bridge-*.token` files) is NEVER deleted by automatic
 * trimming or user-initiated safe cache clearing.
 */
object CacheJanitor {

    private const val MAX_AGE_MS = 24L * 60 * 60 * 1000
    private const val MAX_BYTES = 512L * 1024 * 1024
    internal const val TOTAL_TEMP_BUDGET_BYTES = 256L * 1024 * 1024
    /** An unfinished download this old was abandoned (the app was killed mid-way). */
    private const val PART_MAX_AGE_MS = 60L * 60 * 1000
    private const val MIN_INTERVAL_MS = 60_000L
    /** Recent transfer/temp files spared during cache clear while local CLIs are active. */
    internal const val ACTIVE_TRANSFER_GRACE_MS = 60_000L

    /** Rebuildable on-demand previews, thumbnails, and image decode caches. */
    val PREVIEW_FOLDERS = listOf("attachment-preview", "image_cache", "shared_open", "tikz-cache")

    /** Temporary downloads, media transfers, and attachment staging copies. */
    val TRANSFER_FOLDERS = listOf(
        "bridge-media",
        "claude-attachments",
        "dsh-attachments",
        "explorer_open",
        "attach-images",
    )

    /** Rebuildable CLI caches (XDG_CACHE_HOME, Node compile cache). */
    val AGENT_CACHE_FOLDERS = listOf(AgentPersistentStorage.HOST_CACHE_DIR_NAME)

    val FOLDERS = PREVIEW_FOLDERS + TRANSFER_FOLDERS + AGENT_CACHE_FOLDERS

    /** Runtime-critical entries in `cacheDir` that must never be wiped by cache clearing. */
    private val PROTECTED_DIRS = setOf("lx", "linux-image-cache-v1")

    @Volatile private var lastRun = 0L

    // A share chooser provides no callback proving every receiving app has finished reading.
    // Keep its staged directory through the existing transfer age window, not forever.
    private val activeShareBatches = mutableSetOf<File>()

    @Synchronized
    fun beginShareBatch(explorerCache: File): File =
        File(explorerCache, "share-${java.util.UUID.randomUUID()}").absoluteFile.also {
            check(it.mkdirs()) { "无法创建分享缓存" }
            activeShareBatches += it
        }

    @Synchronized
    fun finishShareBatch(directory: File, handedOff: Boolean, now: Long = System.currentTimeMillis()) {
        if (!activeShareBatches.remove(directory.absoluteFile)) return
        if (handedOff) directory.setLastModified(now) else directory.deleteRecursively()
    }

    private fun isHeldShareBatch(directory: File, now: Long): Boolean =
        directory.absoluteFile in activeShareBatches ||
            (directory.parentFile?.name == "explorer_open" && directory.name.startsWith("share-") &&
                now - directory.lastModified() <= MAX_AGE_MS)

    data class StorageBreakdown(
        val agentPersistentBytes: Long,
        val chatAttachmentsBytes: Long,
        val previewCacheBytes: Long,
        val transferCacheBytes: Long,
        val agentCacheBytes: Long,
        val orphanFilesCount: Int,
        val orphanFilesBytes: Long,
    ) {
        val totalSafeCacheBytes: Long
            get() = previewCacheBytes + transferCacheBytes + agentCacheBytes
    }

    internal fun isProtectedCacheEntry(name: String): Boolean =
        name in PROTECTED_DIRS || (name.startsWith("rust-bridge-") && name.endsWith(".token"))

    internal fun isActiveLockOrSocket(name: String): Boolean {
        val lower = name.lowercase()
        return lower == "lock" ||
            lower.endsWith(".lock") ||
            lower.endsWith(".pid") ||
            lower.endsWith(".sock") ||
            lower.endsWith(".socket")
    }

    internal fun isLooseTempFile(name: String): Boolean =
        !isProtectedCacheEntry(name) && (
            name.endsWith(".part") ||
                name.endsWith(".tmp") ||
                name.endsWith(".log") ||
                name.endsWith(".deb") ||
                (name.startsWith("bootstrap-") && name.endsWith(".zip")) ||
                name == "inner_bootstrap.zip" ||
                name == "debs.tar.gz" ||
                name.startsWith("agy-feedback-") ||
                (name.startsWith("agy_marketplace_") && name.endsWith(".json")) ||
                name == "linux-probe-hints-v1" ||
                (name.startsWith("camera_") && name.endsWith(".jpg")) ||
                (name.startsWith("restore_payload_") && name.endsWith(".zip")) ||
                (name.startsWith("project_restore_payload_") && name.endsWith(".zip")) ||
                (name.startsWith("backup_targets_") && name.endsWith(".txt"))
            )

    /** Trims every temporary folder and loose temp file; calls closer than a minute apart are skipped unless [force]. */
    @Synchronized
    fun trimAll(context: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastRun < MIN_INTERVAL_MS) return
        lastRun = now
        trimRootCache(context.cacheDir, now = now)
        context.externalCacheDir?.let { trimLooseTempFiles(it, now) }
    }

    @Synchronized
    internal fun trimRootCache(
        cacheDir: File,
        now: Long = System.currentTimeMillis(),
        totalBudgetBytes: Long = TOTAL_TEMP_BUDGET_BYTES,
    ) {
        if (!cacheDir.isDirectory) return
        FOLDERS.forEach { trim(File(cacheDir, it), maxBytes = totalBudgetBytes, now = now) }
        trimLooseTempFiles(cacheDir, now)

        // Enforce a unified total budget across preview + transfer folders (keeping the newest file).
        val managedFiles = mutableListOf<Pair<File, Long>>()
        val managedDirectories = mutableListOf<File>()
        (PREVIEW_FOLDERS + TRANSFER_FOLDERS).forEach { folder ->
            val dir = File(cacheDir, folder)
            if (!dir.isDirectory) return@forEach
            dir.walkBottomUp().onEnter { !isHeldShareBatch(it, now) }.forEach { entry ->
                if (entry.isFile) {
                    if (!entry.name.endsWith(".part")) managedFiles.add(entry to entry.lastModified())
                } else if (entry != dir && entry.isDirectory) {
                    managedDirectories.add(entry)
                }
            }
        }
        var total = 0L
        managedFiles.sortedByDescending { it.second }.forEachIndexed { i, (file, _) ->
            total += file.length()
            if (i > 0 && total > totalBudgetBytes) file.delete()
        }
        // Recheck emptiness after budget deletions, in the already collected child-first order.
        managedDirectories.forEach { directory ->
            if (directory.isDirectory && directory.list().isNullOrEmpty()) directory.delete()
        }
    }

    private fun trimLooseTempFiles(dir: File, now: Long) {
        if (!dir.isDirectory) return
        dir.listFiles().orEmpty().forEach { entry ->
            if (!entry.isFile || !isLooseTempFile(entry.name)) return@forEach
            val maxAge = if (entry.name.endsWith(".part")) PART_MAX_AGE_MS else MAX_AGE_MS
            if (now - entry.lastModified() > maxAge) entry.delete()
        }
    }

    @Synchronized
    fun trim(dir: File, maxBytes: Long = MAX_BYTES, now: Long = System.currentTimeMillis()) {
        if (!dir.isDirectory) return
        val directories = mutableListOf<File>()
        val files = mutableListOf<Pair<File, Long>>()
        for (entry in dir.walkBottomUp().onEnter { !isHeldShareBatch(it, now) }) {
            if (entry.isDirectory && entry != dir) {
                directories.add(entry)
            } else if (entry.isFile) {
                val modified = entry.lastModified()
                val partial = entry.name.endsWith(".part")
                val stale = now - modified > (if (partial) PART_MAX_AGE_MS else MAX_AGE_MS)
                if (stale && entry.delete()) continue
                if (!partial) files.add(entry to modified)
            }
        }
        // newest first: keep adding until the budget is used up, then drop the rest
        var total = 0L
        files.sortedByDescending { it.second }.forEachIndexed { i, (file, _) ->
            total += file.length()
            if (i > 0 && total > maxBytes) file.delete()
        }
        // walkBottomUp already collected children before their parents.
        directories.forEach { if (it.list().isNullOrEmpty()) it.delete() }
    }

    /** Marks a cached file as just used, so the size trim removes it last. */
    fun touch(file: File) {
        runCatching { file.setLastModified(System.currentTimeMillis()) }
    }

    /** Inspects persistent vs. clearable storage usage without mutating any files. */
    fun inspectStorage(context: Context): StorageBreakdown {
        val cacheDir = context.cacheDir
        val agentPersistent = AppStorageCleaner.safeDirSize(File(context.filesDir, AgentPersistentStorage.HOST_DIR_NAME))
        val chatAttachments = AttachedFiles.persistentBytes(context)
        val previewBytes = PREVIEW_FOLDERS.sumOf { AppStorageCleaner.safeDirSize(File(cacheDir, it)) }
        val transferDirBytes = TRANSFER_FOLDERS.sumOf { AppStorageCleaner.safeDirSize(File(cacheDir, it)) }
        val looseTempBytes = cacheDir.listFiles().orEmpty()
            .filter { it.isFile && isLooseTempFile(it.name) }
            .sumOf { it.length() }
        val extTempBytes = context.externalCacheDir?.let { ext ->
            ext.listFiles().orEmpty()
                .filter { it.isFile && (isLooseTempFile(it.name) || it.name.endsWith(".apk")) }
                .sumOf { it.length() }
        } ?: 0L
        val agentCacheBytes = AGENT_CACHE_FOLDERS.sumOf { AppStorageCleaner.safeDirSize(File(cacheDir, it)) } +
            AppStorageCleaner.safeDirSize(context.codeCacheDir)
        val orphans = runCatching { AttachedFiles.scanOrphans(context) }
            .getOrDefault(AttachedFiles.OrphanReport(0, 0L, emptyList()))

        return StorageBreakdown(
            agentPersistentBytes = agentPersistent,
            chatAttachmentsBytes = chatAttachments,
            previewCacheBytes = previewBytes,
            transferCacheBytes = transferDirBytes + looseTempBytes + extTempBytes,
            agentCacheBytes = agentCacheBytes,
            orphanFilesCount = orphans.fileCount,
            orphanFilesBytes = orphans.totalBytes,
        )
    }

    /**
     * Safely clears only rebuildable caches (previews, temporary downloads/transfers, CLI caches,
     * `codeCacheDir`, and RAM caches). Never touches chat history, valid attachments, login state,
     * user config, `lx/` runtime scratch, or live `rust-bridge-*.token` files.
     */
    @Synchronized
    fun clearSafeCache(
        context: Context,
        onClearRamCache: (() -> Unit)? = null,
        skipActiveCliCache: Boolean = runCatching { LocalServerManager.hasActiveLocalRuntime() }.getOrDefault(false),
    ): Long {
        val reclaimed = clearSafeCacheDirs(
            cacheDir = context.cacheDir,
            codeCacheDir = context.codeCacheDir,
            externalCacheDir = context.externalCacheDir,
            skipActiveCliCache = skipActiveCliCache,
        )
        runCatching { onClearRamCache?.invoke() }
        return reclaimed
    }

    @Synchronized
    internal fun clearSafeCacheDirs(
        cacheDir: File,
        codeCacheDir: File?,
        externalCacheDir: File?,
        skipActiveCliCache: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): Long {
        var reclaimed = 0L
        fun isRecentlyModified(file: File): Boolean =
            skipActiveCliCache && now - file.lastModified() < ACTIVE_TRANSFER_GRACE_MS

        if (cacheDir.isDirectory) {
            PREVIEW_FOLDERS.forEach { folder ->
                val dir = File(cacheDir, folder)
                if (dir.exists()) {
                    reclaimed += safeDirSize(dir)
                    dir.deleteRecursively()
                }
            }
            TRANSFER_FOLDERS.forEach { folder ->
                val dir = File(cacheDir, folder)
                if (!dir.exists()) return@forEach
                if (!skipActiveCliCache && folder != "explorer_open") {
                    reclaimed += safeDirSize(dir)
                    dir.deleteRecursively()
                } else {
                    dir.walkBottomUp().onEnter { !isHeldShareBatch(it, now) }.forEach { entry ->
                        if (entry.isFile && !isRecentlyModified(entry)) {
                            val sz = entry.length()
                            if (entry.delete()) reclaimed += sz
                        }
                    }
                    pruneEmptyDirs(dir, now)
                }
            }
            // Keep agent-xdg-cache root directory intact (it may be bind-mounted into Linux).
            // When local CLIs are active, still reclaim stale non-lock cache files instead of skipping everything.
            AGENT_CACHE_FOLDERS.forEach { folder ->
                val dir = File(cacheDir, folder)
                if (!dir.isDirectory) return@forEach
                if (!skipActiveCliCache) {
                    dir.listFiles().orEmpty().forEach { child ->
                        reclaimed += safeDirSize(child)
                        child.deleteRecursively()
                    }
                } else {
                    dir.walkBottomUp()
                        .onEnter { sub -> runCatching { !Files.isSymbolicLink(sub.toPath()) }.getOrDefault(false) }
                        .forEach { entry ->
                            if (entry == dir) return@forEach
                            if (entry.isFile &&
                                !runCatching { Files.isSymbolicLink(entry.toPath()) }.getOrDefault(true) &&
                                !isActiveLockOrSocket(entry.name) &&
                                !isRecentlyModified(entry)
                            ) {
                                val sz = entry.length()
                                if (entry.delete()) reclaimed += sz
                            }
                        }
                    pruneEmptyDirs(dir)
                }
            }
            cacheDir.listFiles().orEmpty().forEach { entry ->
                if (entry.isFile && isLooseTempFile(entry.name) && !isRecentlyModified(entry)) {
                    val sz = entry.length()
                    if (entry.delete()) reclaimed += sz
                }
            }
        }
        if (codeCacheDir != null && codeCacheDir.isDirectory) {
            codeCacheDir.listFiles().orEmpty().forEach { child ->
                reclaimed += safeDirSize(child)
                child.deleteRecursively()
            }
        }
        if (externalCacheDir != null && externalCacheDir.isDirectory) {
            externalCacheDir.listFiles().orEmpty().forEach { entry ->
                if (entry.isFile && (isLooseTempFile(entry.name) || entry.name.endsWith(".apk")) && !isRecentlyModified(entry)) {
                    val sz = entry.length()
                    if (entry.delete()) reclaimed += sz
                }
            }
        }
        return reclaimed
    }

    private fun pruneEmptyDirs(root: File, now: Long = System.currentTimeMillis()) {
        if (!root.isDirectory) return
        root.walkBottomUp().onEnter { !isHeldShareBatch(it, now) }.forEach { entry ->
            if (entry.isDirectory && entry != root && entry.list().isNullOrEmpty()) {
                entry.delete()
            }
        }
    }

    private fun safeDirSize(root: File?): Long {
        if (root == null || !root.exists()) return 0L
        if (root.isFile) {
            return runCatching { if (Files.isSymbolicLink(root.toPath())) 0L else root.length() }.getOrDefault(0L)
        }
        var total = 0L
        runCatching {
            root.walkTopDown()
                .onEnter { dir -> runCatching { !Files.isSymbolicLink(dir.toPath()) }.getOrDefault(false) }
                .forEach { f ->
                    runCatching {
                        if (f.isFile && !Files.isSymbolicLink(f.toPath())) total += f.length()
                    }
                }
        }
        return total
    }
}
