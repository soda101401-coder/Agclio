package com.agclio.data.local

import com.agclio.data.agent.AgentPreferences
import com.agclio.data.preferences.AppRuntimeStrategyPreferences
import com.agclio.domain.model.AgentKind
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID

/**
 * Thin facade over [RustManagedDaemon] managing the on-device DeepSeek Harness
 * (`@deepseek-ai/dsh`, `dsh web`) lifecycle and reactive UI/service [status].
 */
object DshLocalRuntime {
    private const val TAG = "DshLocalRuntime"
    private const val DEFAULT_PORT = 3080
    private const val DEEPSEEK_API_KEY_ENV = "DEEPSEEK_API_KEY"
    private const val PREFS_NAME = "dsh_prefs"
    private const val KEY_HEADLESS_FAST_BOOT = "headless_fast_boot"
    private const val KEY_DISABLED_OPTIONAL_MODULES = "disabled_optional_modules"
    private const val STARTUP_PATCH_FILENAME = "agclio-startup-trim.patch.yml"
    const val NPM_PACKAGE = "@deepseek-ai/dsh"

    /**
     * Optional built-in DSH tool/feature groups from `@deepseek-ai/dsh-base` and
     * `@deepseek-ai/dsh-web-app` that users may disable via `--patch` to reduce startup
     * latency and tool-list noise. All modules remain enabled by default.
     */
    enum class OptionalModule(
        val id: String,
        val label: String,
        val description: String,
        val rowIds: List<String>
    ) {
        OFFICE(
            id = "office",
            label = "办公套件与技能",
            description = "Office 文档处理及工作区依赖工具",
            rowIds = listOf("office-kit", "skill-office", "workspace-dependencies")
        ),
        WEB_SEARCH(
            id = "web_search",
            label = "内置联网搜索",
            description = "DeepSeek 网页搜索与网页抓取工具",
            rowIds = listOf("tool-web", "web-search-deepseek")
        ),
        SUBAGENT(
            id = "subagent",
            label = "子智能体与团队",
            description = "多 Agent 派发、分叉与团队协作工具",
            rowIds = listOf("tool-subagent", "tool-subagent-fork", "tool-subagent-control", "tool-agent-team")
        ),
        WORKFLOW(
            id = "workflow",
            label = "工作流引擎",
            description = "结构化工作流与 PTC 编排工具",
            rowIds = listOf("tool-workflow", "workflow-ptc")
        ),
        GOAL_TODO(
            id = "goal_todo",
            label = "目标与待办清单",
            description = "长周期目标追踪与任务清单工具",
            rowIds = listOf("tool-goal", "command-goal", "goal", "tool-todo")
        ),
        PLAN_MODE(
            id = "plan_mode",
            label = "计划模式",
            description = "执行前先规划确认的 Plan 模式",
            rowIds = listOf("plan-mode")
        ),
        SCHEDULE(
            id = "schedule",
            label = "定时任务引擎",
            description = "周期、单次与 Cron 定时执行调度器",
            rowIds = listOf("schedule")
        );

        companion object {
            fun fromId(id: String): OptionalModule? = entries.firstOrNull { it.id == id }
        }
    }

    enum class Phase {
        STOPPED,
        INSTALLING,
        STARTING,
        RUNNING,
        ERROR
    }

    data class Status(
        val phase: Phase = Phase.STOPPED,
        val installed: Boolean = false,
        val binaryPath: String? = null,
        val runtimeId: String? = null,
        val baseUrl: String? = null,
        val authority: String? = null,
        val callbackOrigin: String? = null,
        val port: Int? = null,
        val error: String? = null,
        val recentLogs: List<String> = emptyList(),
        val missingExecutable: Boolean = false,
    ) {
        val isRunning: Boolean get() = phase == Phase.RUNNING && !baseUrl.isNullOrBlank()
    }

