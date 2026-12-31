package com.agclio.data.agent.acp

import android.content.Context
import com.agclio.core.resources.R
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.ProviderInventoryReceipt
import com.agclio.data.local.GitHubNetworkHelper
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.SharedTools
import com.agclio.data.local.ComponentTasks
import com.agclio.domain.util.toHexString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import okhttp3.Call
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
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

    fun install(context: Context, entry: AcpCatalogEntry, force: Boolean = false) {
        val app = context.applicationContext
        activeContext=app
        val preferences = AcpPreferences.get(app)
        val selection = preferences.captureRegistrySelection()
        val key=stateKey(selection,entry.id)
        val taskId="acp-install:$key"
        val started = ComponentTasks.start(taskId,exclusiveGroup="native-packages:${selection.runtimeId}",
            onStart={updateState(key){prev->AcpInstallState(running=true,phase=app.getString(R.string.acp_install_preparing),revision=prev.revision)}},
            onComplete={failure->activeCalls.remove(key);updateState(key){prev->when(failure){
                null->AcpInstallState(phase=app.getString(R.string.claude_settings_screen_installed),revision=prev.revision+1)
                is CancellationException->AcpInstallState(retryInstall=true,revision=prev.revision+1)
                else->AcpInstallState(error=failure.message?:"安装失败",retryInstall=true,revision=prev.revision+1)
            }}}){performInstall(app,entry,selection,key,force)}
        if(!started)updateState(key){if(it.running)it else it.copy(error="当前安装任务未启动，请稍后重试。",retryInstall=true)}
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
                    withSelectedInstallationRuntime(app, preferences, selection) { runtime ->
                        check(isManagedInstallPath(installDir)) { "ACP 安装目录无法确认。" }
                        check(provider.detectedRuntimeId == null || provider.detectedRuntimeId == runtime.id) {
                            "ACP 安装目录属于另一运行环境。"
                        }
                        // Registry removal is not ownership of the shared binary.
                        // Existing sessions and other environments may still use
                        // this generation. Preserve physical assets until the
                        // native owner and all references can confirm retirement.
                        if (preferences.removeManaged(provider, selection)) {
                            ProviderInventoryReceipt.acpRegistryChanged(app)
                        }
                    }
                } else {
                    preferences.remove(provider.id, selection)
                }
                updateState(key) { prev -> AcpInstallState(running = false, revision = prev.revision + 1) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                updateState(key) { prev -> AcpInstallState(error = failure.message ?: app.getString(R.string.agclio_acp_uninstall_incomplete), revision = prev.revision + 1) }
            }
        }
        if(!started)updateState(key){it.copy(error="已有目标环境的软件安装操作正在进行")}
    }

    private suspend fun <T> withSelectedInstallationRuntime(
        app: Context,
        prefs: AcpPreferences,
        selection: AcpPreferences.RegistrySelection,
        operation: suspend (RuntimeEnvironment) -> T,
    ): T {
        val runtime = RuntimeEnvironments.current(app)
        prefs.requireRegistrySelection(selection, localOnly = true)
        check(runtime.identity == selection.runtimeIdentity) { "ACP 注册表运行环境已切换，请重试。" }
        return RuntimeEnvironments.withUse(runtime) {
            // The environment cannot be replaced between inventory, extraction, package
            // execution and registration. Recheck selection after acquiring the lease.
            prefs.requireRegistrySelection(selection, localOnly = true)
            operation(runtime)
        }
    }

    private suspend fun performInstall(app: Context, entry: AcpCatalogEntry, selection: AcpPreferences.RegistrySelection, stateKey:String, force:Boolean) {
        val prefs = AcpPreferences.get(app)
        prefs.requireRegistrySelection(selection, localOnly = true)
        withSelectedInstallationRuntime(app, prefs, selection) { runtime ->
            if (!runtime.isInstalled || !runtime.supportsStdio) {
                throw IOException("当前 Linux 运行环境未就绪，请先在「系统与环境」中安装并启用本地 Linux 环境。")
            }
            prefs.requireRegistrySelection(selection, localOnly = true)
            installInRuntime(app, entry, selection, stateKey, runtime, prefs, force)
        }
    }

    private suspend fun installInRuntime(
        app: Context, entry: AcpCatalogEntry, selection: AcpPreferences.RegistrySelection,
        stateKey: String, runtime: RuntimeEnvironment, prefs: AcpPreferences, force:Boolean,
    ) {
        val profile = AgentPersistentStorage.activeProfile(app)
        val libc = runtime.capabilities.libc
        val binaries=org.json.JSONArray().apply{entry.binaries.forEach{dist->put(org.json.JSONObject().put("platform",dist.platform).put("archiveUrl",dist.archiveUrl))}}
        val route=SharedTools.selectAcpDistribution(app,runtime.capabilities.abi.orEmpty(),libc,binaries,entry.npx!=null,entry.uvx!=null)
        val chosenBinary=route.index?.let(entry.binaries::getOrNull)
        val guestRootDir = AgentPersistentStorage.guestAcpToolsRoot(app, runtime).trimEnd('/')
        val guestTargetDir = "$guestRootDir/${entry.id}/${route.bucket}"
        val generation = if (RuntimeEnvironments.independentDistro(runtime) != null)
            runCatching { SharedTools.environmentInventoryIdentity(app,runtime) }.getOrNull()
            else runtime.identity.toString()
        val fingerprint = AcpInstallGeneration.prefix(entry,route.kind,chosenBinary,runtime.id,
            runtime.identity.type.name,runtime.capabilities.abi.orEmpty(),libc.name,route.bucket,generation)
        val args = when(route.kind) {
            "binary" -> checkNotNull(chosenBinary).args
            "npx" -> checkNotNull(entry.npx).args
            "uvx" -> checkNotNull(entry.uvx).args
            else -> error("Unknown native registry distribution receipt")
        }
        val existing = prefs.refreshRegistry(selection = selection).firstOrNull {
            it.registryId == entry.id && (it.detectedRuntimeId == null || it.detectedRuntimeId == runtime.id)
        }
        val files = app.filesDir.canonicalFile.toPath()
        if (!force && AcpInstallGeneration.reusable(existing,entry.version,guestTargetDir,fingerprint,args,runtime.id,
                physicalRoot = { dir -> runCatching { files.resolve(resolveManagedHostRelativePath(app,runtime,dir,files)) }.getOrNull() }) {
                RuntimeEnvironments.guestHostFile(app,runtime,it)
            }) {
            prefs.requireRegistrySelection(selection,localOnly=true)
            ProviderInventoryReceipt.acpRegistered(app,profile,runtime)
            return
        }

        val guestVersionDir = "$guestTargetDir/${AcpInstallGeneration.name(fingerprint,entry.version)}"
        val relative = resolveManagedHostRelativePath(app,runtime,guestVersionDir,files)
        prefs.requireRegistrySelection(selection, localOnly = true)
        val generationKey = AcpInstallGeneration.reserve(files,relative)
        var publicationStarted = false
        try {
            check(RuntimeEnvironments.guestHostFile(app,runtime,guestVersionDir)?.canonicalFile?.toPath() == files.resolve(relative)) {
                "ACP installation directory redirected"
            }
            val installed:Pair<List<String>,Map<String,String>> = when(route.kind){
                "binary" -> installBinary(app,runtime,stateKey,checkNotNull(chosenBinary),guestVersionDir)
                "npx" -> installNpx(app,runtime,stateKey,checkNotNull(entry.npx),guestVersionDir)
                "uvx" -> installUvx(app,runtime,stateKey,checkNotNull(entry.uvx),guestVersionDir)
                else -> error("Unknown native registry distribution receipt")
            }

            prefs.requireRegistrySelection(selection, localOnly = true)
            // Reload the native registry before publishing to preserve user edits.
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
                managedInstallDir = guestVersionDir,
                detectedRuntimeId = runtime.id,
            )
            publicationStarted = true
            prefs.save(provider, selection)
            ProviderInventoryReceipt.acpRegistered(app, profile, runtime)
        } catch (failure: Exception) {
            // A lost publication response may already have registered the
            // generation, and a cancelled native command may still be retiring.
            if (!publicationStarted && generationKey != null && failure !is CancellationException &&
                failure !is UnconfirmedInstallExecution) {
                runCatching { deleteManagedDirectory(files,relative,generationKey) }
            }
            throw failure
        }
    }

    private class UnconfirmedInstallExecution(cause:Throwable):IOException("安装进程的退出状态尚未确认",cause)
    private suspend fun <T> installCommand(block:suspend ()->T):T = try {
        block()
    } catch (cancelled:CancellationException) { throw cancelled }
      catch (failure:Exception) { throw UnconfirmedInstallExecution(failure) }


    private suspend fun installBinary(
        app: Context,
        runtime: RuntimeEnvironment,
        stateKey:String,
        dist: AcpBinaryDist,
        guestVersionDir: String,
    ): Pair<List<String>, Map<String, String>> {
        val archiveUrl = requireNotNull(dist.archiveUrl) { "缺少二进制下载地址" }
        val hostVersionDir = RuntimeEnvironments.guestHostFile(app, runtime, guestVersionDir)
            ?: throw IOException("无法映射当前 Linux 环境的安装目录。")
        check(hostVersionDir.isDirectory) { "Native ACP install generation unavailable" }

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

    /** Package prerequisites are resolved in one native inventory read, not
     * separate guest shell invocations. Missing and unreadable are distinct. */
    internal suspend fun inspectPackageTools(
        kind: String,
        inspect: suspend (List<String>) -> Map<String, String>?,
    ): Map<String, String> {
        val commands = when (kind) {
            "npx" -> listOf("npm", "npx")
            "uvx" -> listOf("uv", "uvx")
            else -> error("Unknown ACP package route: $kind")
        }
        val observed = inspect(commands)
            ?: throw IOException("无法确认当前 Linux 环境的安装工具，请刷新运行环境后重试。")
        val tools = observed.filterKeys { it in commands }
        check(tools.values.all { it.startsWith('/') && '\u0000' !in it }) { "Invalid native package tool receipt" }
        if (kind == "npx" && !commands.all { it in tools }) {
            throw IOException("当前 Linux 环境未安装 Node.js / npm，请先在「共享工具」中安装 Node.js 后重试。")
        }
        if (kind == "uvx" && tools.isEmpty()) {
            throw IOException("当前 Linux 环境未安装 uv，请先在「共享工具」中安装 uv 后重试。")
        }
        return tools
    }

    private suspend fun installNpx(
        app: Context,
        runtime: RuntimeEnvironment,
        stateKey:String,
        dist: AcpPackageDist,
        guestVersionDir: String,
    ): Pair<List<String>, Map<String, String>> {
        val tools = inspectPackageTools("npx") { commands ->
            SharedTools.inspectSelectedExecutables(app, runtime, commands)
        }
        val npmBin = tools.getValue("npm")

        val hostVersionDir = RuntimeEnvironments.guestHostFile(app, runtime, guestVersionDir)
        check(hostVersionDir?.isDirectory == true) { "Native ACP install generation unavailable" }

        updateState(stateKey) { prev ->
            prev.copy(phase = app.getString(R.string.acp_install_npm, dist.packageSpec), extracting = false)
        }

        val result = installCommand { runtime.executeArgvLive(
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
        }
        if (result.exitCode in setOf(124,143)) throw UnconfirmedInstallExecution(IOException(result.output))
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
        stateKey:String,
        dist: AcpPackageDist,
        guestVersionDir: String,
    ): Pair<List<String>, Map<String, String>> {
        val tools = inspectPackageTools("uvx") { commands ->
            SharedTools.inspectSelectedExecutables(app, runtime, commands)
        }
        val uvBin = tools["uv"]

        val hostVersionDir = checkNotNull(RuntimeEnvironments.guestHostFile(app, runtime, guestVersionDir))
        val guestToolsDir = "$guestVersionDir/tools"
        val guestBinDir = "$guestVersionDir/bin"
        check(hostVersionDir.isDirectory) { "Native ACP install generation unavailable" }
        Files.createDirectory(File(hostVersionDir,"tools").toPath())
        Files.createDirectory(File(hostVersionDir,"bin").toPath())

        if (uvBin != null) {
            updateState(stateKey) { prev ->
                prev.copy(phase = app.getString(R.string.acp_install_uv, dist.packageSpec))
            }
            val uvEnv = dist.env + mapOf(
                "UV_TOOL_DIR" to guestToolsDir,
                "UV_TOOL_BIN_DIR" to guestBinDir,
            )
            val result = installCommand { runtime.executeArgvLive(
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
            }
            if (result.exitCode in setOf(124,143)) throw UnconfirmedInstallExecution(IOException(result.output))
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
        // Keep the persisted command PATH-relative so a later shared-tool update
        // can change its generation. uv tool run is the uvx equivalent when only uv exists.
        val launcher = if ("uvx" in tools) listOf("uvx") else listOf("uv", "tool", "run")
        return (launcher + dist.packageSpec + dist.args) to dist.env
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
                val actual = digest.digest().toHexString()
                if (!actual.equals(expectedSha256, ignoreCase = true)) {
                    target.delete()
                    throw IOException("文件 SHA-256 校验失败，请重试下载。")
                }
            }
        }
    }

    private suspend fun runExtractCmd(runtime: RuntimeEnvironment, argv: List<String>) {
        val res = installCommand { runtime.executeArgv(argv, timeoutSeconds = 180) }
        if (res.exitCode in setOf(124,143)) throw UnconfirmedInstallExecution(IOException(res.output))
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

    /** Map only real package roots; never use a canonicalized user-supplied
     * artifact path as the deletion target or fall back to guest rm after a failed map. */
    private fun resolveManagedHostRelativePath(
        app: Context,
        runtime: RuntimeEnvironment,
        installDir: String,
        files: Path,
    ): Path {
        check(installDir == installDir.trim()) { "ACP 安装目录无法确认。" }
        val managed = Paths.get(AgentPersistentStorage.HOST_DIR_NAME, AgentPersistentStorage.ACP_TOOLS_DIR_NAME)
        val guestPrefix = AgentPersistentStorage.GUEST_AGENT_DATA + "/" + AgentPersistentStorage.ACP_TOOLS_DIR_NAME + "/"
        if (installDir.startsWith(guestPrefix)) {
            return managed.resolve(installDir.removePrefix(guestPrefix).trimStart('/'))
        }
        // Legacy records may name the app-private absolute path instead of the guest bind.
        val original = Paths.get(installDir)
        for (base in listOf(app.filesDir.absoluteFile.toPath(), files).distinct()) {
            val prefix = base.resolve(managed)
            if (original.startsWith(prefix) && original != prefix) {
                return managed.resolve(prefix.relativize(original))
            }
        }
        val legacyPrefix = "/root/.agclio/acp/"
        if (installDir.startsWith(legacyPrefix)) {
            val distro = RuntimeEnvironments.independentDistro(runtime)
                ?: throw IOException("无法确认 ACP 安装目录所属的 Linux 环境。")
            val expectedRoot = files.resolve("linux-runtimes").resolve(distro.container).resolve("rootfs")
            // Confirm the selected host mapping. A redirected root is not a guest route.
            val root = RuntimeEnvironments.guestHostFile(app, runtime, "/")?.toPath()
            check(root == expectedRoot) { "ACP 安装目录无法确认。" }
            return files.relativize(expectedRoot).resolve("root/.agclio/acp").resolve(installDir.removePrefix(legacyPrefix).trimStart('/'))
        }
        throw IOException("ACP 安装目录无法确认。")
    }

    /** Android's Linux NIO provider supports descriptor-relative traversal (API 26+).
     * Reject a redirected package root or any parent. Delete links inside the package
     * by name, never through their targets. Unsupported providers fail closed. */
    internal fun deleteManagedDirectory(anchor: Path, relative: Path, expectedFileKey: Any? = null): Boolean {
        require(!relative.isAbsolute && relative.nameCount > 0 &&
            relative.none { it.toString().isBlank() || it.toString() in setOf(".", "..") }) {
            "ACP 安装目录无法确认。"
        }
        val original = Files.readAttributes(anchor, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(original.isDirectory && !original.isSymbolicLink) { "ACP host base redirected" }
        return Files.newDirectoryStream(anchor).use { stream ->
            val root = stream as? SecureDirectoryStream<Path> ?: throw IOException("无法安全删除 ACP 安装目录。")
            val opened = root.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes()
            check(original.fileKey() != null && original.fileKey() == opened.fileKey()) {
                "ACP host base changed during deletion"
            }
            deleteManagedPath(root, relative, 0, expectedFileKey)
        }
    }

    private fun attributes(dir: SecureDirectoryStream<Path>, name: Path): BasicFileAttributes? =
        try {
            dir.getFileAttributeView(name, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()
        } catch (_: NoSuchFileException) {
            null
        }

    private fun deleteManagedPath(dir: SecureDirectoryStream<Path>, path: Path, depth: Int, expectedFileKey: Any?): Boolean {
        val name = path.getName(depth)
        val attrs = attributes(dir, name) ?: return false // Already absent is idempotent.
        check(attrs.isDirectory && !attrs.isSymbolicLink) { "ACP 安装目录无法确认。" }
        val last = depth == path.nameCount - 1
        if (last && expectedFileKey != null) check(attrs.fileKey() == expectedFileKey) { "ACP generation changed" }
        val removed = dir.newDirectoryStream(name, NOFOLLOW_LINKS).use { child ->
            checkSameDirectory(attrs, child)
            if (last) { deleteContents(child); true } else deleteManagedPath(child, path, depth + 1, expectedFileKey)
        }
        if (last) {
            check(attributes(dir, name)?.fileKey() == attrs.fileKey()) { "ACP 安装目录已变更。" }
            dir.deleteDirectory(name)
        }
        return removed
    }

    private fun checkSameDirectory(expected: BasicFileAttributes, opened: SecureDirectoryStream<Path>) {
        val actual = opened.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes()
        check(expected.fileKey() != null && expected.fileKey() == actual.fileKey()) { "ACP 安装目录已变更。" }
    }

    private fun deleteContents(dir: SecureDirectoryStream<Path>) {
        for (entry in dir) {
            val name = entry.fileName
            val attrs = attributes(dir, name) ?: continue
            if (attrs.isDirectory && !attrs.isSymbolicLink) {
                dir.newDirectoryStream(name, NOFOLLOW_LINKS).use { child ->
                    checkSameDirectory(attrs, child)
                    deleteContents(child)
                }
                check(attributes(dir, name)?.fileKey() == attrs.fileKey()) { "ACP 安装目录已变更。" }
                dir.deleteDirectory(name)
            } else {
                // Unlink regular files and links without opening their targets.
                dir.deleteFile(name)
            }
        }
    }

    private fun updateState(id: String, transform: (AcpInstallState) -> AcpInstallState) {
        mutableStates.update { current ->
            current + (id to transform(current[id] ?: AcpInstallState()))
        }
    }
}
