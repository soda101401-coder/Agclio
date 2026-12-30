package com.agclio.data.local

import android.content.Context
import android.os.SystemClock
import android.system.Os
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Advisory storage observation, never an authorization to delete a path.
 * One pass across disjoint roots, with hardlink inode deduplication. */
object LinuxSystemStorage {
    enum class Category { ROOTFS, HOME, PACKAGE_DATABASE, PACKAGE_CACHE, PROJECTIONS, IMAGE_CACHE, SCRATCH, BACKUPS, SHARED_COMPONENTS, SHARED_PROJECTS }
    data class Usage(val logicalBytes: Long = 0, val allocatedBytes: Long = 0, val entries: Int = 0)
    data class Report(val usage: Map<Category, Usage>, val complete: Boolean, val warnings: List<String>, val availableBytes: Long, val scannedAt: Long)
    private const val MAX_ENTRIES = 350_000
    private const val MAX_SCAN_MS = 30_000L
    private data class Inode(val device: Long, val inode: Long)
    internal class InodeSet {
        private val seen = HashSet<Inode>()
        fun add(device: Long, inode: Long): Boolean = seen.add(Inode(device, inode))
    }
    private class BudgetReached : RuntimeException()
    private class UsageTotals {
        var logicalBytes = 0L
        var allocatedBytes = 0L
        var entries = 0
    }

    private val projections = listOf("opt/agclio/kernel-cli", "opt/agclio/kernel-tools", "opt/agclio/managed-hub", "opt/agclio/sdk-components", "root/.agclio/agy-hub-preview")
    private val skipped = listOf("dev", "proc", "sys", "opt/agclio/cli", "opt/agclio/tools",
        "opt/agclio/components", "opt/agclio/bridge", "opt/agclio/projects", "opt/agclio/agent-data", "opt/agclio/agent-cache",
        "run/agclio-bridge")
    private val packageDatabases = listOf("var/lib/dpkg", "var/lib/rpm", "usr/lib/sysimage/rpm", "lib/apk/db")
    private val packageCaches = listOf("var/cache/apt", "var/lib/apt/lists", "var/cache/apk", "var/cache/dnf", "var/cache/libdnf5")

    private fun under(path: String, prefix: String): Boolean =
        path.startsWith(prefix) && (path.length == prefix.length || path[prefix.length] == '/')

    internal fun category(relative: String): Category? = when {
        skipped.any { under(relative, it) } -> null
        projections.any { under(relative, it) } -> Category.PROJECTIONS
        under(relative, "root") || under(relative, "home") -> Category.HOME
        packageDatabases.any { under(relative, it) } -> Category.PACKAGE_DATABASE
        packageCaches.any { under(relative, it) } -> Category.PACKAGE_CACHE
        else -> Category.ROOTFS
    }

    internal fun mounts(): Set<String> = File("/proc/self/mountinfo").useLines { lines ->
        val mountEscape = Regex("\\\\([0-7]{3})")
        lines.map { line ->
            val fields = line.split(' ')
            require(fields.size >= 6) { "Mount namespace unavailable" }
            mountEscape.replace(fields[4]) { it.groupValues[1].toInt(8).toChar().toString() }
        }.toSet()
    }

    suspend fun scan(context: Context, distro: LinuxTerminalRuntime): Report = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val coroutine = currentCoroutineContext()
        val started = SystemClock.elapsedRealtime()
        val totals = linkedMapOf<Category, UsageTotals>()
        val warnings = mutableListOf<String>()
        val seen = InodeSet()
        var visited = 0
        var complete = true
        fun check() {
            coroutine.ensureActive()
            if (++visited > MAX_ENTRIES || SystemClock.elapsedRealtime() - started > MAX_SCAN_MS) throw BudgetReached()
        }
        fun warn(message: String) { complete = false; if (warnings.size < 12) warnings.add(message) }
        val mountPoints = try { mounts() } catch (failure: Exception) {
            return@withContext Report(emptyMap(), false, listOf("Cannot inspect real mount boundaries"), app.filesDir.usableSpace, System.currentTimeMillis())
        }
        fun walk(file: File, classify: (String) -> Category?) {
            val root = file.absoluteFile.toPath()
            if (Files.notExists(root, NOFOLLOW_LINKS)) return
            if (file.canonicalFile != file.absoluteFile || !Files.isDirectory(root, NOFOLLOW_LINKS)) {
                warn("Unsafe scan root: " + file.name); return
            }
            val device = Os.lstat(root.toString()).st_dev
            fun countOnDevice(path: Path, category: Category): Boolean {
                val name = path.toString()
                if (name in mountPoints) return false
                val stat = Os.lstat(name)
                if (stat.st_dev != device) return false
                if (seen.add(stat.st_dev, stat.st_ino)) {
                    val usage = totals.getOrPut(category) { UsageTotals() }
                    if ((stat.st_mode and 61440) == 32768) usage.logicalBytes += stat.st_size.coerceAtLeast(0)
                    usage.allocatedBytes += stat.st_blocks.coerceAtLeast(0) * 512
                    usage.entries++
                }
                return true
            }
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    check()
                    val category = classify(root.relativize(dir).toString()) ?: return FileVisitResult.SKIP_SUBTREE
                    if (!countOnDevice(dir, category)) {
                        warn("Mounted directory excluded"); return FileVisitResult.SKIP_SUBTREE
                    }
                    return FileVisitResult.CONTINUE
                }
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    check()
                    val category = classify(root.relativize(file).toString()) ?: return FileVisitResult.CONTINUE
                    if (!countOnDevice(file, category)) warn("Mounted file excluded")
                    return FileVisitResult.CONTINUE
                }
                override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult {
                    check(); warn("Unreadable or changed entry"); return FileVisitResult.CONTINUE
                }
            })
        }
        suspend fun guarded(block: suspend () -> Unit) {
            try { block() }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (budget: BudgetReached) { throw budget }
            catch (error: Exception) { warn(error.message ?: "Storage observation failed") }
        }
        try {
            guarded {
                LinuxEnvironmentLease.use(app, distro).use {
                    val root = LinuxEnvironmentManager.rootfs(app, distro)
                    walk(root, ::category)
                    walk(File(app.cacheDir.canonicalFile, "linux-image-cache-v1/" + distro.container)) { Category.IMAGE_CACHE }
                    walk(File(app.cacheDir.canonicalFile, "lx/" + distro.container)) { Category.SCRATCH }
                }
            }
            guarded {
                // Backup catalog supplies actual matching distro IDs, not all archives.
                val backups = LinuxEnvironmentBackups.list(app).filter { it.distro == distro }.map { it.id + ".agclio-linux" }.toSet()
                walk(File(app.noBackupFilesDir.canonicalFile, "linux-backups-v1")) {
                    when { it.isEmpty() -> Category.BACKUPS; it in backups -> Category.BACKUPS; else -> null }
                }
            }
            guarded { walk(SharedTools.root(app).absoluteFile.let { File(it.parentFile!!.canonicalFile, it.name) }) { Category.SHARED_COMPONENTS } }
            guarded { walk(File(app.filesDir.canonicalFile, "home/projects")) { Category.SHARED_PROJECTS } }
        } catch (_: BudgetReached) { warn("Scan limit reached; values are partial") }
        val usage = totals.mapValues { (_, total) -> Usage(total.logicalBytes, total.allocatedBytes, total.entries) }
        Report(usage, complete, warnings.toList(), app.filesDir.usableSpace, System.currentTimeMillis())
    }
}
