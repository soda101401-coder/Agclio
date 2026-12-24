package ai.antigem.data.local

import ai.antigem.data.local.SharedTools.EnvToolStatus
import ai.antigem.data.local.SharedTools.EnvironmentTarget
import ai.antigem.data.local.SharedTools.ImportOutcome
import android.content.Context
import android.os.Build
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal fun SharedTools.installedEnvironmentImpl(context: Context, runtimeId: String): EnvironmentTarget? {
    val abi = Build.SUPPORTED_ABIS?.firstOrNull() ?: "arm64-v8a"
    val distro = LinuxTerminalRuntime.entries.firstOrNull { runtimeId == "app:linux:${it.container}" } ?: return null
    if (!LinuxEnvironmentManager.installed(context, distro)) return null
    return EnvironmentTarget(runtimeId, distro.title, distro.libc, abi, supportsGlibcLoader = false, distro = distro)
}

internal fun SharedTools.installedEnvironmentsImpl(context: Context): List<EnvironmentTarget> =
    LinuxTerminalRuntime.entries.mapNotNull { installedEnvironment(context, "app:linux:${it.container}") }

private fun SharedTools.hostHomeDir(context: Context, env: EnvironmentTarget): File? = when {
    env.id == "app:termux" -> LocalEnvironmentManager.getHomeDir(context).takeIf { it.isDirectory }
    env.distro != null -> File(LinuxEnvironmentManager.rootfs(context, env.distro), "root").takeIf { it.isDirectory }
    else -> null
}

private data class ManagedEntry(val version: String, val payload: File)

/** The one atomic terminal alias identifies both the selected generation and its payload.
 * The shell may enter through a glibc launcher, but the supervisor pins the actual ELF. */
private fun SharedTools.managedEntry(home: File, toolId: String, resolved: File): ManagedEntry? = runCatching {
    if (toolId !in cliToolIds) return@runCatching null
    val base = File(home.canonicalFile, ".local/share/agclio/cli/$toolId")
    if (base.canonicalFile != base.absoluteFile || !resolved.toPath().startsWith(base.toPath())) return@runCatching null
    val relative = base.toPath().relativize(resolved.toPath())
    if (relative.nameCount < 3) return@runCatching null
    val version = relative.getName(0).toString()
    val generation = relative.getName(1).toString()
    if (!segment.matches(version) || !generation.matches(Regex("[a-f0-9-]{36}"))) return@runCatching null
    val release = File(base, "$version/$generation")
    val packageDir = File(release, "package")
    val payload = when {
        toolId == "codex" && File(packageDir, "bin/codex").isFile -> File(packageDir, "bin/codex")
        toolId == "dsh" && File(packageDir, "bin/dsh").isFile -> File(packageDir, "bin/dsh")
        else -> File(packageDir, toolId)
    }
    if (resolved != payload && resolved != File(release, "launcher")) return@runCatching null
    if (!payload.isFile || !payload.canExecute() || payload.canonicalFile != payload.absoluteFile) return@runCatching null
    ManagedEntry(version, payload)
}.getOrNull()

internal fun SharedTools.termuxManagedPayloadImpl(context: Context, executable: File): File? = runCatching {
    val home = LocalEnvironmentManager.getHomeDir(context).canonicalFile
    val resolved = executable.canonicalFile
    val base = File(home, ".local/share/agclio/cli").toPath()
    if (!resolved.toPath().startsWith(base)) return@runCatching null
    val relative = base.relativize(resolved.toPath())
    if (relative.nameCount < 2) return@runCatching null
    managedEntry(home, relative.getName(0).toString(), resolved)?.payload
}.getOrNull()

