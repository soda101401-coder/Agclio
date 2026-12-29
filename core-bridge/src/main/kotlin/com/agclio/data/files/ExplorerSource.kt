package com.agclio.data.files

import android.content.Context
import android.os.Environment
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

/**
 * Where the Files screen reads and changes files. [BRIDGE]: the bridge's machine (this phone in local mode, the server
 * or the PC in Server mode). [PHONE]: this phone's own storage, read directly; the Files screen offers
 * it as a second tab while the bridge is on another machine, so files can be copied and moved between the two.
 */
enum class ExplorerSide { BRIDGE, PHONE }

interface ExplorerSource {
    val side: ExplorerSide
    suspend fun list(dir: String): Result<ExplorerListing>
    suspend fun roots(): Pair<String, List<ExplorerRoot>>
    suspend fun stat(path: String): Result<ExplorerStat>
    suspend fun create(dir: String, name: String, isDir: Boolean): FsResult
    suspend fun rename(path: String, newName: String): FsResult
    suspend fun transfer(sources: List<String>, targetDir: String, move: Boolean, conflict: ConflictPolicy, overwriteNames: Set<String>? = null): FsResult
    suspend fun delete(paths: List<String>): FsResult
    suspend fun compress(sources: List<String>, target: String): FsResult
    suspend fun extract(path: String, targetDir: String? = null): FsResult
    suspend fun archiveEntries(path: String): Result<Pair<List<ArchiveEntry>, Boolean>>
    suspend fun search(dir: String, query: String, includeHidden: Boolean): Result<Pair<List<ExplorerEntry>, Boolean>>

    companion object {
        fun of(side: ExplorerSide): ExplorerSource = if (side == ExplorerSide.PHONE) PhoneSource else BridgeSource
    }
}

/** The bridge's machine, through its /api/fs routes (what the Files screen always used). */
object BridgeSource : ExplorerSource {
    override val side = ExplorerSide.BRIDGE
    override suspend fun list(dir: String) = FileExplorerApi.list(dir)
    override suspend fun roots() = FileExplorerApi.roots()
    override suspend fun stat(path: String) = FileExplorerApi.stat(path)
    override suspend fun create(dir: String, name: String, isDir: Boolean) = FileExplorerApi.create(dir, name, isDir)
    override suspend fun rename(path: String, newName: String) = FileExplorerApi.rename(path, newName)
    override suspend fun transfer(sources: List<String>, targetDir: String, move: Boolean, conflict: ConflictPolicy, overwriteNames: Set<String>?) =
        FileExplorerApi.transfer(sources, targetDir, move, conflict, overwriteNames = overwriteNames)
    override suspend fun delete(paths: List<String>) = FileExplorerApi.delete(paths)
    override suspend fun compress(sources: List<String>, target: String) = FileExplorerApi.compress(sources, target)
    override suspend fun extract(path: String, targetDir: String?) = FileExplorerApi.extract(path, targetDir)
    override suspend fun archiveEntries(path: String) = FileExplorerApi.archiveEntries(path)
    override suspend fun search(dir: String, query: String, includeHidden: Boolean) = FileExplorerApi.search(dir, query, includeHidden)
}

/** Resolve an entire batch's top-level names before publishing any item. */
internal class TransferTargetNames(
    private val existing: Set<String>,
    private val originals: Set<String>,
    private val protectedNames: Set<String> = emptySet(),
    private val overwriteNames: Set<String>? = null
) {
    data class Target(val name: String, val overwrite: Boolean)
    private val reserved = mutableSetOf<String>()

    fun allocate(name: String, policy: ConflictPolicy): Target? {
        if (name !in reserved && name !in protectedNames) {
            val present = name in existing
            if (!present || (policy == ConflictPolicy.OVERWRITE && (overwriteNames == null || name in overwriteNames))) {
                reserved += name
                return Target(name, present)
            }
        }
        if (policy == ConflictPolicy.SKIP) return null
        val stem = name.substringBeforeLast('.', name)
        val extension = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
        for (i in 2..10_000) {
            val candidate = "$stem ($i)$extension"
            if (candidate !in existing && candidate !in originals && reserved.add(candidate)) {
                return Target(candidate, false)
            }
        }
        throw IOException("无法分配目标名称：$name")
    }
}

