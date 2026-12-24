package ai.antigem.data.agent.acp

import android.content.Context
import ai.antigem.core.resources.R
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.GitHubNetworkHelper
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeLibc
import ai.antigem.data.local.SharedTools
import ai.antigem.data.local.ComponentTasks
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
import kotlinx.coroutines.flow.map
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
    private val mutableStates = MutableStateFlow<Map<String, AcpInstallState>>(emptyMap())
    private fun prefix(selection:AcpPreferences.RegistrySelection)="${selection.scope.length}:${selection.scope}:${selection.runtimeId.length}:${selection.runtimeId}:"
    private fun stateKey(selection:AcpPreferences.RegistrySelection,id:String)=prefix(selection)+id
    fun observe(context:Context,selection:AcpPreferences.RegistrySelection):kotlinx.coroutines.flow.Flow<Map<String,AcpInstallState>> {
        activeContext=context.applicationContext;val key=prefix(selection)
        return mutableStates.map{all->all.filterKeys{it.startsWith(key)}.mapKeys{it.key.removePrefix(key)}}
    }

    private val activeCalls = ConcurrentHashMap<String, Call>()

    fun install(context: Context, entry: AcpCatalogEntry) {
        val app = context.applicationContext
        activeContext=app
        val preferences = AcpPreferences.get(app)
        val selection = preferences.captureRegistrySelection()
        val key=stateKey(selection,entry.id)
        val taskId="acp-install:$key"
        ComponentTasks.start(taskId,exclusiveGroup="native-packages:${selection.runtimeId}",
            onStart={updateState(key){prev->AcpInstallState(running=true,phase=app.getString(R.string.acp_install_preparing),revision=prev.revision)}},
            onComplete={failure->activeCalls.remove(key);updateState(key){prev->when(failure){
                null->AcpInstallState(phase=app.getString(R.string.claude_settings_screen_installed),revision=prev.revision+1)
                is CancellationException->AcpInstallState(retryInstall=true,revision=prev.revision+1)
                else->AcpInstallState(error=failure.message?:"安装失败",retryInstall=true,revision=prev.revision+1)
            }}}){performInstall(app,entry,selection,key)}
    }

    @Volatile private var activeContext:Context?=null
    fun cancel(registryId:String){val app=activeContext?:return;val selection=AcpPreferences.get(app).captureRegistrySelection();val key=stateKey(selection,registryId);activeCalls.remove(key)?.cancel();ComponentTasks.cancel("acp-install:$key")}
    fun clearError(registryId:String){val app=activeContext?:return;val key=stateKey(AcpPreferences.get(app).captureRegistrySelection(),registryId);updateState(key){if(it.running)it else it.copy(error=null,retryInstall=false)}}

    fun uninstall(context: Context, provider: AcpProvider) {
        val app = context.applicationContext
        val preferences = AcpPreferences.get(app)
        val selection = preferences.captureRegistrySelection()
        val key=stateKey(selection,provider.registryId?:provider.id)
        activeContext=app
        val taskId="acp-install:$key"
        val started=ComponentTasks.start(taskId,exclusiveGroup="native-packages:${selection.runtimeId}",onStart={updateState(key){it.copy(running=true)}},onComplete={failure->if(failure!=null)updateState(key){it.copy(running=false,error=failure.message)}}) {
            try {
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
        if(!started)updateState(key){it.copy(error="已有目标环境的软件安装操作正在进行")}
    }

    private suspend fun performInstall(app: Context, entry: AcpCatalogEntry, selection: AcpPreferences.RegistrySelection, stateKey:String) {
        val prefs = AcpPreferences.get(app)
        prefs.requireRegistrySelection(selection, localOnly = true)
        prefs.refreshRegistry(selection = selection)
        prefs.requireRegistrySelection(selection, localOnly = true)
        val runtime = RuntimeEnvironments.current(app)
        if (!runtime.isInstalled || !runtime.supportsStdio) {
            throw IOException("当前 Linux 运行环境未就绪，请先在「系统与环境」中安装并启用本地 Linux 环境。")
        }

        val libc = runtime.capabilities.libc
        val binaries=org.json.JSONArray().apply{entry.binaries.forEach{dist->put(org.json.JSONObject().put("platform",dist.platform).put("archiveUrl",dist.archiveUrl))}}
        val route=SharedTools.selectAcpDistribution(app,runtime.capabilities.abi.orEmpty(),libc,binaries,entry.npx!=null,entry.uvx!=null)
        val chosenBinary=route.index?.let(entry.binaries::getOrNull)
        val safeVersion = entry.version.ifBlank { "latest" }.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val targetBucket = route.bucket
        val guestRootDir = AgentPersistentStorage.guestAcpToolsRoot(app, runtime).trimEnd('/')
        val guestBaseDir = "$guestRootDir/${entry.id}"
        val guestTargetDir = "$guestBaseDir/$targetBucket"
        val guestVersionDir = "$guestTargetDir/$safeVersion-${java.util.UUID.randomUUID()}"

        val installed:Pair<List<String>,Map<String,String>> = when(route.kind){
            "binary" -> installBinary(app,runtime,entry,stateKey,checkNotNull(chosenBinary),guestTargetDir,guestVersionDir)
            "npx" -> installNpx(app,runtime,entry,stateKey,checkNotNull(entry.npx),guestTargetDir,guestVersionDir)
            "uvx" -> installUvx(app,runtime,entry,stateKey,checkNotNull(entry.uvx),guestTargetDir,guestVersionDir)
            else -> error("Unknown native registry distribution receipt")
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

    private suspend fun installBinary(
        app: Context,
        runtime: RuntimeEnvironment,
        entry: AcpCatalogEntry,
        stateKey:String,
        dist: AcpBinaryDist,
        guestBaseDir: String,
        guestVersionDir: String,
    ): Pair<List<String>, Map<String, String>> {
        val archiveUrl = requireNotNull(dist.archiveUrl) { "缺少二进制下载地址" }
        val hostVersionDir = RuntimeEnvironments.guestHostFile(app, runtime, guestVersionDir)
            ?: throw IOException("无法映射当前 Linux 环境的安装目录。")
        check(!hostVersionDir.exists()){ "Native ACP install generation already exists" }
        if (!hostVersionDir.mkdirs() && !hostVersionDir.isDirectory) {
            throw IOException("无法创建安装目录：$guestVersionDir")
        }

        val ext = archiveExtension(archiveUrl)
        val archiveName = ".download$ext"
        val hostArchive = File(hostVersionDir, archiveName)
        val guestArchive = "$guestVersionDir/$archiveName"

        try {
            downloadWithProgress(app, stateKey, archiveUrl, hostArchive, dist.sha256)

            updateState(stateKey) { prev ->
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
        stateKey:String,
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

        updateState(stateKey) { prev ->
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
                updateState(stateKey) { prev ->
                    if (prev.running) prev.copy(phase = trimmed.take(64)) else prev
                }
            }
        }
        if (result.exitCode != 0) {
            val detail = result.output.trim().lines().lastOrNull { it.isNotBlank() }.orEmpty()
            throw IOException("npm 安装失败（退出码 ${result.exitCode}）：${detail.ifBlank { dist.packageSpec }}")
        }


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
        stateKey:String,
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
            updateState(stateKey) { prev ->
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
                    updateState(stateKey) { prev ->
                        if (prev.running) prev.copy(phase = trimmed.take(64)) else prev
                    }
                }
            }
            if (result.exitCode != 0) {
                val detail = result.output.trim().lines().lastOrNull { it.isNotBlank() }.orEmpty()
                throw IOException("uv 安装失败（退出码 ${result.exitCode}）：${detail.ifBlank { dist.packageSpec }}")
            }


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