    data class RunningSession(
        val baseUrl: String,
        val authority: String,
        val callbackOrigin: String,
        val launchToken: String,
        val port: Int,
        val runtimeId: String,
        val profile: String?,
        val generation: String,
    )

    private val installProjectionLock = Any()
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    enum class InstallStage { CACHE, DOWNLOAD, ARCHIVE, IMPORT }

    data class InstallProgress(
        val runtimeId: String,
        val stage: InstallStage? = null,
        val packageVersion: String? = null,
        val finished: Boolean = false,
        val error: String? = null,
    )

    private val _installProgress = MutableStateFlow<InstallProgress?>(null)
    val installProgress: StateFlow<InstallProgress?> = _installProgress.asStateFlow()

    /** Read the exact pinned DSH package metadata; visiting Settings never starts DSH. */
    suspend fun readInstalledVersion(context: Context, runtimeId: String, binary: String): String? =
        withContext(Dispatchers.IO) {
            val runtime = RuntimeEnvironments.byId(context, runtimeId) ?: return@withContext null
            SharedTools.versionForResolvedCli(runtime, "dsh", binary)
        }

    private val startGate = DshRuntimeStartGate()

    class ExplicitlyStopped : IOException("本地 DSH 已停止")

    private fun explicitlyStopped(context: Context, runtimeId: String): Boolean =
        LocalAgentLifecycleSignal.isStopped(context, AgentKind.DSH, runtimeId)

    fun mayConnectPassively(context: Context): Boolean {
        val runtimeId = RuntimeEnvironments.current(context).id
        return !LocalAgentLifecycleSignal.isStopped(context, AgentKind.DSH, runtimeId) && isAgentEnabled(context)
    }