internal fun SharedTools.versionForResolvedCliImpl(runtime: RuntimeEnvironment, toolId: String, executable: String): String? = runCatching {
    if(runtime is RuntimeEnvironment.IndependentLinux)return@runCatching exactEnvironmentCliVersion(runtime,toolId,executable)
    val home = when (runtime) {
        is RuntimeEnvironment.Termux -> File(runtime.homePath).canonicalFile
        is RuntimeEnvironment.IndependentLinux -> File(
            LinuxEnvironmentManager.rootfs(runtime.context, runtime.distro).canonicalFile, "root")
        else -> return@runCatching null
    }
    val prefix = runtime.homePath.trimEnd('/') + "/"
    if (!executable.startsWith(prefix)) return@runCatching null
    versionForHomeCli(home, toolId, executable.removePrefix(prefix), runtime is RuntimeEnvironment.IndependentLinux)
}.getOrNull()

internal fun SharedTools.versionForHomeCliImpl(home: File, toolId: String, relative: String, guest: Boolean): String? = runCatching {
    val resolved = SharedCliReuse.resolveInHome(home, relative, guest) ?: return@runCatching null
    // A managed generation encodes its own immutable version. Do not consult
    // the current alias: it can change after an instance has pinned its path.
    managedEntry(home, toolId, resolved)?.version
}.getOrNull()

private val cliHomeBins = listOf(".local/bin", ".codex/packages/standalone/current/bin",
    ".opencode/bin", ".gemini/bin", ".bun/bin", ".npm-global/bin")

internal fun SharedTools.cliHomePathImpl(home: String): String = cliHomeBins.joinToString(":") { "$home/$it" }

private data class LocatedCli(val file: File, val path: String, val version: String?)

private fun SharedTools.locateEnvironmentCli(context:Context,env:EnvironmentTarget,toolId:String):LocatedCli? {
    val native=inspectEnvironmentCliImpl(context,env,toolId)
    val path=native.path ?: return null
    val file=native.hostPath?.let(::File) ?: return null
    return LocatedCli(file,path,native.version)
}

internal fun SharedTools.inspectEnvironmentCliImpl(context:Context,env:EnvironmentTarget,toolId:String):EnvToolStatus =
    readEnvironmentBlocking(context,env).tools.firstOrNull{it.toolId==toolId}
        ?: EnvToolStatus(env.id,toolId,false,null,null,false,false)

private data class ExternalCliStamp(val path: String, val key: String?, val size: Long,
    val modified: java.nio.file.attribute.FileTime, val created: java.nio.file.attribute.FileTime)
private data class ExternalCliVersion(val stamp: ExternalCliStamp, val version: String)
private val externalCliVersions = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, ExternalCliVersion>()

private fun SharedTools.externalCliStamp(runtime: RuntimeEnvironment, path: String): ExternalCliStamp? = runCatching {
    val file = when (runtime) {
        is RuntimeEnvironment.IndependentLinux ->
            LinuxRootfsIdentity.resolve(LinuxEnvironmentManager.rootfs(runtime.context, runtime.distro), path)
        else -> File(path).canonicalFile
    } ?: return null
    val attrs = Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java)
    if (!attrs.isRegularFile) return null
    ExternalCliStamp(file.absolutePath, attrs.fileKey()?.toString(), attrs.size(),
        attrs.lastModifiedTime(), attrs.creationTime())
}.getOrNull()

internal suspend fun SharedTools.readCliVersionForDisplayImpl(runtime: RuntimeEnvironment, status: EnvToolStatus): EnvToolStatus {
    val path = status.path ?: return status
    if (status.version != null || !status.installed || !status.compatible ||
        runtime.id != status.environmentId || !runtime.supportsStdio) return status
    val key = runtime.id to status.toolId
    val stamp = externalCliStamp(runtime, path)
    externalCliVersions[key]?.takeIf { it.stamp == stamp }?.let { return status.copy(version = it.version) }
    return try {
        val result = runtime.executeArgv(
            listOf(path, "--version"),
            timeoutSeconds = 5,
            environment = openCodeStandaloneEnvironment(status.toolId, runtime.identity.type),
        )
        val version = if (result.exitCode == 0) parseCliVersionOutput(result.output) else null
        if (version != null && stamp != null && externalCliStamp(runtime, path) == stamp)
            externalCliVersions[key] = ExternalCliVersion(stamp, version)
        status.copy(version = version)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        status
    }
}