/** Stage bytes in the target directory; never truncate an existing file during copying. */
internal fun publishPhoneFile(target: File, overwrite: Boolean, write: (File) -> Unit) {
    val temporary = File.createTempFile(".agclio-copy-", ".part", target.absoluteFile.parentFile)
    try {
        write(temporary)
        if (overwrite) {
            // Rename within the same directory atomically; no delete-and-retry fallback.
            Files.move(temporary.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } else {
            Files.move(temporary.toPath(), target.toPath())
        }
    } finally {
        Files.deleteIfExists(temporary.toPath())
    }
}

/** This phone's storage (shared storage, SD cards, the app's own folders), read and changed directly. */
object PhoneSource : ExplorerSource {
    override val side = ExplorerSide.PHONE

    @Volatile private var appContext: Context? = null
    fun init(context: Context) { appContext = context.applicationContext }

    /** Internal shared storage (/storage/emulated/0): "~" on this tab. */
    val home: String get() = Environment.getExternalStorageDirectory().absolutePath

    private fun resolve(path: String): File = when {
        path.isBlank() || path == "~" -> File(home)
        path.startsWith("~/") -> File(home, path.removePrefix("~/"))
        else -> File(path)
    }

    // The phone side is for shared/removable storage. App-private HOME
    // must use the environment-aware file service, even in remote mode.
    private fun requirePhonePath(file: File) {
        val context = appContext ?: throw java.io.IOException("手机文件服务尚未初始化")
        val path = file.canonicalFile.toPath()
        val privateRoot = File(context.applicationInfo.dataDir).canonicalFile.toPath()
        require(!path.startsWith(privateRoot) && !privateRoot.startsWith(path)) {
            "应用私有目录请在本地运行环境文件管理器中打开。"
        }
    }

    private fun validLeaf(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && '/' !in name && '\\' !in name && '\u0000' !in name

    // No FOLLOW_LINKS: deletion removes symlink entries, never their targets.
    private suspend fun deleteTree(file: File) {
        val context = coroutineContext
        val path = file.toPath().toAbsolutePath().normalize()
        require(path.parent != null && path != File(home).canonicalFile.toPath()) { "不能删除存储根目录" }
        // Resolve the parent once, not the selected entry itself.
        val parent = checkNotNull(path.parent).toFile().canonicalFile.toPath()
        val target = parent.resolve(path.fileName)
        require(target != File(home).canonicalFile.toPath()) { "不能删除存储根目录" }
        appContext?.let { app ->
            val privateRoot = app.filesDir.canonicalFile.toPath()
            require(!privateRoot.startsWith(target) && !target.startsWith(privateRoot)) {
                "应用私有目录请通过对应的运行环境管理入口操作"
            }
        }
        if (!java.nio.file.Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        java.nio.file.Files.walkFileTree(target, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            override fun preVisitDirectory(dir: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                context.ensureActive()
                return java.nio.file.FileVisitResult.CONTINUE
            }
            override fun visitFile(path: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                context.ensureActive()
                java.nio.file.Files.delete(path)
                return java.nio.file.FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: java.nio.file.Path, exc: java.io.IOException?): java.nio.file.FileVisitResult {
                context.ensureActive()
                if (exc != null) throw exc
                java.nio.file.Files.delete(dir)
                return java.nio.file.FileVisitResult.CONTINUE
            }
        })
    }

    private fun entryMode(f: File, isDir: Boolean): String =
        (if (isDir) "d" else "-") + (if (f.canRead()) "r" else "-") + (if (f.canWrite()) "w" else "-")

    private fun childCount(folder: File): Int {
        var count = 0
        try {
            Files.newDirectoryStream(folder.toPath()).use { children ->
                // The listing already caps the count at the "1000+" sentinel.
                for (child in children) if (++count == 1001) break
            }
        } catch (_: IOException) {
            // Opening an unreadable folder leaves the existing zero count.
        } catch (_: DirectoryIteratorException) {
            // Like Android File.list(), keep entries read before a listing error.
        }
        return count
    }

    private fun entryOf(f: File, includeChildCounts: Boolean = true): ExplorerEntry {
        val isDir = f.isDirectory
        val symlink = runCatching { f.canonicalPath != f.absolutePath }.getOrDefault(false)
        return ExplorerEntry(
            name = f.name,
            path = f.absolutePath,
            isDir = isDir,
            size = if (isDir) 0 else f.length(),
            modTime = f.lastModified(),
            ext = if (isDir) "" else f.extension.lowercase(),
            symlink = symlink,
            mode = entryMode(f, isDir),
            childCount = if (isDir && includeChildCounts) childCount(f) else 0
        )
    }

    private fun noAccess(f: File): String {
        val ctx = appContext
        val allowed = ctx != null && com.agclio.data.local.AppStoragePermissionManager.hasStoragePermission(ctx)
        return if (!allowed && f.absolutePath.startsWith("/storage")) "请允许 Agclio 访问此手机的存储空间，才能查看这些文件。"
        else "无法打开 ${f.absolutePath}"
    }

    override suspend fun list(dir: String): Result<ExplorerListing> = listDirectory(dir, includeChildCounts = true)

    // Transfer walks the directory itself and only needs paths, sizes, and types.
    internal suspend fun listForTransfer(dir: String): Result<ExplorerListing> = listDirectory(dir, includeChildCounts = false)

    private suspend fun listDirectory(dir: String, includeChildCounts: Boolean): Result<ExplorerListing> = withContext(Dispatchers.IO) {
        val d = resolve(dir)
        runCatching { requirePhonePath(d) }.exceptionOrNull()?.let { return@withContext Result.failure(it) }
        if (!d.isDirectory) return@withContext Result.failure(Exception(if (d.exists()) "${d.name} 不是文件夹" else "${d.absolutePath} 不存在"))
        val files = d.listFiles() ?: return@withContext Result.failure(Exception(noAccess(d)))
        val items = files.mapNotNull { file ->
            coroutineContext.ensureActive()
            if (runCatching { requirePhonePath(file) }.isSuccess) entryOf(file, includeChildCounts) else null
        }
        Result.success(ExplorerListing(d.absolutePath, d.parent ?: "/", home, items))
    }

    override suspend fun roots(): Pair<String, List<ExplorerRoot>> = withContext(Dispatchers.IO) {
        val out = mutableListOf<ExplorerRoot>()
        fun add(name: String, f: File, kind: String) {
            if (!f.exists()) return
            val st = runCatching { StatFs(f.absolutePath) }.getOrNull()
            out += ExplorerRoot(name, f.absolutePath, kind, st?.totalBytes ?: 0, st?.availableBytes ?: 0)
        }
        add("内部存储", File(home), "storage")
        add("下载", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "folder")
        add("文档", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "folder")
        add("图片", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "folder")
        // SD cards / USB drives: the volume root of every external files dir that is not internal storage
        appContext?.getExternalFilesDirs(null)?.filterNotNull()?.forEach { f ->
            val root = f.absolutePath.substringBefore("/Android/")
            if (root != home && root.startsWith("/storage/")) add("SD 卡（${root.substringAfterLast('/')}）", File(root), "removable")
        }
        home to out
    }

    override suspend fun stat(path: String): Result<ExplorerStat> = withContext(Dispatchers.IO) {
        val f = resolve(path)
        runCatching { requirePhonePath(f) }.exceptionOrNull()?.let { return@withContext Result.failure(it) }
        if (!f.exists()) return@withContext Result.failure(Exception("${f.absolutePath} 不存在"))
        var files = 0
        var dirs = 0
        var size = if (f.isDirectory) 0L else f.length()
        var partial = false
        if (f.isDirectory) {
            for (c in f.walkTopDown().drop(1)) {
                coroutineContext.ensureActive()
                if (files + dirs > 20_000) { partial = true; break }
                if (c.isDirectory) dirs++ else { files++; size += c.length() }
            }
        }
        val mime = if (f.isDirectory) "inode/directory" else FileKinds.mimeOf(f.name)
        Result.success(
            ExplorerStat(
                name = f.name, path = f.absolutePath, isDir = f.isDirectory, size = size, modTime = f.lastModified(),
                mode = entryMode(f, f.isDirectory), modeOctal = "", symlinkTarget = runCatching { if (f.canonicalPath != f.absolutePath) f.canonicalPath else "" }.getOrDefault(""),
                mime = mime, readable = f.canRead(), writable = f.canWrite(), executable = f.canExecute(),
                files = files, dirs = dirs, partial = partial
            )
        )
    }

    override suspend fun create(dir: String, name: String, isDir: Boolean): FsResult = withContext(Dispatchers.IO) {
        if (!validLeaf(name)) return@withContext FsResult(false, error = "名称无效")
        val f = File(resolve(dir), name)
        runCatching { requirePhonePath(f) }.exceptionOrNull()?.let { return@withContext FsResult(false, error = it.message) }
        if (f.exists()) return@withContext FsResult(false, error = "“$name”已存在")
        val ok = runCatching { if (isDir) f.mkdirs() else f.createNewFile() }.getOrDefault(false)
        if (ok) FsResult(true, f.absolutePath) else FsResult(false, error = noAccess(f.parentFile ?: f))
    }

    override suspend fun rename(path: String, newName: String): FsResult = withContext(Dispatchers.IO) {
        if (!validLeaf(newName)) return@withContext FsResult(false, error = "名称无效")
        val f = resolve(path)
        val to = File(f.parentFile, newName)
        runCatching { requirePhonePath(f); requirePhonePath(to) }.exceptionOrNull()?.let { return@withContext FsResult(false, error = it.message) }
        if (to.exists()) return@withContext FsResult(false, error = "“$newName”已存在")
        if (f.renameTo(to)) FsResult(true, to.absolutePath) else FsResult(false, error = "无法重命名 ${f.name}")
    }

    private fun existsEntry(file: File): Boolean = Files.exists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)

    // A directory overwrite merges as before; each file is committed independently.
    private fun copyTreeSafely(src: File, to: File, overwrite: Boolean, checkActive: () -> Unit) {
        checkActive()
        if (existsEntry(to) && (!overwrite || src.isDirectory != to.isDirectory))
            throw IOException("源与目标冲突，未覆盖目标：${to.name}")
        if (src.isDirectory) {
            if (!existsEntry(to)) Files.createDirectory(to.toPath())
            for (child in src.listFiles() ?: throw IOException("无法读取 ${src.name}")) {
                copyTreeSafely(child, File(to, child.name), overwrite, checkActive)
            }
        } else {
            publishPhoneFile(to, overwrite) { temporary ->
                val length = src.length()
                val modified = src.lastModified()
                var copied = 0L
                src.inputStream().use { input ->
                    temporary.outputStream().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            checkActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                            copied += count
                        }
                        if (copied != length || src.length() != length || src.lastModified() != modified)
                            throw IOException("源文件在复制期间发生变化：${src.name}")
                        out.fd.sync()
                    }
                }
                checkActive()
            }
        }
    }

    override suspend fun transfer(sources: List<String>, targetDir: String, move: Boolean, conflict: ConflictPolicy, overwriteNames: Set<String>?): FsResult = withContext(Dispatchers.IO) {
        val dest = resolve(targetDir)
        runCatching { requirePhonePath(dest) }.exceptionOrNull()?.let { return@withContext FsResult(false, error = it.message, failed = sources.size) }
        val original = sources.map(::resolve)
        val sameParent = original.map { it.parentFile?.canonicalFile == dest.canonicalFile }
        val allocator = TransferTargetNames(
            dest.list()?.toSet() ?: return@withContext FsResult(false, error = "无法打开目标文件夹", failed = sources.size),
            original.map { it.name }.toSet(), original.filterIndexed { index, _ -> sameParent[index] }.map { it.name }.toSet(), overwriteNames
        )
        val targets = original.mapIndexed { index, src ->
            runCatching {
                if (move && sameParent[index]) null
                else allocator.allocate(src.name, if (sameParent[index]) ConflictPolicy.RENAME else conflict)
            }
        }
        var done = 0
        var failed = 0
        var skipped = 0
        val completed = mutableSetOf<String>()
        var error: String? = null
        val transferContext = coroutineContext
        val checkActive = { transferContext.ensureActive() }
        for ((index, src) in original.withIndex()) {
            checkActive()
            val ok = try {
                val target = targets[index].getOrThrow()
                if (target == null) { skipped++; continue }
                val to = File(dest, target.name)
                requirePhonePath(src); requirePhonePath(to)
                if (src.canonicalFile == to.canonicalFile || (src.isDirectory && to.canonicalFile.toPath().startsWith(src.canonicalFile.toPath())))
                    throw IOException("无法将文件复制到其自身或文件夹内部")
                if (!target.overwrite && existsEntry(to))
                    throw IOException("目标已出现同名文件，源文件已保留：${to.name}")
                // Never retire a live source tree after an unverified copy.
                if (move) {
                    if (target.overwrite) {
                        if (!src.renameTo(to))
                            throw IOException("无法原子移动 ${src.name}，源文件已保留；请先复制并核对，再删除源文件。")
                    } else {
                        // Default NIO move has no-replace semantics, but can copy/delete across
                        // filesystems. Keep the original same-volume-only move contract.
                        if (Files.getFileStore(src.absoluteFile.parentFile.toPath()) != Files.getFileStore(dest.toPath()))
                            throw IOException("无法跨存储卷原子移动 ${src.name}，源文件已保留；请先复制并核对，再删除源文件。")
                        Files.move(src.toPath(), to.toPath())
                    }
                } else {
                    require(src.walkTopDown().onFail { _, failure -> throw failure }.none { Files.isSymbolicLink(it.toPath()) }) { "不支持复制包含符号链接的目录" }
                    copyTreeSafely(src, to, target.overwrite, checkActive)
                }
                true
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message
                false
            }
            if (ok) { done++; completed += sources[index] }
            else { failed++; if (error == null) error = "无法${if (move) "移动" else "复制"} ${src.name}" }
        }
        FsResult(failed == 0, dest.absolutePath, error, failed, done, completedPaths = completed, skipped = skipped)
    }

    override suspend fun delete(paths: List<String>): FsResult = withContext(Dispatchers.IO) {
        var done = 0
        var failed = 0
        val completed = mutableSetOf<String>()
        var error: String? = null
        for (p in paths) {
            coroutineContext.ensureActive()
            try {
                require(p.isNotBlank() && p != "~") { "不能删除存储根目录" }
                requirePhonePath(resolve(p))
                deleteTree(resolve(p))
                done++
                completed += p
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                failed++
                if (error == null) error = e.message ?: "删除失败"
            }
        }
        FsResult(failed == 0, error = error, failed = failed, count = done, completedPaths = completed)
    }

    private val archiveEntryLimit = 100_000
    private val archiveByteLimit = 8L * 1024 * 1024 * 1024

    private fun publishUnique(staged: File, directory: File, name: String): File {
        repeat(10_000) {
            val candidate = uniqueFile(directory, name)
            try {
                java.nio.file.Files.move(staged.toPath(), candidate.toPath())
                return candidate
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                // A concurrent writer claimed this name. Never overwrite it.
            }
        }
        throw java.io.IOException("无法保留唯一目标名称")
    }

    override suspend fun compress(sources: List<String>, target: String): FsResult = withContext(Dispatchers.IO) {
        var staged: File? = null
        try {
            val requested = resolve(if (target.endsWith(".zip", ignoreCase = true)) target else "$target.zip")
            requirePhonePath(requested)
            val directory = (requested.parentFile ?: File(home)).canonicalFile
            require(directory.isDirectory && sources.isNotEmpty()) { "无效压缩目标或源文件" }
            val roots = sources.map { resolve(it).absoluteFile }
            val names = mutableSetOf<String>()
            for (root in roots) {
                requirePhonePath(root)
                require(root.exists() && root.name.isNotBlank() && names.add(root.name)) { "源文件不存在或压缩名称重复" }
                require(!java.nio.file.Files.isSymbolicLink(root.toPath())) { "不支持压缩符号链接" }
                require(!root.isDirectory || !directory.toPath().startsWith(root.canonicalFile.toPath())) { "不能将压缩包生成在被压缩的文件夹内部" }
            }
            val temporary = File.createTempFile(".agclio-archive-", ".part", directory)
            staged = temporary
            var entries = 0
            var count = 0
            var total = 0L
            val buffer = ByteArray(64 * 1024)
            ZipOutputStream(temporary.outputStream().buffered()).use { zip ->
                for (root in roots) {
                    for (file in root.walkTopDown().onFail { _, error -> throw error }) {
                        coroutineContext.ensureActive()
                        require(++entries <= archiveEntryLimit) { "压缩文件数量超过限制" }
                        require(!java.nio.file.Files.isSymbolicLink(file.toPath())) { "不支持压缩符号链接" }
                        val relative = root.toPath().relativize(file.toPath())
                        require(relative.nameCount < 129 && (file.isDirectory || file.isFile)) { "文件目录过深或包含特殊文件" }
                        val name = root.name + file.absolutePath.removePrefix(root.absolutePath) + if (file.isDirectory) "/" else ""
                        zip.putNextEntry(ZipEntry(name))
                        if (file.isFile) {
                            val before = file.length()
                            val modified = file.lastModified()
                            var bytes = 0L
                            FileInputStream(file).use { input ->
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    bytes += n
                                    total += n
                                    require(total <= archiveByteLimit && bytes <= before) { "压缩大小超过限制或源文件已改变" }
                                    zip.write(buffer, 0, n)
                                }
                            }
                            require(bytes == before && file.length() == before && file.lastModified() == modified) { "源文件在压缩期间发生变化" }
                            count++
                        }
                        zip.closeEntry()
                    }
                }
            }
            coroutineContext.ensureActive()
            val published = publishUnique(temporary, directory, requested.name)
            FsResult(true, published.absolutePath, count = count)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            FsResult(false, error = e.message ?: "压缩失败")
        } finally {
            staged?.delete()
        }
    }

    override suspend fun extract(path: String, targetDir: String?): FsResult = withContext(Dispatchers.IO) {
        val zipFile = resolve(path)
        if (!zipFile.name.endsWith(".zip", true)) return@withContext FsResult(false, error = "在本机存储上只能解压 ZIP 文件")
        var staged: File? = null
        try {
            requirePhonePath(zipFile)
            val directory = (targetDir?.let(::resolve) ?: zipFile.parentFile ?: File(home)).canonicalFile
            requirePhonePath(directory)
            require(directory.isDirectory) { "无效解压目录" }
            val stage = java.nio.file.Files.createTempDirectory(directory.toPath(), ".agclio-extract-").toFile()
            staged = stage
            var count = 0
            var entries = 0
            var total = 0L
            val buffer = ByteArray(64 * 1024)
            val names = mutableSetOf<String>()
            java.util.zip.ZipFile(zipFile).use { archive ->
                require(archive.size() <= archiveEntryLimit) { "压缩包文件数量超过限制" }
                val iterator = archive.entries()
                while (iterator.hasMoreElements()) {
                    coroutineContext.ensureActive()
                    val entry = iterator.nextElement()
                    val name = entry.name.trimEnd('/')
                    val parts = name.split('/')
                    require(++entries <= archiveEntryLimit && parts.size <= 128 &&
                        parts.all { it.isNotBlank() && it != "." && it != ".." && '\\' !in it && '\u0000' !in it } &&
                        names.add(name)) { "压缩包包含不安全路径或重复条目" }
                    val file = File(stage, name)
                    require(file.canonicalFile == file && file.toPath().startsWith(stage.toPath())) { "无效解压路径" }
                    if (entry.isDirectory) {
                        require(file.mkdirs() || file.isDirectory) { "无法创建解压目录" }
                    } else {
                        val parent = checkNotNull(file.parentFile)
                        require(parent.mkdirs() || parent.isDirectory) { "无法创建解压目录" }
                        require(file.createNewFile()) { "压缩包条目冲突" }
                        require(entry.size >= 0 && entry.size <= archiveByteLimit - total) { "解压大小超过限制" }
                        var bytes = 0L
                        val crc = java.util.zip.CRC32()
                        archive.getInputStream(entry).use { input ->
                            file.outputStream().buffered().use { output ->
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    bytes += n
                                    total += n
                                    require(total <= archiveByteLimit && bytes <= entry.size) { "解压大小超过限制" }
                                    crc.update(buffer, 0, n)
                                    output.write(buffer, 0, n)
                                }
                            }
                        }
                        require(bytes == entry.size && crc.value == entry.crc) { "压缩包文件校验失败" }
                        count++
                    }
                }
            }
            coroutineContext.ensureActive()
            if (targetDir == null) {
                val published = publishUnique(stage, directory, zipFile.nameWithoutExtension.ifBlank { "archive" })
                FsResult(true, published.absolutePath, count = count)
            } else {
                // As on the Rust service, publish validated top-level entries
                // under unused names; never overwrite pre-existing user files.
                for (entry in checkNotNull(stage.listFiles())) {
                    coroutineContext.ensureActive()
                    publishUnique(entry, directory, entry.name)
                }
                FsResult(true, directory.absolutePath, count = count)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            FsResult(false, error = e.message ?: "解压失败")
        } finally {
            staged?.deleteRecursively()
        }
    }

    override suspend fun archiveEntries(path: String): Result<Pair<List<ArchiveEntry>, Boolean>> = withContext(Dispatchers.IO) {
        val f = resolve(path)
        runCatching { requirePhonePath(f) }.exceptionOrNull()?.let { return@withContext Result.failure(it) }
        if (!f.name.endsWith(".zip", true)) return@withContext Result.failure(Exception("这台手机的存储上只能查看 ZIP 压缩包的内容"))
        runCatching {
            val out = mutableListOf<ArchiveEntry>()
            java.util.zip.ZipFile(f).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements() && out.size < 500) {
                    coroutineContext.ensureActive()
                    val entry = entries.nextElement()
                    out += ArchiveEntry(entry.name, entry.size.coerceAtLeast(0), entry.isDirectory)
                }
                out.toList() to entries.hasMoreElements()
            }
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    override suspend fun search(dir: String, query: String, includeHidden: Boolean): Result<Pair<List<ExplorerEntry>, Boolean>> = withContext(Dispatchers.IO) {
        val root = resolve(dir)
        runCatching { requirePhonePath(root) }.exceptionOrNull()?.let { return@withContext Result.failure(it) }
        val q = query.trim()
        val hits = mutableListOf<ExplorerEntry>()
        var truncated = false
        runCatching {
            val all = root.walkTopDown().maxDepth(128).onEnter { d -> !java.nio.file.Files.isSymbolicLink(d.toPath()) && (d == root || includeHidden || !d.name.startsWith(".")) }.drop(1)
            for (f in all) {
                coroutineContext.ensureActive()
                if (hits.size >= 500) { truncated = true; break }
                if ((includeHidden || !f.name.startsWith(".")) && f.name.contains(q, ignoreCase = true)) hits += entryOf(f)
            }
            hits.toList() to truncated
        }
    }

    /** "name.ext", or "name (2).ext", "name (3).ext"… when taken. */
    fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val stem = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
        var i = 2
        while (f.exists()) f = File(dir, "$stem ($i)$ext").also { i++ }
        return f
    }
}

