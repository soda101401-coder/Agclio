package ai.antigem.data.files

import android.content.Context
import android.os.Environment
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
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
    suspend fun transfer(sources: List<String>, targetDir: String, move: Boolean, conflict: ConflictPolicy): FsResult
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
    override suspend fun transfer(sources: List<String>, targetDir: String, move: Boolean, conflict: ConflictPolicy) =
        FileExplorerApi.transfer(sources, targetDir, move, conflict)
    override suspend fun delete(paths: List<String>) = FileExplorerApi.delete(paths)
    override suspend fun compress(sources: List<String>, target: String) = FileExplorerApi.compress(sources, target)
    override suspend fun extract(path: String, targetDir: String?) = FileExplorerApi.extract(path, targetDir)
    override suspend fun archiveEntries(path: String) = FileExplorerApi.archiveEntries(path)
    override suspend fun search(dir: String, query: String, includeHidden: Boolean) = FileExplorerApi.search(dir, query, includeHidden)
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

    private fun entryOf(f: File): ExplorerEntry {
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
            mode = (if (isDir) "d" else "-") + (if (f.canRead()) "r" else "-") + (if (f.canWrite()) "w" else "-"),
            childCount = if (isDir) (f.list()?.size ?: 0).coerceAtMost(1001) else 0
        )
    }

    private fun noAccess(f: File): String {
        val ctx = appContext
        val allowed = ctx != null && ai.antigem.data.local.TermuxStorageSetupManager.hasStoragePermission(ctx)
        return if (!allowed && f.absolutePath.startsWith("/storage")) "请允许 AntiGem 访问此手机的存储空间，才能查看这些文件。"
        else "无法打开 ${f.absolutePath}"
    }

    override suspend fun list(dir: String): Result<ExplorerListing> = withContext(Dispatchers.IO) {
        val d = resolve(dir)
        if (!d.isDirectory) return@withContext Result.failure(Exception(if (d.exists()) "${d.name} 不是文件夹" else "${d.absolutePath} 不存在"))
        val files = d.listFiles() ?: return@withContext Result.failure(Exception(noAccess(d)))
        Result.success(ExplorerListing(d.absolutePath, d.parent ?: "/", home, files.map(::entryOf)))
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
        appContext?.let { add("Agclio 主目录", File(ai.antigem.data.local.RuntimeEnvironments.appRuntime(it).homePath), "home") }
        home to out
    }

    override suspend fun stat(path: String): Result<ExplorerStat> = withContext(Dispatchers.IO) {
        val f = resolve(path)
        if (!f.exists()) return@withContext Result.failure(Exception("${f.absolutePath} 不存在"))
        var files = 0
        var dirs = 0
        var size = if (f.isDirectory) 0L else f.length()
        var partial = false
        if (f.isDirectory) {
            for (c in f.walkTopDown().drop(1)) {
                if (files + dirs > 20_000) { partial = true; break }
                if (c.isDirectory) dirs++ else { files++; size += c.length() }
            }
        }
        val mime = if (f.isDirectory) "inode/directory" else FileKinds.mimeOf(f.name)
        Result.success(
            ExplorerStat(
                name = f.name, path = f.absolutePath, isDir = f.isDirectory, size = size, modTime = f.lastModified(),
                mode = entryOf(f).mode, modeOctal = "", symlinkTarget = runCatching { if (f.canonicalPath != f.absolutePath) f.canonicalPath else "" }.getOrDefault(""),
                mime = mime, readable = f.canRead(), writable = f.canWrite(), executable = f.canExecute(),
                files = files, dirs = dirs, partial = partial
            )
        )
    }

    override suspend fun create(dir: String, name: String, isDir: Boolean): FsResult = withContext(Dispatchers.IO) {
        if (name.isBlank() || name.contains('/')) return@withContext FsResult(false, error = "名称无效")
        val f = File(resolve(dir), name)
        if (f.exists()) return@withContext FsResult(false, error = "“$name”已存在")
        val ok = runCatching { if (isDir) f.mkdirs() else f.createNewFile() }.getOrDefault(false)
        if (ok) FsResult(true, f.absolutePath) else FsResult(false, error = noAccess(f.parentFile ?: f))
    }

    override suspend fun rename(path: String, newName: String): FsResult = withContext(Dispatchers.IO) {
        if (newName.isBlank() || newName.contains('/')) return@withContext FsResult(false, error = "名称无效")
        val f = resolve(path)
        val to = File(f.parentFile, newName)
        if (to.exists()) return@withContext FsResult(false, error = "“$newName”已存在")
        if (f.renameTo(to)) FsResult(true, to.absolutePath) else FsResult(false, error = "无法重命名 ${f.name}")
    }

    override suspend fun transfer(sources: List<String>, targetDir: String, move: Boolean, conflict: ConflictPolicy): FsResult = withContext(Dispatchers.IO) {
        val dest = resolve(targetDir)
        var done = 0
        var failed = 0
        var error: String? = null
        for (s in sources) {
            coroutineContext.ensureActive()
            val src = resolve(s)
            var to = File(dest, src.name)
            if (to.absolutePath == src.absolutePath) {
                if (move) { done++; continue }
                to = uniqueFile(dest, src.name) // duplicate next to itself
            } else if (to.exists()) {
                when (conflict) {
                    ConflictPolicy.SKIP -> { done++; continue }
                    ConflictPolicy.RENAME -> to = uniqueFile(dest, src.name)
                    ConflictPolicy.OVERWRITE -> {}
                }
            }
            if (src.isDirectory && to.absolutePath.startsWith(src.absolutePath + "/")) { failed++; error = "无法将文件夹复制到其自身内部"; continue }
            val ok = runCatching {
                // Never retire a live source tree after an unverified copy.
                if (move) {
                    if (src.renameTo(to)) true else {
                        error = "无法原子移动 " + src.name + "，源文件已保留；请先复制并核对，再删除源文件。"
                        false
                    }
                } else {
                    if (to.exists() && src.isDirectory != to.isDirectory)
                        throw java.io.IOException("源与目标类型不一致，未覆盖目标。")
                    src.copyRecursively(to, overwrite = conflict == ConflictPolicy.OVERWRITE)
                }
            }.getOrElse { e -> error = e.message; false }
            if (ok) done++ else { failed++; if (error == null) error = "无法${if (move) "移动" else "复制"} ${src.name}" }
        }
        FsResult(failed == 0, dest.absolutePath, error, failed, done)
    }

    override suspend fun delete(paths: List<String>): FsResult = withContext(Dispatchers.IO) {
        var done = 0
        var failed = 0
        val completed = mutableSetOf<String>()
        for (p in paths) {
            coroutineContext.ensureActive()
            if (resolve(p).deleteRecursively()) { done++; completed += p } else failed++
        }
        FsResult(failed == 0, error = if (failed > 0) "无法删除 $failed 项" else null, failed = failed, count = done, completedPaths = completed)
    }

    override suspend fun compress(sources: List<String>, target: String): FsResult = withContext(Dispatchers.IO) {
        val out = uniqueFile(resolve(target).parentFile ?: File(home), resolve(target).name)
        var count = 0
        runCatching {
            ZipOutputStream(out.outputStream().buffered()).use { zip ->
                for (s in sources) {
                    val root = resolve(s)
                    for (f in root.walkTopDown()) {
                        coroutineContext.ensureActive()
                        val rel = root.name + f.absolutePath.removePrefix(root.absolutePath).let { if (f.isDirectory) "$it/" else it }
                        zip.putNextEntry(ZipEntry(rel))
                        if (f.isFile) { FileInputStream(f).use { it.copyTo(zip) }; count++ }
                        zip.closeEntry()
                    }
                }
            }
            FsResult(true, out.absolutePath, count = count)
        }.getOrElse { e -> out.delete(); FsResult(false, error = e.message ?: "压缩失败") }
    }

    override suspend fun extract(path: String, targetDir: String?): FsResult = withContext(Dispatchers.IO) {
        val zipFile = resolve(path)
        if (!zipFile.name.endsWith(".zip", true)) return@withContext FsResult(false, error = "在本机存储上只能解压 ZIP 文件")
        val base = targetDir?.let(::resolve) ?: uniqueFile(zipFile.parentFile ?: File(home), zipFile.nameWithoutExtension)
        var count = 0
        runCatching {
            ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    coroutineContext.ensureActive()
                    val f = File(base, e.name)
                    // never write outside the target folder ("zip slip")
                    if (!f.canonicalPath.startsWith(base.canonicalPath + File.separator) && f.canonicalPath != base.canonicalPath) continue
                    if (e.isDirectory) f.mkdirs() else { f.parentFile?.mkdirs(); f.outputStream().use { zip.copyTo(it) }; count++ }
                }
            }
            FsResult(true, base.absolutePath, count = count)
        }.getOrElse { e -> FsResult(false, error = e.message ?: "解压失败") }
    }

    override suspend fun archiveEntries(path: String): Result<Pair<List<ArchiveEntry>, Boolean>> = withContext(Dispatchers.IO) {
        val f = resolve(path)
        if (!f.name.endsWith(".zip", true)) return@withContext Result.failure(Exception("这台手机的存储上只能查看 ZIP 压缩包的内容"))
        runCatching {
            val out = mutableListOf<ArchiveEntry>()
            var more = false
            ZipInputStream(f.inputStream().buffered()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    if (out.size >= 500) { more = true; break }
                    out += ArchiveEntry(e.name, e.size.coerceAtLeast(0), e.isDirectory)
                }
            }
            out.toList() to more
        }
    }

    override suspend fun search(dir: String, query: String, includeHidden: Boolean): Result<Pair<List<ExplorerEntry>, Boolean>> = withContext(Dispatchers.IO) {
        val root = resolve(dir)
        val q = query.trim()
        val hits = mutableListOf<ExplorerEntry>()
        var truncated = false
        runCatching {
            val all = root.walkTopDown().onEnter { d -> d == root || includeHidden || !d.name.startsWith(".") }.drop(1)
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
 * bridge's raw download and upload, folders are walked. A move deletes the original only after its copy worked.
 */
object CrossTransfer {

    private data class Item(val src: String, val rel: String, val isDir: Boolean, val size: Long)

    private fun validName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && '/' !in name && '\\' !in name && '\u0000' !in name

    /** Every file and folder below the selected [roots] on [side], with their path relative to the target. */
    private suspend fun plan(side: ExplorerSide, roots: List<ExplorerEntry>, topNames: Map<String, String>): List<Item> {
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
            val listing = ExplorerSource.of(side).list(path).getOrThrow()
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
        onProgress: (Float) -> Unit
    ): FsResult {
        // Cross-device protocols do not expose transactional source deletion.
        if (move) return FsResult(false, error = "跨设备移动无法安全验证源文件，请先复制并核对，再删除源文件。", failed = items.size)
        val bridgeScope = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
        val to = if (from == ExplorerSide.PHONE) ExplorerSide.BRIDGE else ExplorerSide.PHONE
        val destMarker = if (to == ExplorerSide.BRIDGE) ai.antigem.data.local.RustPublicServices.homeMutationMarker(listOf(destDir)) else null
        val existing = (if (to == ExplorerSide.BRIDGE) FileExplorerApi.listScoped(destDir, bridgeScope, destMarker)
            else PhoneSource.list(destDir)).getOrElse { return FsResult(false, error = it.message ?: "无法打开目标文件夹") }
        val destPath = existing.path
        val taken = existing.entries.map { it.name }.toMutableSet()
        // the name each selected item gets there
        val topNames = linkedMapOf<String, String>()
        for (e in items) {
            if (!validName(e.name) || e.symlink) return FsResult(false, error = "不支持跨设备传输符号链接或无效路径。", failed = items.size)
            val name = when {
                e.name !in taken -> e.name
                policy == ConflictPolicy.SKIP -> null
                policy == ConflictPolicy.OVERWRITE -> e.name
                else -> {
                    val stem = e.name.substringBeforeLast('.', e.name)
                    val ext = if (e.isDir) "" else e.name.substringAfterLast('.', "").let { if (it.isEmpty() || it == e.name) "" else ".$it" }
                    val base = if (e.isDir) e.name else stem
                    var i = 2
                    var n = "$base ($i)$ext"
                    while (n in taken) { i++; n = "$base ($i)$ext" }
                    n
                }
            } ?: continue
            if (name in topNames.values) return FsResult(false, error = "多个源文件映射到同一个目标名称。", failed = items.size)
            taken += name
            topNames[e.path] = name
        }
        val plan = try { plan(from, items, topNames) } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return FsResult(false, error = e.message ?: "无法读取要复制的文件")
        }
        val total = plan.filter { !it.isDir }.sumOf { it.size }.coerceAtLeast(1)
        var sent = 0L
        var error: String? = null
        val failedTops = mutableSetOf<String>()
        val completedTops = mutableSetOf<String>()
        val phoneRoot = if (to == ExplorerSide.PHONE) File(destPath).canonicalFile else null

        for (it in plan) {
            coroutineContext.ensureActive()
            if (bridgeScope != ai.antigem.data.local.RustPublicServices.editorConnectionScope())
                return FsResult(false, destPath, "连接已切换，传输已停止。", failed = items.size)
            val target = "${destPath.trimEnd('/')}/${it.rel}"
            val top = it.rel.substringBefore('/')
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
                    localTarget.mkdirs() || (policy == ConflictPolicy.OVERWRITE && localTarget.isDirectory)
                } else {
                    val base = sent
                    val r = FileExplorerApi.downloadScoped(it.src, localTarget,
                        ai.antigem.data.local.RustPublicServices.homeMutationMarker(listOf(it.src)),
                        editorScope = bridgeScope, overwrite = policy == ConflictPolicy.OVERWRITE) { d, _ ->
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
                    r.ok || (policy == ConflictPolicy.OVERWRITE && FileExplorerApi.listScoped(target, bridgeScope, destMarker).isSuccess)
                } else {
                    val f = File(it.src)
                    val base = sent
                    val r = FileExplorerApi.uploadScoped({ FileInputStream(f) }, f.length(), target, if (policy == ConflictPolicy.OVERWRITE) "overwrite" else "fail", bridgeScope, destMarker) { d ->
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
        return FsResult(failed == 0, destPath, error?.trim() ?: if (failed > 0) "部分文件复制失败。" else null, failed, completed.size, completedPaths = completed)
    }
}