internal fun SharedTools.parseCliVersionOutputImpl(output: String): String? {
    val pattern = Regex("""^\s*(?:(?:agy|antigravity|codex(?:-cli)?|opencode|claude(?: code)?|(?:@deepseek-ai/)?dsh|deepseek-harness|gh)\s+(?:version\s+)?)?v?(\d+\.\d+\.\d+(?:[-+][\w.+-]+)?)(?:\s+\((?:Claude Code|\d{4}-\d{2}-\d{2})\))?\s*$""", RegexOption.IGNORE_CASE)
    return output.lineSequence().mapNotNull { pattern.matchEntire(it)?.groupValues?.get(1) }.firstOrNull()
}

internal fun SharedTools.inspectEnvironmentDevToolImpl(context:Context,env:EnvironmentTarget,tool:SharedTool):EnvToolStatus =
    readEnvironmentBlocking(context,env).tools.firstOrNull{it.toolId==tool.id}
        ?: EnvToolStatus(env.id,tool.id,false,null,null,false,false)

private fun SharedTools.cliReleaseQuery(env: EnvironmentTarget, requestedVersion: String?): JSONObject =
    JSONObject().put("abi", env.abi).put("libc", env.libc.name.lowercase())
        .put("allowGlibcLoader", env.supportsGlibcLoader)
        .put("version", requestedVersion)

internal suspend fun SharedTools.restorePaseoPackageImpl(context: Context, fingerprint: String, version: String, candidate: File): Boolean =
    paseoPackage(context, "restore", fingerprint, version, candidate)

internal suspend fun SharedTools.retainPaseoPackageImpl(context: Context, fingerprint: String, version: String, source: File) {
    check(paseoPackage(context, "retain", fingerprint, version, source))
}

private suspend fun SharedTools.paseoPackage(
    context: Context, action: String, fingerprint: String, version: String, path: File,
): Boolean {
    val request = JSONObject().put("action", action).put("fingerprint", fingerprint)
        .put("version", version).put("path", path.absolutePath)
    val result = ComponentTasks.execute(context, listOf("paseo", "--service-package-json=$request"), 3600)
    return when (result.exitCode) {
        0 -> true
        3 -> false
        else -> throw ComponentTasks.CommandFailed(result.exitCode,
            result.output.takeLast(2048).ifBlank { "Paseo package operation failed" })
    }
}