/**
 * Copies / moves between the two sides of the Files screen (this phone ⇄ the bridge's machine): files stream through the
 * bridge's raw download and upload, folders are walked. Sources are retained across devices.
 */
object CrossTransfer {

    private data class Item(val src: String, val rel: String, val isDir: Boolean, val size: Long)

    private fun validName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && '/' !in name && '\\' !in name && '\u0000' !in name

    /** Every file and folder below the selected [roots] on [side], with their path relative to the target. */
    private suspend fun plan(side: ExplorerSide, roots: List<ExplorerEntry>, topNames: Map<String, String>, bridgeScope: String, sourceMarker: String?): List<Item> {
        val out = mutableListOf<Item>()
        val visited = mutableSetOf<String>()
        fun add(entry: ExplorerEntry, rel: String) {
            require(validName(entry.name) && !entry.symlink) { "不支持跨设备传输符号链接或无效路径。" }
            require(out.size < 100_000) { "传输文件数量超过限制。" }
            out += Item(entry.path, rel, entry.isDir, entry.size)
        }
        suspend fun walk(path: String, rel: String, depth: Int) {
            coroutineContext.ensureActive()
            require(depth <= 128 && visited.add(path)) { "文件目录过深或存在循环。" }
            val listing = (if (side == ExplorerSide.BRIDGE) FileExplorerApi.listScoped(path, bridgeScope, sourceMarker)
                else PhoneSource.listForTransfer(path)).getOrThrow()
            for (e in listing.entries) {
                require(e.path == listing.path.trimEnd('/') + "/" + e.name) { "文件列表路径不一致。" }
                add(e, "$rel/${e.name}")
                if (e.isDir) walk(e.path, "$rel/${e.name}", depth + 1)
            }
        }
        for (r in roots) {
            val top = topNames[r.path] ?: continue
            require(validName(top)) { "无效目标文件名。" }
            add(r, top)
            if (r.isDir) walk(r.path, top, 1)
        }
        return out
    }