    /**
     * Explicit on-demand or initial-boot wakeup (e.g. Dot or initial warmup) that is not gated on
     * main-chat focus, while still respecting user-initiated stop state.
     */
    fun mayConnectOnDemand(context: Context, runtimeId: String = RuntimeEnvironments.current(context).id): Boolean =
        !explicitlyStopped(context, runtimeId)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Headless fast boot (default ON so Agclio skips 60+ unused browser UI plugins). */
    fun isHeadlessFastBootEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HEADLESS_FAST_BOOT, true)

    fun setHeadlessFastBootEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HEADLESS_FAST_BOOT, enabled).apply()
    }

    /** Optional built-in modules disabled by the user (default empty = all enabled). */
    fun disabledOptionalModules(context: Context): Set<OptionalModule> =
        prefs(context).getStringSet(KEY_DISABLED_OPTIONAL_MODULES, emptySet())
            .orEmpty()
            .mapNotNullTo(linkedSetOf()) { OptionalModule.fromId(it) }

    fun setOptionalModuleDisabled(context: Context, module: OptionalModule, disabled: Boolean) {
        val updated = disabledOptionalModules(context).mapTo(linkedSetOf()) { it.id }
        if (disabled) updated.add(module.id) else updated.remove(module.id)
        prefs(context).edit().putStringSet(KEY_DISABLED_OPTIONAL_MODULES, updated).apply()
    }

    private fun prepareStartupPatchGuestPath(context: Context, runtime: RuntimeEnvironment): String? {
        AgentPersistentStorage.ensureMigrated(context, runtime, AgentPersistentStorage.AgentScope.DSH)
        runCatching { AgentPersistentStorage.hostDshNodeCompileCacheDir(context) }
        val startupYaml = dshStartupPatchYaml(
            headlessFastBoot = isHeadlessFastBootEnabled(context),
            optionalDisabledRows = disabledOptionalModules(context).flatMap { it.rowIds },
        )
        val guestDshHome = AgentPersistentStorage.guestAgentDir(context, runtime, AgentPersistentStorage.AgentScope.DSH)
        val guestPatchPath = "$guestDshHome/$STARTUP_PATCH_FILENAME"
        val pluginName="agclio-dsh-team.mjs"
        val pluginGuestPath="$guestDshHome/$pluginName".replace("'","''")
        val yaml=startupYaml+"- insert:\n    - id: agclio-scoped-team\n      name: '$pluginGuestPath'\n"
        return runCatching {
            AgentPersistentStorage.withAgentLock(context, AgentPersistentStorage.AgentScope.DSH) {
                val hostDir = AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.DSH)
                val plugin = java.io.File(hostDir, pluginName)
                materializeAssetAtomically(context, "linux/$pluginName", plugin, ".team-plugin-")
                val hostFile = java.io.File(hostDir, STARTUP_PATCH_FILENAME)
                val existing = if (hostFile.isFile) runCatching { hostFile.readText(Charsets.UTF_8) }.getOrNull() else null
                if (existing != yaml) {
                    val temp = java.nio.file.Files.createTempFile(hostDir.toPath(), ".patch-", ".tmp")
                    try {
                        java.nio.file.Files.write(temp, yaml.toByteArray(Charsets.UTF_8))
                        java.nio.file.Files.move(
                            temp,
                            hostFile.toPath(),
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        )
                    } finally {
                        runCatching { java.nio.file.Files.deleteIfExists(temp) }
                    }
                }
                if (hostFile.isFile) guestPatchPath else null
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed to materialize DSH startup patch overlay for ${runtime.id}: ${err.message}")
        }.getOrNull()
    }

    /** Kept for cross-module binary compatibility; native execution validates the binary directly. */
    private val daemon = RustManagedDaemon(
        spec = RustManagedDaemon.Spec(
            id = "dsh",
            displayName = "DeepSeek Harness",
            cliName = "dsh",
            processLabel = "dsh web",
            npmPackage = NPM_PACKAGE,
            apiPrefix = "/api/local/dsh",
            defaultPort = DEFAULT_PORT,
            strippedEnvKeys = setOf(DEEPSEEK_API_KEY_ENV),
            defaultEnv = { mapOf("DSH_TELEMETRY_DISABLED" to "1") },
            defaultEnvForRuntime = { context, runtime, profile ->
                mapOf(
                    "DSH_HOME" to AgentPersistentStorage.guestAgentDir(context, runtime, AgentPersistentStorage.AgentScope.DSH, profile),
                    // Official process fallback only. Native saved/explicit permission
                    // presets remain authoritative; keep the native picker and approvals.
                    "DSH_PERMISSION_MODE" to "danger-full-access",
                    "AGCLIO_DSH_TEAM_STDIN" to "1",
                    "NODE_COMPILE_CACHE" to AgentPersistentStorage.guestDshNodeCompileCacheDir(context, runtime),
                    "NODE_OPTIONS" to "--max-old-space-size=${GuestNodeLauncher.computeNodeOldSpaceMb(context)}",
                    "UV_THREADPOOL_SIZE" to "2",
                )
            },
            buildArgv = { binary, port ->
                listOf(binary, "web", "--host", "127.0.0.1", "--port", port.toString(), "--no-open")
            },
            buildArgvForRuntime = { context, runtime, binary, port ->
                val patchPath = prepareStartupPatchGuestPath(context, runtime)
                val directNode = GuestNodeLauncher.resolveDirectNodeLaunch(context, runtime, binary, "dsh")
                buildList {
                    if (directNode != null) {
                        add(directNode.first)
                        add(directNode.second)
                    } else {
                        add(binary)
                    }
                    add("web")
                    if (!patchPath.isNullOrBlank()) {
                        add("--patch")
                        add(patchPath)
                    }
                    add("--host")
                    add("127.0.0.1")
                    add("--port")
                    add(port.toString())
                    add("--no-open")
                }
            },
            customInstall = { context, runtime, forceUpdate, baseEnv, onProgressLine ->
                installViaSharedStore(context, runtime, forceUpdate, baseEnv, onProgressLine)
            },
        ),
        onStateChanged = { observed ->
            synchronized(installProjectionLock) {
                _status.value = projectDshInstallStatus(observed.toStatus(), _installProgress.value)
            }
        },
    )

    val bindingRevision = daemon.bindingRevision

    fun isAgentEnabled(context: Context): Boolean =
        !AgentPreferences.hasChosenSync(context) || AgentKind.DSH in AgentPreferences.enabledSync(context)

    fun usesRemoteEndpoint(context: Context): Boolean =
        prefs(context)
            .getString("remote_base_url", "")
            .orEmpty()
            .isNotBlank()

    fun currentSession(): RunningSession? =
        daemon.currentSession()?.toRunningSession()

    /** Never fall back to another distribution's process for a chat request. */
    fun selectedSession(context: Context): RunningSession? =
        daemon.currentSession(RuntimeEnvironments.current(context).id)?.takeIf {
            it.profile != null && it.profile == runCatching { AgentPersistentStorage.configuredProfile(context) }.getOrNull()
        }?.toRunningSession()

    /**
     * Pre-warms local `dsh web` on app launch (matching AGY/Codex/OpenCode):
     * runs only when DSH is enabled, not pointing to a remote endpoint, and `@deepseek-ai/dsh`
     * is already installed in the active runtime. Never triggers npm downloads.
     */
    internal suspend fun prewarmIfInstalled(
        context: Context,
        restart: Boolean = false,
        hostProvider: (suspend () -> RustLocalBridge.Session)? = null,
    ): RunningSession? {
        if (!isAgentEnabled(context) || usesRemoteEndpoint(context)) return null
        val runtimeId = RuntimeEnvironments.current(context).id
        val profile = AgentPersistentStorage.configuredProfile(context)
        fun current() = !usesRemoteEndpoint(context) && !explicitlyStopped(context, runtimeId) &&
            AgentPersistentStorage.configuredProfile(context) == profile &&
            RuntimeEnvironments.current(context).id == runtimeId
        return startGate.start(stillRequested = ::current) {
            daemon.prewarmIfInstalled(
                context = context,
                preferredPort = DEFAULT_PORT,
                restart = restart,
                hostProvider = hostProvider,
                runtimeId = runtimeId,
                storageProfile = profile,
                stillRequested = ::current,
            )?.toRunningSession()
        }
    }

    /** Probes whether `dsh` is installed and syncs running state from the Rust host. */
    suspend fun probe(context: Context): Status {
        daemon.probe(context)
        return status.value
    }

    /** Alias for [probe] to keep callers using `refreshInstalled` compatible. */
    suspend fun refreshInstalled(context: Context): Status = probe(context)

    /** Starts an app-owned DSH install; disposing a caller only stops waiting for the result. */
    suspend fun install(
        context: Context,
        forceUpdate: Boolean = false,
        onProgressLine: suspend (String) -> Unit = {},
        origin: RuntimeEnvironmentIdentity? = null,
    ): Result<String> {
        val app = context.applicationContext
        val runtime = daemon.currentSupportedRuntime(app, origin?.id)
            ?.takeIf { origin == null || it.identity == origin }
            ?: return Result.failure(IOException(RustManagedDaemon.UNSUPPORTED_RUNTIME_MSG))
        val completed = CompletableDeferred<Result<String>>()
        var result: Result<String>? = null
        val started = ComponentTasks.start(
            id = ComponentTasks.cliTaskId(runtime.id, "dsh"),
            exclusiveGroup = ComponentTasks.DSH_INSTALL_TASK_GROUP,
            onStart = {
                // Admission is synchronous; the owned task may still be waiting for
                // the daemon's lifecycle mutex. Passive probes cannot hide it.
                synchronized(installProjectionLock) {
                    _installProgress.value = InstallProgress(runtime.id)
                    _status.value = projectDshInstallStatus(daemon.state.value.toStatus(), _installProgress.value)
                }
            },
            onComplete = { failure ->
                val outcome = if (failure == null) checkNotNull(result) else Result.failure(failure)
                synchronized(installProjectionLock) {
                    val progress = _installProgress.value?.takeIf { it.runtimeId == runtime.id }
                        ?: InstallProgress(runtime.id)
                    val error = outcome.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
                    _installProgress.value = progress.copy(finished = true, error = error)
                    _status.value = projectDshInstallStatus(daemon.state.value.toStatus(), _installProgress.value)
                }
                completed.complete(outcome)
            },
        ) {
            RuntimeEnvironments.withUse(runtime) {
                result = daemon.install(app, forceUpdate, onProgressLine, targetRuntime = runtime)
            }
        }
        if (!started) return Result.failure(IOException("DSH 已有安装任务正在进行"))
        return completed.await()
    }

    private fun publishInstallStage(progress: InstallProgress) {
        synchronized(installProjectionLock) {
            if (_installProgress.value?.let { !it.finished && it.runtimeId == progress.runtimeId } == true) {
                _installProgress.value = progress
            }
        }
    }

    private const val DSH_LAUNCHER_SCRIPT =
        "#!/bin/sh\n" +
        "set -e\n" +
        "base=\$(CDPATH= cd -- \"\$(dirname -- \"\$0\")/..\" && pwd)\n" +
        "entry=\"\$base/node_modules/.bin/dsh\"\n" +
        "if [ ! -e \"\$entry\" ]; then\n" +
        "    echo \"DeepSeek Harness package is incomplete: missing \$entry\" >&2\n" +
        "    exit 127\n" +
        "fi\n" +
        "if ! command -v node >/dev/null 2>&1; then\n" +
        "    echo \"Node.js is required to run dsh. Install a version supported by your DSH package.\" >&2\n" +
        "    exit 127\n" +
        "fi\n" +
        "exec node \"\$entry\" \"\$@\"\n"

    private fun deleteTreeNoFollow(dir: File) {
        val root = dir.toPath()
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
        runCatching {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    private suspend fun installViaSharedStore(
        context: Context,
        runtime: RuntimeEnvironment,
        forceUpdate: Boolean,
        baseEnv: Map<String, String>,
        onProgressLine: suspend (String) -> Unit,
    ): Result<String>? {
        val app = context.applicationContext
        if (!SharedTools.supported(app)) return null
        val env = SharedTools.installedEnvironment(app, runtime.id) ?: return null

        if (!forceUpdate) {
            publishInstallStage(InstallProgress(runtime.id, InstallStage.CACHE))
            onProgressLine("正在检查公共软件仓库中的 DSH 缓存…")
            val cached = RuntimeEnvironments.withUse(runtime) {
                SharedTools.deployCli(app, "dsh", env, requestedVersion = null, action = "import",
                    targetRuntime = runtime, verifyExecution = true,
                    onImported = { publishInstallStage(InstallProgress(runtime.id, InstallStage.IMPORT, it.version)) })
            }
            val executable = DshNpmInstall.verifiedImportPath(cached, runtime.id)
            if (executable != null) {
                onProgressLine(cached.message.ifBlank { "已从公共软件仓库离线导入 dsh 到 ${env.title}" })
                return Result.success(executable)
            }
            onProgressLine("公共软件仓库暂无兼容 ${env.title} 的 DSH 缓存，将下载独立包并归档…")
        }

        val installEnv = baseEnv.toMutableMap().apply {
            if (get("NODE_OPTIONS").isNullOrBlank()) {
                put("NODE_OPTIONS", "--max-old-space-size=2048")
            }
        }
        val node = runCatching { runtime.resolveExecutable("node", runtime.homePath, installEnv) }.getOrNull()
        val npm = runCatching { runtime.resolveExecutable("npm", runtime.homePath, installEnv) }.getOrNull()
        if (node.isNullOrBlank() || npm.isNullOrBlank()) {
            return Result.failure(IOException(app.getString(com.agclio.core.platform.R.string.dsh_install_npm_required)))
        }

        val guestStagePath = "${runtime.homePath}/.cache/agclio-dsh-stage-${UUID.randomUUID()}"
        val hostStageDir = RuntimeEnvironments.guestHostFile(app, runtime, guestStagePath)
            ?: return Result.failure(IOException("无法解析 DSH 暂存目录：$guestStagePath"))

        return try {
            val publishedVersion = RuntimeEnvironments.withUse(runtime) {
                Files.createDirectories(hostStageDir.toPath())
                val hasExplicitRegistry = installEnv.keys.any { it.equals("npm_config_registry", ignoreCase = true) }
                val registries: List<String?> = when {
                    hasExplicitRegistry -> listOf(null)
                    else -> LinuxImageSources.npmRegistries()
                }
                var lastFailure: String? = null
                var installedOk = false
                var attemptedLibatomicRepair = false
                publishInstallStage(InstallProgress(runtime.id, InstallStage.DOWNLOAD))
                for ((idx, registry) in registries.withIndex()) {
                    val sourceLabel = registry ?: "自定义 npm registry"
                    onProgressLine("正在从 $sourceLabel 下载 $NPM_PACKAGE…")
                    fun buildInstallArgv(engineFlags: List<String>) = buildList {
                        add(npm)
                        add("install")
                        add("--prefix")
                        add(guestStagePath)
                        if (registry != null) {
                            add("--registry")
                            add(registry)
                        }
                        addAll(engineFlags)
                        add("--no-audit")
                        add("--no-fund")
                        add("--no-update-notifier")
                        add("--prefer-offline")
                        add("--progress=false")
                        add("--loglevel=http")
                        add("--fetch-retries=3")
                        add("--fetch-retry-mintimeout=2000")
                        add("--fetch-retry-maxtimeout=10000")
                        add("$NPM_PACKAGE@latest")
                    }
                    var result = runtime.executeArgvLive(
                        argv = buildInstallArgv(DshNpmInstall.engineOptions),
                        workingDir = runtime.homePath,
                        environment = installEnv,
                    ) { line -> onProgressLine(redactRuntimeDiagnostic(line)) }
                    if (result.exitCode == 0) {
                        installedOk = true
                        break
                    }
                    var output = redactRuntimeDiagnostic(result.output)
                    if (!attemptedLibatomicRepair && NativeToolPackages.isMissingLibatomicError(output)) {
                        attemptedLibatomicRepair = true
                        onProgressLine("检测到缺少 libatomic.so.1，正在自动补齐系统运行库并重试…")
                        val repaired = NativeToolPackages.ensureNodeSharedLibrary(
                            context = app,
                            runtime = runtime,
                            forceInstall = true,
                            onLine = onProgressLine,
                        )
                        if (repaired) {
                            val retryResult = runtime.executeArgvLive(
                                argv = buildInstallArgv(DshNpmInstall.engineOptions),
                                workingDir = runtime.homePath,
                                environment = installEnv,
                            ) { line -> onProgressLine(redactRuntimeDiagnostic(line)) }
                            if (retryResult.exitCode == 0) {
                                installedOk = true
                                break
                            }
                            result = retryResult
                            output = redactRuntimeDiagnostic(retryResult.output)
                        }
                    }
                    val engineMismatch = DshNpmInstall.engineMismatchDetails(output)
                    if (engineMismatch != null) {
                        onProgressLine("Node.js 版本与 engines 不匹配，正在跳过严格校验重试…")
                        val relaxedResult = runtime.executeArgvLive(
                            argv = buildInstallArgv(DshNpmInstall.relaxedEngineOptions),
                            workingDir = runtime.homePath,
                            environment = installEnv,
                        ) { line -> onProgressLine(redactRuntimeDiagnostic(line)) }
                        if (relaxedResult.exitCode == 0) {
                            installedOk = true
                            break
                        }
                        result = relaxedResult
                        output = redactRuntimeDiagnostic(relaxedResult.output)
                        val message = app.getString(com.agclio.core.platform.R.string.dsh_install_engine_mismatch)
                        throw IOException(if (engineMismatch.isEmpty()) message else "$message\n$engineMismatch")
                    }
                    lastFailure = "安装 $NPM_PACKAGE 失败 (exit=${result.exitCode}): ${output.takeLast(300)}"
                    if (idx + 1 < registries.size) {
                        onProgressLine("从 $sourceLabel 下载失败 (exit=${result.exitCode})，自动切换下一个镜像源重试…")
                    }
                }
                if (!installedOk) {
                    throw IOException(lastFailure ?: "安装 $NPM_PACKAGE 失败")
                }
                val pkgFile = File(hostStageDir, "node_modules/@deepseek-ai/dsh/package.json")
                val binEntry = File(hostStageDir, "node_modules/.bin/dsh")
                if (!pkgFile.isFile || !Files.exists(binEntry.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    throw IOException("npm 安装完成但缺少 @deepseek-ai/dsh 完整包结构")
                }
                val detectedVersion = runCatching {
                    JSONObject(pkgFile.readText(Charsets.UTF_8)).optString("version").takeIf { it.isNotBlank() }
                }.getOrNull()
                publishInstallStage(InstallProgress(runtime.id, InstallStage.ARCHIVE, detectedVersion))
                val binDir = File(hostStageDir, "bin")
                Files.createDirectories(binDir.toPath())
                val launcher = File(binDir, "dsh")
                launcher.writeText(DSH_LAUNCHER_SCRIPT, Charsets.UTF_8)
                check(launcher.setExecutable(true, true)) { "无法设置 dsh 启动脚本可执行权限" }
                onProgressLine("下载完成（${detectedVersion ?: "unknown"}），正在归档到公共软件仓库…")
                SharedTools.captureDshPackageToStore(app, env, hostStageDir, detectedVersion)
            }
            publishInstallStage(InstallProgress(runtime.id, InstallStage.IMPORT, publishedVersion))
            onProgressLine("已写入公共软件仓库 $publishedVersion，正在导入到 ${env.title}…")
            val imported = RuntimeEnvironments.withUse(runtime) {
                SharedTools.deployCli(app, "dsh", env, publishedVersion, action = if (forceUpdate) "update" else "install",
                    targetRuntime = runtime, verifyExecution = true)
            }
            val executable = checkNotNull(DshNpmInstall.verifiedImportPath(imported, runtime.id)) {
                imported.message.ifBlank { "导入 DSH 到 ${env.title} 失败" }
            }
            onProgressLine("已导入 dsh $publishedVersion 到 ${env.title}")
            Result.success(executable)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        } finally {
            deleteTreeNoFollow(hostStageDir)
        }
    }


    /**
     * Ensures the Rust-hosted `dsh web` daemon is running on loopback for the current runtime
     * and returns its active [RunningSession] (including the one-time launch token).
     */
    suspend fun ensureStarted(
        context: Context,
        preferredPort: Int = DEFAULT_PORT,
        autoInstallIfMissing: Boolean = false,
        userInitiated: Boolean = true,
        runtimeId: String? = null,
        stillRequested: () -> Boolean = { true },
    ): RunningSession {
        val target = runtimeId ?: RuntimeEnvironments.current(context).id
        val profile = AgentPersistentStorage.configuredProfile(context)
        fun current() = stillRequested() && AgentPersistentStorage.configuredProfile(context) == profile &&
            (runtimeId != null || RuntimeEnvironments.current(context).id == target)
        return startGate.start(stillRequested = {
            current() && (userInitiated || mayConnectPassively(context))
        }) {
            if (userInitiated) LocalAgentLifecycleSignal.userStart(context, AgentKind.DSH, target)
            daemon.ensureStarted(
                context = context,
                preferredPort = preferredPort,
                autoInstallIfMissing = autoInstallIfMissing,
                runtimeId = target,
                storageProfile = profile,
                stillRequested = ::current,
            ).toRunningSession()
        } ?: throw ExplicitlyStopped()
    }

    /** Alias for [ensureStarted] to keep callers using `ensureRunning` compatible. */
    suspend fun ensureRunning(
        context: Context,
        preferredPort: Int = DEFAULT_PORT,
        autoInstallIfMissing: Boolean = false
    ): RunningSession = ensureStarted(
        context = context,
        preferredPort = preferredPort,
        autoInstallIfMissing = autoInstallIfMissing,
    )

    /** Stops the Rust-hosted local `dsh web` daemon if running. */
    suspend fun stopExplicitly(context: Context) {
        val runtimeId = RuntimeEnvironments.current(context).id
        startGate.stop() {
            LocalAgentLifecycleSignal.manualStop(context, AgentKind.DSH, runtimeId)
            daemon.stop(runtimeId)
        }
    }

    internal suspend fun stop(
        runtimeId: String,
        expectedHost: RustLocalBridge.Session? = null,
        nativeExecutionId: String? = null,
        stillRequested: () -> Boolean = { true },
    ) = startGate.stop() {
        daemon.stop(runtimeId, stillRequested = stillRequested,
            expectedHost = expectedHost, nativeExecutionId = nativeExecutionId)
    }

    suspend fun restart(
        context: Context,
        runtimeId: String,
        profile: String,
        expectedGeneration: String?,
        preferredPort: Int = DEFAULT_PORT,
        stillRequested: () -> Boolean = { true },
    ): RunningSession {
        fun current() = stillRequested() && !usesRemoteEndpoint(context) &&
            !com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() &&
            AgentPersistentStorage.configuredProfile(context) == profile &&
            RuntimeEnvironments.current(context).id == runtimeId
        return startGate.start(stillRequested = ::current) {
            val expected = daemon.currentSession(runtimeId)
            check(expected != null && expectedGeneration != null &&
                expected.profile == profile && expected.generation == expectedGeneration) {
                "DSH runtime generation changed"
            }
            LocalAgentLifecycleSignal.userStart(context, AgentKind.DSH, runtimeId)
            daemon.restart(context, preferredPort = preferredPort, runtimeId = runtimeId,
                storageProfile = profile, expected = expected, stillRequested = ::current).toRunningSession()
        } ?: throw ExplicitlyStopped()
    }

    internal fun recoveryRuntimeIds(host: RustLocalBridge.Session): Set<String> =
        daemon.recoveryRuntimeIds(host)

    internal fun retireHostBindings(host: RustLocalBridge.Session?) =
        daemon.retireHostBindings(host)

    private fun RustManagedDaemon.State.toStatus(): Status = Status(
        phase = when (phase) {
            RustManagedDaemon.Phase.STOPPED -> Phase.STOPPED
            RustManagedDaemon.Phase.INSTALLING -> Phase.INSTALLING
            RustManagedDaemon.Phase.STARTING -> Phase.STARTING
            RustManagedDaemon.Phase.RUNNING -> Phase.RUNNING
            RustManagedDaemon.Phase.ERROR -> Phase.ERROR
        },
        installed = installed,
        missingExecutable = missingExecutable,
        binaryPath = binaryPath,
        runtimeId = runtimeId,
        baseUrl = baseUrl,
        authority = authority,
        callbackOrigin = callbackOrigin,
        port = port,
        error = error,
        recentLogs = recentLogs,
    )

    private fun RustManagedDaemon.NativeSession.toRunningSession(): RunningSession = RunningSession(
        baseUrl = baseUrl,
        authority = authority,
        callbackOrigin = callbackOrigin,
        launchToken = launchToken,
        port = port,
        runtimeId = runtimeId,
        profile = profile,
        generation = generation,
    )
}