internal suspend fun SharedTools.deployCliImpl(
    context: Context, toolId: String, env: EnvironmentTarget, requestedVersion: String?,
    action: String, targetRuntime: RuntimeEnvironment, preserveExisting: Boolean,
    verifyExecution: Boolean, executionId: String?,
    onVersion: (String) -> Unit, onOutput: (String) -> Unit,
    onImported: (ImportOutcome) -> Unit,
): ImportOutcome {
    val app = context.applicationContext
    val home = checkNotNull(hostHomeDir(app, env)).canonicalFile
    val termux = env.id == "app:termux"
    val target = if (termux) env.copy(supportsGlibcLoader = true) else env
    val platform = if (termux) {
        val lib = File(LocalEnvironmentManager.getPrefixDir(app), "glibc/lib")
        JSONObject()
            .put("shell", File(LocalEnvironmentManager.getBinDir(app), "bash").absolutePath)
            .put("loader", File(lib, LocalEnvironmentManager.GLIBC_LOADER).absolutePath)
            .put("libraryDir", lib.absolutePath)
            .put("audit", LocalEnvironmentManager.GLIBC_SIGSYS_SHIM?.let { File(lib, it).absolutePath })
    } else null
    val existing = if (preserveExisting) locateEnvironmentCli(app, env, toolId)?.let {
        JSONObject().put("path", it.file.canonicalPath).put("executable", it.path).put("version", it.version)
    } else null
    val launchHome = if (env.distro != null) "/root" else home.absolutePath
    require(targetRuntime.id == env.id)
    fun importedOutcome(imported: JSONObject): ImportOutcome {
        val version = imported.getString("version")
        val payload = imported.getString("payload")
        val message = if (imported.getBoolean("reused")) "已复用 ${env.title} 中完整且未修改的 $toolId $version"
            else "已导入 $toolId $version 到 ${env.title}"
        return ImportOutcome(toolId, env.id, env.title, true, version = version, message = message,
            executablePath = File(launchHome, payload).absolutePath, activated = imported.getBoolean("activated"))
    }
    val jobId=executionId?:RustTerminalRuntime.newId()
    val request = JSONObject().put("home", home.absolutePath)
        .put("job",JSONObject().put("runtimeId",env.id).put("operationId",jobId).put("verifyExecution",verifyExecution))
        .put("query", cliReleaseQuery(target, requestedVersion))
        .put("action", action)
        .put("preparationLock", env.distro?.let { LinuxPreparationGate.lockFile(app, it).absolutePath })
        .put("termux", platform)
        .put("existing", existing)
    var deployment: JSONObject? = null
    val result = ComponentTasks.execute(app, listOf(toolId, "--deploy-cli-json=$request"), 3600L,
        outputTailChars = 2048, targetRuntime = targetRuntime, executionId = jobId,
        replyToLine = { line ->
            when {
                line == "AGCLIO_CLI_PREPARE_TERMUX_GLIBC" -> {
                    check(termux) { "The component worker requested Termux support for another environment" }
                    "false".toByteArray(Charsets.US_ASCII)
                }
                else -> null
            }
        },
        onOutput = { line ->
            when {
                line.startsWith("AGCLIO_CLI_VERSION ") -> onVersion(line.substringAfter(' '))
                line.startsWith("AGCLIO_CLI_DEPLOYMENT ") -> deployment = JSONObject(line.substringAfter(' '))
                line == "AGCLIO_CLI_PREPARE_TERMUX_GLIBC" -> onOutput("Preparing Termux glibc")
                else -> onOutput(line)
            }
        })
    if (result.exitCode != 0) throw ComponentTasks.CommandFailed(result.exitCode,
        result.output.takeLast(2048).ifBlank { "CLI 安装失败 (exit ${result.exitCode})" })
    val imported = checkNotNull(deployment) { "CLI 未返回安装结果" }
    if (imported.optBoolean("existing")) return ImportOutcome(toolId, env.id, env.title, true,
        version = imported.optString("version").takeIf { it.isNotBlank() && it != "null" },
        message = "${env.title} 已有兼容安装文件 $toolId，跳过重复导入",
        executablePath = imported.getString("executable"))
    if (imported.optBoolean("missing")) return ImportOutcome(toolId, env.id, env.title, false,
        missingInStore = true, message = "软件仓库缺少兼容 ${env.title} 的 $toolId 安装包，请先下载。")
    val outcome = importedOutcome(imported)
    if (!verifyExecution) return outcome
    onImported(outcome)
    val execution = targetRuntime.executeArgv(
        listOf(checkNotNull(outcome.executablePath), "--version"),
        timeoutSeconds = 30,
        environment = openCodeStandaloneEnvironment(toolId, targetRuntime.identity.type),
    )
    val attestation=JSONObject().put("runtimeId",env.id).put("tool",toolId).put("operationId",jobId)
        .put("exitCode",execution.exitCode).put("output",execution.output.takeLast(4096))
    val receipt=ComponentTasks.execute(app,listOf("--deployment-attest-json=$attestation"),15,trimOutput=true)
    check(receipt.exitCode==0){receipt.output.takeLast(1024).ifBlank{"Native execution receipt unavailable"}}
    if (!JSONObject(receipt.output).optBoolean("executionVerified")) throw ComponentTasks.CommandFailed(execution.exitCode.takeIf{it!=0}?:1,
        execution.output.takeLast(2048).ifBlank { "CLI 执行未验证" })
    return outcome.copy(executionVerified = true)
}

