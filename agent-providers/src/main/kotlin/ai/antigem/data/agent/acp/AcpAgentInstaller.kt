package ai.antigem.data.agent.acp

import android.content.Context
import ai.antigem.core.resources.R
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.GitHubNetworkHelper
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeLibc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

data class AcpInstallState(
    val running: Boolean = false,
    val phase: String = "",
    val downloadedBytes: Long? = null,
    val totalBytes: Long? = null,
    val extracting: Boolean = false,
    val error: String? = null,
    val retryInstall: Boolean = false,
    val revision: Int = 0,
)

/**
 * One-click installer & manager for official ACP Registry agents inside the active Linux runtime.
 * Supports prebuilt ARM64 binaries (with SHA-256 verification and archive extraction), npm/npx packages,
 * and uv/uvx Python tools, mirroring the SharedTools UX model.
 */
object AcpAgentInstaller {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableStates = MutableStateFlow<Map<String, AcpInstallState>>(emptyMap())
    val states: StateFlow<Map<String, AcpInstallState>> = mutableStates.asStateFlow()

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeCalls = ConcurrentHashMap<String, Call>()

    fun install(context: Context, entry: AcpCatalogEntry) {
        val app = context.applicationContext
        if (activeJobs[entry.id]?.isActive == true) return
        val preferences = AcpPreferences.get(app)
        val selection = preferences.captureRegistrySelection()
        val job = scope.launch {
            updateState(entry.id) { prev ->
                AcpInstallState(
                    running = true,
                    phase = app.getString(R.string.acp_install_preparing),
                    revision = prev.revision,
                )
            }
            try {
                performInstall(app, entry, selection)
                updateState(entry.id) { prev ->
                    AcpInstallState(
                        running = false,
                        phase = app.getString(R.string.claude_settings_screen_installed),
                        revision = prev.revision + 1,
                    )
                }
            } catch (cancelled: CancellationException) {
                updateState(entry.id) { prev ->
                    AcpInstallState(
                        running = false,
                        phase = "",
                        retryInstall = true,
                        revision = prev.revision + 1,
                    )
                }
                throw cancelled
            } catch (failure: Exception) {
                updateState(entry.id) { prev ->
                    AcpInstallState(
                        running = false,
                        phase = "",
                        error = failure.message ?: "安装失败",
                        retryInstall = true,
                        revision = prev.revision + 1,
                    )
                }
            } finally {
                activeCalls.remove(entry.id)
                activeJobs.remove(entry.id)
            }
        }
        activeJobs[entry.id] = job
    }

    fun cancel(registryId: String) {
        activeCalls.remove(registryId)?.cancel()
        activeJobs.remove(registryId)?.cancel()
    }

    fun clearError(registryId: String) {
        updateState(registryId) { prev ->
            if (prev.running) prev else prev.copy(error = null, retryInstall = false)
        }
    }