    /**
     * Copies [items] from [from] into [destDir] on the other side. Names that exist there follow [policy].
     * [onProgress]: 0..1 by bytes.
     */
    suspend fun run(
        from: ExplorerSide,
        items: List<ExplorerEntry>,
        destDir: String,
        move: Boolean,
        policy: ConflictPolicy,
        overwriteNames: Set<String>? = null,
        onProgress: (Float) -> Unit
    ): FsResult {
        // Cross-device protocols do not expose transactional source deletion.
        if (move) return FsResult(false, error = "跨设备移动无法安全验证源文件，请先复制并核对，再删除源文件。", failed = items.size)
        val bridgeScope = com.agclio.data.local.RustPublicServices.editorConnectionScope()
        val to = if (from == ExplorerSide.PHONE) ExplorerSide.BRIDGE else ExplorerSide.PHONE
        val destMarker = if (to == ExplorerSide.BRIDGE) com.agclio.data.local.RustPublicServices.homeMutationMarker(listOf(destDir)) else null
        val existing = (if (to == ExplorerSide.BRIDGE) FileExplorerApi.listScoped(destDir, bridgeScope, destMarker)
            else PhoneSource.listForTransfer(destDir)).getOrElse { return FsResult(false, error = it.message ?: "无法打开目标文件夹") }
        val destPath = existing.path
        val allocator = TransferTargetNames(existing.entries.map { it.name }.toSet(),
            items.map { it.name }.toSet(), overwriteNames = overwriteNames)
        val topNames = linkedMapOf<String, String>()
        val overwriteTops = mutableSetOf<String>()
        var skipped = 0
        for (e in items) {
            if (!validName(e.name) || e.symlink) return FsResult(false, error = "不支持跨设备传输符号链接或无效路径。", failed = items.size)
            val target = try { allocator.allocate(e.name, policy) } catch (failure: IOException) {
                return FsResult(false, error = failure.message, failed = items.size)
            }
            if (target == null) { skipped++; continue }
            topNames[e.path] = target.name
            if (target.overwrite) overwriteTops += target.name
        }
        val sourceMarker = if (from == ExplorerSide.BRIDGE) com.agclio.data.local.RustPublicServices.homeMutationMarker(items.map { it.path }) else null
        val plan = try { plan(from, items, topNames, bridgeScope, sourceMarker) } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return FsResult(false, error = e.message ?: "无法读取要复制的文件", failed = items.size - skipped, skipped = skipped)
        }
        val total = plan.filter { !it.isDir }.sumOf { it.size }.coerceAtLeast(1)
        var sent = 0L
        var error: String? = null
        val failedTops = mutableSetOf<String>()
        val completedTops = mutableSetOf<String>()
        val phoneRoot = if (to == ExplorerSide.PHONE) File(destPath).canonicalFile else null