internal suspend fun SharedTools.importCliToEnvironmentImpl(
    context: Context, toolId: String, env: EnvironmentTarget,
    requestedVersion: String?, force: Boolean,
): ImportOutcome = withContext(Dispatchers.IO) {
    val app = context.applicationContext
    try {
        val runtime = checkNotNull(RuntimeEnvironments.byId(app, env.id)?.takeIf { it.isInstalled }) {
            "目标环境不可用：${env.title}"
        }
        RuntimeEnvironments.withUse(runtime) {
            deployCli(app, toolId, env, requestedVersion, action = "import", targetRuntime = runtime,
                preserveExisting = !force)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        ImportOutcome(toolId, env.id, env.title, false, message = failure.message ?: failure.javaClass.simpleName)
    }
}

internal suspend fun SharedTools.importCliBatchImpl(
    context: Context,
    toolIds: List<String>,
    envIds: List<String>,
    versionOverrides: Map<String, String>,
): List<ImportOutcome> = withContext(Dispatchers.IO) {
    val results = mutableListOf<ImportOutcome>()
    for (envId in envIds.distinct()) {
        for (toolId in toolIds.distinct()) {
            val env = installedEnvironment(context, envId)
            results += if (env != null) importCliToEnvironment(context, toolId, env, versionOverrides[toolId])
                else ImportOutcome(toolId, envId, envId, false, message = "目标环境不存在或不支持导入")
        }
    }
    results
}

internal fun SharedTools.dshStoreTargetImpl(env: EnvironmentTarget): String = when (env.abi) {
    "x86_64" -> when (env.libc) {
        RuntimeLibc.MUSL -> "linux-x64-musl"
        RuntimeLibc.BIONIC -> "android-x64"
        RuntimeLibc.GLIBC -> "linux-x64"
    }
    else -> when (env.libc) {
        RuntimeLibc.MUSL -> "linux-arm64-musl"
        RuntimeLibc.BIONIC -> "android-arm64"
        RuntimeLibc.GLIBC -> "linux-arm64"
    }
}

internal suspend fun SharedTools.captureDshPackageToStoreImpl(
    context: Context,
    env: EnvironmentTarget,
    packageDir: File,
    version: String?,
): String = withContext(Dispatchers.IO) {
    val app = context.applicationContext
    val request = JSONObject()
        .put("source", packageDir.canonicalPath)
        .put("target", dshStoreTarget(env))
        .put("activate", true)
    if (!version.isNullOrBlank()) {
        request.put("version", version)
    }
    val result = ComponentTasks.execute(app, listOf("dsh", "--capture-json=$request"),
        3600, trimOutput = true)
    check(result.exitCode == 0) { result.output.ifBlank { "DSH 公共仓库归档失败" } }
    JSONObject(result.output).getString("version")
}

internal suspend fun SharedTools.importCliFromEnvironmentToStoreImpl(
    context: Context,
    toolId: String,
    env: EnvironmentTarget,
): ImportOutcome = withContext(Dispatchers.IO) {
    val app = context.applicationContext
    val runtime = RuntimeEnvironments.byId(app, env.id)
        ?.takeIf { it.isInstalled }
        ?: return@withContext ImportOutcome(toolId, env.id, env.title, false, message = "来源环境不可用")
    try {
        RuntimeEnvironments.withUse(runtime) {
            val sourceFile = locateEnvironmentCli(app, env, toolId)?.file
                ?: return@withUse ImportOutcome(toolId, env.id, env.title, false, message = "${env.title} 中未找到已安装的 $toolId")
            val request = JSONObject().put("source", sourceFile.canonicalPath)
            if (toolId == "dsh") {
                request.put("target", dshStoreTarget(env))
            }
            val result = ComponentTasks.execute(app, listOf(toolId, "--capture-json=$request"),
                3600, trimOutput = true)
            check(result.exitCode == 0) { result.output.ifBlank { "CLI 采集失败" } }
            val version = JSONObject(result.output).getString("version")
            ImportOutcome(toolId, env.id, env.title, true, version = version,
                message = "已从 ${env.title} 采集 $toolId ($version) 到软件仓库")
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        ImportOutcome(toolId, env.id, env.title, false, message = failure.message ?: failure.javaClass.simpleName)
    }
}