    fun uninstall(context: Context, provider: AcpProvider) {
        val app = context.applicationContext
        val key = provider.registryId ?: provider.id
        val preferences = AcpPreferences.get(app)
        val selection = preferences.captureRegistrySelection()
        val prior = activeJobs[key]
        cancel(key)
        scope.launch {
            try {
                prior?.join()
                val installDir = provider.managedInstallDir
                preferences.requireRegistrySelection(selection, localOnly = !installDir.isNullOrBlank())
                if (!installDir.isNullOrBlank()) {
                    check(isManagedInstallPath(installDir)) { "ACP 安装目录无法确认。" }
                    check(provider.detectedRuntimeId == null || provider.detectedRuntimeId == selection.runtimeId) {
                        "ACP 安装目录属于另一运行环境。"
                    }
                    val runtime = RuntimeEnvironments.current(app)
                    val hostDir = resolveManagedHostDir(app, runtime, installDir)
                    val removed = when {
                        hostDir != null -> !hostDir.exists() || hostDir.deleteRecursively()
                        runtime.isInstalled && runtime.supportsStdio ->
                            runtime.executeArgv(listOf("rm", "-rf", installDir), timeoutSeconds = 30).exitCode == 0
                        else -> false
                    }
                    if (!removed) throw IOException(app.getString(R.string.agclio_acp_uninstall_incomplete))
                }
                preferences.requireRegistrySelection(selection, localOnly = !installDir.isNullOrBlank())
                preferences.remove(provider.id, selection)
                updateState(key) { prev -> AcpInstallState(running = false, revision = prev.revision + 1) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                updateState(key) { prev -> AcpInstallState(error = failure.message ?: app.getString(R.string.agclio_acp_uninstall_incomplete), revision = prev.revision + 1) }
            }
        }
    }

    private suspend fun performInstall(app: Context, entry: AcpCatalogEntry, selection: AcpPreferences.RegistrySelection) {
        val prefs = AcpPreferences.get(app)
        prefs.requireRegistrySelection(selection, localOnly = true)
        prefs.refreshRegistry(selection = selection)
        prefs.requireRegistrySelection(selection, localOnly = true)
        val runtime = RuntimeEnvironments.current(app)
        if (!runtime.isInstalled || !runtime.supportsStdio) {
            throw IOException("当前 Linux 运行环境未就绪，请先在「系统与环境」中安装并启用本地 Linux 环境。")
        }

        val libc = runtime.capabilities.libc
        val chosenBinary = selectBinary(entry, libc)
        val useBinaryFirst = when {
            chosenBinary == null -> false
            libc == RuntimeLibc.MUSL && chosenBinary.platform == "linux-aarch64" && (entry.npx != null || entry.uvx != null) -> false
            else -> true
        }

        val safeVersion = entry.version.ifBlank { "latest" }.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val targetBucket = resolveTargetBucket(entry, libc, chosenBinary, useBinaryFirst)
            ?: throw IOException("${entry.name} 暂未提供 ARM64 Linux 或 npx/uvx 分发包。")
        val guestRootDir = AgentPersistentStorage.guestAcpToolsRoot(app, runtime).trimEnd('/')
        val guestBaseDir = "$guestRootDir/${entry.id}"
        val guestTargetDir = "$guestBaseDir/$targetBucket"
        val guestVersionDir = "$guestTargetDir/$safeVersion"

        val installed: Pair<List<String>, Map<String, String>> = when {
            useBinaryFirst && chosenBinary != null ->
                installBinary(app, runtime, entry, chosenBinary, guestTargetDir, guestVersionDir)
            entry.npx != null ->
                installNpx(app, runtime, entry, entry.npx, guestTargetDir, guestVersionDir)
            entry.uvx != null ->
                installUvx(app, runtime, entry, entry.uvx, guestTargetDir, guestVersionDir)
            chosenBinary != null ->
                installBinary(app, runtime, entry, chosenBinary, guestTargetDir, guestVersionDir)
            else ->
                throw IOException("${entry.name} 暂未提供 ARM64 Linux 或 npx/uvx 分发包。")
        }

        prefs.requireRegistrySelection(selection, localOnly = true)
        val existing = prefs.refreshRegistry(selection = selection).firstOrNull {
            it.registryId == entry.id && (it.detectedRuntimeId == null || it.detectedRuntimeId == runtime.id)
        }
        val mergedEnv = (existing?.environment.orEmpty()) + installed.second
        val provider = AcpProvider(
            id = existing?.id ?: AcpPreferences.newId(),
            name = entry.name,
            command = installed.first,
            directory = existing?.directory.orEmpty(),
            environment = mergedEnv,
            mcpServers = existing?.mcpServers ?: kotlinx.serialization.json.JsonArray(emptyList()),
            enabled = existing?.enabled ?: true,
            registryId = entry.id,
            usesAgyAccount = false,
            iconUrl = entry.iconUrl ?: existing?.iconUrl,
            version = entry.version.ifBlank { null },
            managedInstallDir = guestBaseDir,
            detectedRuntimeId = runtime.id,
        )
        prefs.save(provider, selection)
    }

    private fun selectBinary(entry: AcpCatalogEntry, libc: RuntimeLibc): AcpBinaryDist? {
        val downloadable = entry.binaries.filter { !it.archiveUrl.isNullOrBlank() }
        if (downloadable.isEmpty()) return null
        val preferredOrder = if (libc == RuntimeLibc.MUSL) {
            listOf("linux-aarch64-musl", "linux-aarch64")
        } else {
            listOf("linux-aarch64", "linux-aarch64-musl")
        }
        for (platform in preferredOrder) {
            downloadable.firstOrNull { it.platform == platform }?.let { return it }
        }
        return downloadable.first()
    }

    private suspend fun installBinary(
        app: Context,
        runtime: RuntimeEnvironment,
        entry: AcpCatalogEntry,
        dist: AcpBinaryDist,
        guestBaseDir: String,
        guestVersionDir: String,
    ): Pair<List<String>, Map<String, String>> {
        val archiveUrl = requireNotNull(dist.archiveUrl) { "缺少二进制下载地址" }
        val hostVersionDir = RuntimeEnvironments.guestHostFile(app, runtime, guestVersionDir)
            ?: throw IOException("无法映射当前 Linux 环境的安装目录。")
        if (hostVersionDir.exists()) hostVersionDir.deleteRecursively()
        if (!hostVersionDir.mkdirs() && !hostVersionDir.isDirectory) {
            throw IOException("无法创建安装目录：$guestVersionDir")
        }

        val ext = archiveExtension(archiveUrl)
        val archiveName = ".download$ext"
        val hostArchive = File(hostVersionDir, archiveName)
        val guestArchive = "$guestVersionDir/$archiveName"

        try {
            downloadWithProgress(app, entry.id, archiveUrl, hostArchive, dist.sha256)

            updateState(entry.id) { prev ->
                prev.copy(phase = app.getString(R.string.acp_install_extracting), extracting = true)
            }

            when (ext) {
                ".zip" -> extractZip(hostArchive, hostVersionDir)
                ".tar.gz", ".tgz" -> runExtractCmd(runtime, listOf("tar", "-xzf", guestArchive, "-C", guestVersionDir))
                ".tar.bz2", ".tbz2" -> runExtractCmd(runtime, listOf("tar", "-xjf", guestArchive, "-C", guestVersionDir))
                ".tar.xz", ".txz" -> runExtractCmd(runtime, listOf("tar", "-xJf", guestArchive, "-C", guestVersionDir))
                ".bz2" -> {
                    val targetName = dist.cmd.substringAfterLast('/')
                    val guestTarget = "$guestVersionDir/$targetName"
                    runExtractCmd(
                        runtime,
                        listOf("/bin/sh", "-c", "bzip2 -dc \"\$1\" > \"\$2\"", "_", guestArchive, guestTarget)
                    )
                }
                else -> {
                    val targetFile = File(hostVersionDir, dist.cmd)
                    targetFile.parentFile?.mkdirs()
                    if (!hostArchive.renameTo(targetFile)) {
                        hostArchive.copyTo(targetFile, overwrite = true)
                    }
                }
            }
            hostArchive.delete()

            val resolvedHostBin = locateExtractedExecutable(hostVersionDir, dist.cmd)
                ?: throw IOException("解压完成，但未找到可执行文件：${dist.cmd}")
            resolvedHostBin.setExecutable(true, false)

            val relPath = resolvedHostBin.relativeTo(hostVersionDir).path.replace(File.separatorChar, '/')
            val guestBinPath = "$guestVersionDir/$relPath"
            runCatching {
                runtime.executeArgv(listOf("chmod", "+x", guestBinPath), timeoutSeconds = 20)
            }

            cleanupOldVersions(app, runtime, guestBaseDir, hostVersionDir.name)
            return (listOf(guestBinPath) + dist.args) to dist.env
        } catch (e: Exception) {
            runCatching { hostArchive.delete() }
            throw e
        }
    }

    private suspend fun installNpx(
        app: Context,
        runtime: RuntimeEnvironment,
        entry: AcpCatalogEntry,
        dist: AcpPackageDist,
        guestBaseDir: String,
        guestVersionDir: String,
    ): Pair<List<String>, Map<String, String>> {
        val npmBin = runCatching { runtime.resolveExecutable("npm", runtime.homePath) }.getOrNull()
        val npxBin = runCatching { runtime.resolveExecutable("npx", runtime.homePath) }.getOrNull()
        if (npmBin == null || npxBin == null) {
            throw IOException("当前 Linux 环境未安装 Node.js / npm，请先在「共享工具」中安装 Node.js 后重试。")
        }

        val hostVersionDir = RuntimeEnvironments.guestHostFile(app, runtime, guestVersionDir)
        hostVersionDir?.mkdirs()
        runtime.executeArgv(listOf("mkdir", "-p", guestVersionDir), timeoutSeconds = 20)

        updateState(entry.id) { prev ->
            prev.copy(phase = app.getString(R.string.acp_install_npm, dist.packageSpec), extracting = false)
        }

        val result = runtime.executeArgvLive(
            argv = listOf(
                npmBin, "install",
                "--prefix", guestVersionDir,
                "--no-audit", "--no-fund",
                dist.packageSpec,
            ),
            workingDir = guestVersionDir,
            environment = dist.env,
        ) { line ->
            val trimmed = line.trim()
            if (trimmed.isNotEmpty()) {
                updateState(entry.id) { prev ->
                    if (prev.running) prev.copy(phase = trimmed.take(64)) else prev
                }
            }
        }
        if (result.exitCode != 0) {
            val detail = result.output.trim().lines().lastOrNull { it.isNotBlank() }.orEmpty()
            throw IOException("npm 安装失败（退出码 ${result.exitCode}）：${detail.ifBlank { dist.packageSpec }}")
        }

        cleanupOldVersions(app, runtime, guestBaseDir, File(guestVersionDir).name)

        val resolvedBin = hostVersionDir?.let { findNpmBin(it, dist.packageSpec) }
        val command = if (resolvedBin != null) {
            listOf("$guestVersionDir/node_modules/.bin/$resolvedBin") + dist.args
        } else {
            listOf("npx", "--prefix", guestVersionDir, "-y", dist.packageSpec) + dist.args
        }
        return command to dist.env
    }

    private suspend fun installUvx(
        app: Context,
        runtime: RuntimeEnvironment,
        entry: AcpCatalogEntry,
        dist: AcpPackageDist,
        guestBaseDir: String,
        guestVersionDir: String,
    ): Pair<List<String>, Map<String, String>> {
        val uvBin = runCatching { runtime.resolveExecutable("uv", runtime.homePath) }.getOrNull()
        val uvxBin = runCatching { runtime.resolveExecutable("uvx", runtime.homePath) }.getOrNull()
        if (uvBin == null && uvxBin == null) {
            throw IOException("当前 Linux 环境未安装 uv，请先在「共享工具」中安装 uv 后重试。")
        }

        val hostVersionDir = RuntimeEnvironments.guestHostFile(app, runtime, guestVersionDir)
        val guestToolsDir = "$guestVersionDir/tools"
        val guestBinDir = "$guestVersionDir/bin"
        runtime.executeArgv(listOf("mkdir", "-p", guestToolsDir, guestBinDir), timeoutSeconds = 20)

        if (uvBin != null) {
            updateState(entry.id) { prev ->
                prev.copy(phase = app.getString(R.string.acp_install_uv, dist.packageSpec))
            }
            val uvEnv = dist.env + mapOf(
                "UV_TOOL_DIR" to guestToolsDir,
                "UV_TOOL_BIN_DIR" to guestBinDir,
            )
            val result = runtime.executeArgvLive(
                argv = listOf(uvBin, "tool", "install", "--force", dist.packageSpec),
                workingDir = guestVersionDir,
                environment = uvEnv,
            ) { line ->
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    updateState(entry.id) { prev ->
                        if (prev.running) prev.copy(phase = trimmed.take(64)) else prev
                    }
                }
            }
            if (result.exitCode != 0) {
                val detail = result.output.trim().lines().lastOrNull { it.isNotBlank() }.orEmpty()
                throw IOException("uv 安装失败（退出码 ${result.exitCode}）：${detail.ifBlank { dist.packageSpec }}")
            }
            cleanupOldVersions(app, runtime, guestBaseDir, File(guestVersionDir).name)

            val hostBinDir = hostVersionDir?.let { File(it, "bin") }
            val resolvedBin = hostBinDir?.let { findSingleOrMatchingBin(it, dist.packageSpec) }
            if (resolvedBin != null) {
                return (listOf("$guestBinDir/$resolvedBin") + dist.args) to dist.env
            }
        }
        return (listOf("uvx", dist.packageSpec) + dist.args) to dist.env
    }