        for (it in plan) {
            coroutineContext.ensureActive()
            if (bridgeScope != com.agclio.data.local.RustPublicServices.editorConnectionScope())
                return FsResult(false, destPath, "连接已切换，传输已停止。", failed = items.size)
            val target = "${destPath.trimEnd('/')}/${it.rel}"
            val top = it.rel.substringBefore('/')
            val overwrite = top in overwriteTops
            // A failed parent creation must not publish descendants into an
            // existing directory that the user did not choose to overwrite.
            if (top in failedTops) continue
            val ok: Boolean = if (to == ExplorerSide.PHONE) {
                val root = checkNotNull(phoneRoot)
                val localTarget = File(root, it.rel)
                if (localTarget.canonicalFile != localTarget || !localTarget.toPath().startsWith(root.toPath())) {
                    error = "目标路径包含符号链接，已跳过。"
                    false
                } else if (it.isDir) {
                    localTarget.mkdirs() || (overwrite && localTarget.isDirectory)
                } else {
                    val base = sent
                    val r = FileExplorerApi.downloadScoped(it.src, localTarget,
                        sourceMarker,
                        editorScope = bridgeScope, overwrite = overwrite) { d, _ ->
                        onProgress(((base + d).toFloat() / total).coerceIn(0f, 1f))
                    }
                    if (!r.ok) error = r.error
                    r.ok
                }
            } else {
                if (it.isDir) {
                    val parent = target.substringBeforeLast('/')
                    val r = FileExplorerApi.createScoped(parent, target.substringAfterLast('/'), true, bridgeScope, destMarker)
                    // already there (overwrite into an existing folder) is fine
                    r.ok || (overwrite && FileExplorerApi.listScoped(target, bridgeScope, destMarker).isSuccess)
                } else {
                    val f = File(it.src)
                    val base = sent
                    val r = FileExplorerApi.uploadScoped({ FileInputStream(f) }, f.length(), target, if (overwrite) "overwrite" else "fail", bridgeScope, destMarker) { d ->
                        onProgress(((base + d).toFloat() / total).coerceIn(0f, 1f))
                    }
                    if (!r.ok) error = r.error
                    r.ok
                }
            }
            if (!it.isDir) sent += it.size
            if (ok) { completedTops += top } else { failedTops += top }
            onProgress((sent.toFloat() / total).coerceIn(0f, 1f))
        }

        val completed = topNames.filterValues { it in completedTops && it !in failedTops }.keys.toSet()
        val failed = topNames.values.count { it in failedTops }
        return FsResult(failed == 0, destPath, error?.trim() ?: if (failed > 0) "部分文件复制失败。" else null, failed, completed.size, completedPaths = completed, skipped = skipped)
    }
}