    private suspend fun downloadWithProgress(
        app: Context,
        registryId: String,
        url: String,
        target: File,
        expectedSha256: String?,
    ) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Agclio-Android")
            .build()
        val call = GitHubNetworkHelper.downloadClient.newCall(req)
        activeCalls[registryId] = call
        call.execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("下载失败（HTTP ${resp.code}）")
            }
            val body = resp.body ?: throw IOException("下载响应为空")
            val total = body.contentLength().takeIf { it > 0L }
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastEmit = 0L

            updateState(registryId) { prev ->
                prev.copy(phase = app.getString(R.string.acp_install_downloading), downloadedBytes = 0L, totalBytes = total, extracting = false)
            }

            body.byteStream().use { input ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 120L || (total != null && downloaded >= total)) {
                            lastEmit = now
                            updateState(registryId) { prev ->
                                prev.copy(downloadedBytes = downloaded, totalBytes = total)
                            }
                        }
                    }
                }
            }

            if (!expectedSha256.isNullOrBlank()) {
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(expectedSha256, ignoreCase = true)) {
                    target.delete()
                    throw IOException("文件 SHA-256 校验失败，请重试下载。")
                }
            }
        }
    }

    private suspend fun runExtractCmd(runtime: RuntimeEnvironment, argv: List<String>) {
        val res = runtime.executeArgv(argv, timeoutSeconds = 180)
        if (res.exitCode != 0) {
            val detail = res.output.trim().lines().lastOrNull { it.isNotBlank() }.orEmpty()
            throw IOException("解压失败：${detail.ifBlank { "退出码 ${res.exitCode}" }}")
        }
    }

    private fun extractZip(archive: File, destDir: File) {
        val canonicalDest = destDir.canonicalPath + File.separator
        ZipInputStream(BufferedInputStream(FileInputStream(archive))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = File(destDir, entry.name)
                val canonicalOut = outFile.canonicalPath
                if (!canonicalOut.startsWith(canonicalDest)) {
                    throw IOException("压缩包路径异常：${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun locateExtractedExecutable(root: File, relativeCmd: String): File? {
        val exact = File(root, relativeCmd)
        if (exact.isFile) return exact
        val baseName = relativeCmd.substringAfterLast('/')
        val direct = File(root, baseName)
        if (direct.isFile) return direct
        return root.walkTopDown()
            .maxDepth(3)
            .firstOrNull { it.isFile && it.name == baseName }
    }

    private fun findNpmBin(versionDir: File, packageSpec: String): String? {
        val binDir = File(versionDir, "node_modules/.bin")
        return findSingleOrMatchingBin(binDir, packageSpec)
    }

    private fun findSingleOrMatchingBin(binDir: File, packageSpec: String): String? {
        if (!binDir.isDirectory) return null
        val entries = binDir.listFiles()
            ?.filter { !it.name.startsWith(".") && (it.isFile || java.nio.file.Files.isSymbolicLink(it.toPath())) }
            .orEmpty()
        if (entries.isEmpty()) return null
        if (entries.size == 1) return entries.single().name
        val cleanPkg = packageSpec.substringAfterLast('/')
            .substringBefore('@')
            .substringBefore("==")
            .lowercase()
        return entries.firstOrNull { it.name.lowercase() == cleanPkg }?.name
            ?: entries.firstOrNull { it.name.lowercase().contains("acp") }?.name
            ?: entries.first().name
    }

    private fun cleanupOldVersions(app: Context, runtime: RuntimeEnvironment, guestBaseDir: String, keepName: String) {
        val hostBase = RuntimeEnvironments.guestHostFile(app, runtime, guestBaseDir) ?: return
        hostBase.listFiles()?.forEach { child ->
            if (child.name != keepName) {
                runCatching { child.deleteRecursively() }
            }
        }
    }

    private fun archiveExtension(url: String): String {
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            clean.endsWith(".tar.gz") -> ".tar.gz"
            clean.endsWith(".tgz") -> ".tgz"
            clean.endsWith(".tar.bz2") -> ".tar.bz2"
            clean.endsWith(".tbz2") -> ".tbz2"
            clean.endsWith(".tar.xz") -> ".tar.xz"
            clean.endsWith(".txz") -> ".tar.xz"
            clean.endsWith(".zip") -> ".zip"
            clean.endsWith(".bz2") -> ".bz2"
            else -> ".bin"
        }
    }

    internal fun resolveTargetBucket(
        entry: AcpCatalogEntry,
        libc: RuntimeLibc,
        chosenBinary: AcpBinaryDist? = selectBinary(entry, libc),
        useBinaryFirst: Boolean = when {
            chosenBinary == null -> false
            libc == RuntimeLibc.MUSL && chosenBinary.platform == "linux-aarch64" && (entry.npx != null || entry.uvx != null) -> false
            else -> true
        },
    ): String? = when {
        useBinaryFirst && chosenBinary != null -> chosenBinary.platform
        entry.npx != null -> "npx"
        entry.uvx != null -> "uvx-${libc.name.lowercase()}"
        chosenBinary != null -> chosenBinary.platform
        else -> null
    }

    internal fun isManagedInstallPath(path: String): Boolean {
        val trimmed = path.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("/")) return false
        val segments = trimmed.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == "." || it == ".." }) return false
        val acpToolsIdx = segments.indexOf(AgentPersistentStorage.ACP_TOOLS_DIR_NAME)
        if (acpToolsIdx >= 1 && segments[acpToolsIdx - 1] == AgentPersistentStorage.HOST_DIR_NAME && acpToolsIdx < segments.lastIndex) {
            return true
        }
        val legacyIdx = segments.indexOf(".agclio")
        return legacyIdx >= 0 && legacyIdx + 2 <= segments.lastIndex && segments[legacyIdx + 1] == "acp"
    }

    private fun resolveManagedHostDir(app: Context, runtime: RuntimeEnvironment, installDir: String): File? {
        val guestSharedPrefix = "${AgentPersistentStorage.GUEST_AGENT_DATA}/${AgentPersistentStorage.ACP_TOOLS_DIR_NAME}/"
        if (installDir.startsWith(guestSharedPrefix)) {
            val hostRoot = AgentPersistentStorage.hostAcpToolsRoot(app).canonicalFile
            val rel = installDir.removePrefix(guestSharedPrefix).trimStart('/')
            if (rel.isEmpty()) return null
            val target = File(hostRoot, rel).canonicalFile
            return target.takeIf { it.path.startsWith(hostRoot.path + File.separator) }
        }
        return RuntimeEnvironments.guestHostFile(app, runtime, installDir)
    }

    private fun updateState(id: String, transform: (AcpInstallState) -> AcpInstallState) {
        mutableStates.update { current ->
            current + (id to transform(current[id] ?: AcpInstallState()))
        }
    }
}
