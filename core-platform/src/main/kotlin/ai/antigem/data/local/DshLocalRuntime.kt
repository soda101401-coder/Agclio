package ai.antigem.data.local

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.preferences.AppRuntimeStrategyPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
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

    /**
     * Cordis `--patch` rows disabling browser-only and desktop-GUI plugins from
     * `@deepseek-ai/dsh-web-app/cordis.patch.yml` when [isHeadlessFastBootEnabled] is on.
     *
     * `@deepseek-ai/cordis-plugin-include`'s `applyPatches` skips unknown IDs with a warning,
     * so this overlay stays forward/backward-compatible across `@deepseek-ai/dsh` versions.
     */
    /**
     * Always-safe rows disabled even when full official Web UI is kept enabled:
     * - `client-hmr`: dev-only 500ms `statSync` file poller for live-reloading edited frontend bundles
     *   (burns PRoot `ptrace` CPU/battery continuously on Android with zero user-facing function).
     * - `desktop-product-telemetry`: desktop OTEL product telemetry.
     */
    private val ALWAYS_SAFE_DISABLED_ROW_IDS = listOf(
        "hmr",
        "client-hmr",
        "desktop-product-telemetry",
    )

    private val HEADLESS_WEB_DISABLED_ROW_IDS = listOf(
        "modules",
        "open-in-app",
        "directory-picker",
        "product-analytics",
        "cordis-client-runner",
        "locale",
        "shortcuts",
        "resources",
        "entry-customization",
        "ui-file-actions",
        "ui-context-menu",
        "ui-open-in-app",
        "ui-settings-account",
        "ui-account-notifications",
        "ui-theme",
        "ui-shortcuts",
        "ui-layout",
        "ui-renderer",
        "ui-session",
        "ui-sidebar",
        "ui-sidebar-right",
        "ui-sidebar-documentpreview",
        "ui-sidebar-browser",
        "ui-sidebar-terminal",
        "ui-sidebar-files",
        "ui-settings",
        "ui-settings-general",
        "ui-settings-models",
        "ui-plugin-manager",
        "ui-settings-plugin-inventory",
        "ui-conversation",
        "ui-approval",
        "ui-chat",
        "ui-brand-official",
        "ui-attachment",
        "ui-file-drag",
        "ui-tool",
        "ui-cordis",
        "ui-deliverables",
        "ui-workspace",
        "ui-workflow-run",
        "ui-input-trigger",
        "ui-commands",
        "ui-skill",
        "ui-agent-team",
        "ui-subagent",
        "ui-reference",
        "ui-secret-mask",
        "ui-jobs",
        "ui-schedule",
        "ui-goal",
        "ui-message-feedback",
        "ui-model-selection",
        "ui-permission",
        "ui-agent-preset",
        "ui-settings-session-log",
        "ui-settings-plugins",
        "ui-settings-shell",
        "ui-settings-agent-loop",
        "ui-settings-subagent",
        "ui-settings-web-search",
        "ui-plan",
        "ui-user-questions",
        "ui-trajectory",
        "terminal-controller",
        "session-log-download",
        "message-feedback",
        "cordis-host-runner",
        "cordis-inspect-providers",
    )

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
        val runtimeId: String
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val startGate = DshRuntimeStartGate()

    class ExplicitlyStopped : IOException("本地 DSH 已停止")

    fun wasExplicitlyStopped(): Boolean = startGate.wasExplicitlyStopped

    private fun explicitlyStopped(context: Context, runtimeId: String): Boolean =
        LocalAgentLifecycleSignal.key(AgentPersistentStorage.activeProfile(context), runtimeId, AgentKind.DSH) in
            AppRuntimeStrategyPreferences.explicitlyStopped(context)

    fun mayConnectPassively(context: Context): Boolean {
        val runtimeId = RuntimeEnvironments.current(context).id
        return !wasExplicitlyStopped() && !explicitlyStopped(context, runtimeId) &&
            (daemon.currentSession(runtimeId) != null || LocalAgentLifecycleSignal.isFocused(AgentKind.DSH, runtimeId))
    }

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
        val disabledRows = buildList {
            addAll(ALWAYS_SAFE_DISABLED_ROW_IDS)
            if (isHeadlessFastBootEnabled(context)) {
                addAll(HEADLESS_WEB_DISABLED_ROW_IDS)
            }
            for (module in disabledOptionalModules(context)) {
                addAll(module.rowIds)
            }
        }.distinct()
        if (disabledRows.isEmpty()) return null

        val yaml = buildString {
            appendLine("# Generated by Agclio: user-selected dsh web startup trim overlay.")
            for (rowId in disabledRows) {
                appendLine("- id: $rowId")
                appendLine("  disabled: true")
            }
        }
        val guestDshHome = AgentPersistentStorage.guestAgentDir(context, runtime, AgentPersistentStorage.AgentScope.DSH)
        val guestPatchPath = "$guestDshHome/$STARTUP_PATCH_FILENAME"
        return runCatching {
            AgentPersistentStorage.withAgentLock(context, AgentPersistentStorage.AgentScope.DSH) {
                val hostDir = AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.DSH)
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

    private val daemon = RustManagedDaemon(
        spec = RustManagedDaemon.Spec(
            id = "dsh",
            displayName = "DeepSeek Harness (dsh)",
            cliName = "dsh",
            processLabel = "dsh web",
            npmPackage = NPM_PACKAGE,
            apiPrefix = "/api/local/dsh",
            defaultPort = DEFAULT_PORT,
            strippedEnvKeys = setOf(DEEPSEEK_API_KEY_ENV),
            defaultEnv = { mapOf("DSH_TELEMETRY_DISABLED" to "1") },
            defaultEnvForRuntime = { context, runtime ->
                mapOf(
                    "DSH_HOME" to AgentPersistentStorage.guestAgentDir(context, runtime, AgentPersistentStorage.AgentScope.DSH),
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
        onStateChanged = { _status.value = it.toStatus() },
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
        daemon.currentSession(RuntimeEnvironments.current(context).id)?.toRunningSession()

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
        return startGate.start(userInitiated = false, stillRequested = {
            !explicitlyStopped(context, runtimeId) && RuntimeEnvironments.current(context).id == runtimeId
        }) {
            daemon.prewarmIfInstalled(
                context = context,
                preferredPort = DEFAULT_PORT,
                restart = restart,
                hostProvider = hostProvider,
            )?.toRunningSession()
        }
    }

    /** Probes whether `dsh` is installed and syncs running state from the Rust host. */
    suspend fun probe(context: Context): Status =
        daemon.probe(context).toStatus()

    /** Alias for [probe] to keep callers using `refreshInstalled` compatible. */
    suspend fun refreshInstalled(context: Context): Status = probe(context)

    /** Installs or updates `@deepseek-ai/dsh` via the shared component store and imports it into the active environment. */
    suspend fun install(
        context: Context,
        forceUpdate: Boolean = false,
        onProgressLine: suspend (String) -> Unit = {}
    ): Result<String> = daemon.install(context, forceUpdate, onProgressLine)

    const val DSH_EXDEV_PREVIEW_VERSION = DshExdevPreview.VERSION

    fun supportsExdevPreview(context: Context, runtime: RuntimeEnvironment): Boolean =
        DshExdevPreview.supported(context, runtime)

    suspend fun stageExdevPreview(context: Context, runtime: RuntimeEnvironment): Result<String> =
        DshExdevPreview.stage(context, runtime) { target ->
            installViaSharedStore(context, target, true, emptyMap(), {}, exdevPreview = true)
        }

    suspend fun selectExdevPreview(context: Context, runtime: RuntimeEnvironment, enable: Boolean): Result<String> =
        DshExdevPreview.select(context, runtime, enable, daemon)

    private const val DSH_LAUNCHER_SCRIPT =
        "#!/bin/sh\n" +
        "set -e\n" +
        "base=\$(CDPATH= cd -- \"\$(dirname -- \"\$0\")/..\" && pwd)\n" +
        "entry=\"\$base/node_modules/.bin/dsh\"\n" +
        "if [ ! -e \"\$entry\" ]; then\n" +
        "    echo \"DeepSeek Harness (dsh) package is incomplete: missing \$entry\" >&2\n" +
        "    exit 127\n" +
        "fi\n" +
        "if ! command -v node >/dev/null 2>&1; then\n" +
        "    echo \"Node.js is required to run dsh. Install Node.js 20+ first.\" >&2\n" +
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
        exdevPreview: Boolean = false,
    ): Result<String>? {
        val app = context.applicationContext
        if (!SharedTools.supported(app)) return null
        val env = SharedTools.installedEnvironment(app, runtime.id) ?: return null

        if (!forceUpdate && !exdevPreview) {
            onProgressLine("正在检查公共软件仓库中的 DSH 缓存…")
            val cached = SharedTools.importCliToEnvironment(app, "dsh", env, force = true)
            if (cached.success && !cached.executablePath.isNullOrBlank()) {
                onProgressLine(cached.message.ifBlank { "已从公共软件仓库离线导入 dsh 到 ${env.title}" })
                return Result.success(cached.executablePath)
            }
            if (cached.missingInStore) {
                onProgressLine("公共软件仓库暂无兼容 ${env.title} 的 DSH 缓存，将下载独立包并归档…")
            }
        }

        val installEnv = baseEnv.toMutableMap().apply {
            if (get("NODE_OPTIONS").isNullOrBlank()) {
                put("NODE_OPTIONS", "--max-old-space-size=2048")
            }
        }
        val npm = runCatching { runtime.resolveExecutable("npm", runtime.homePath, installEnv) }.getOrNull()
            ?: return Result.failure(IOException("未在运行环境中找到 npm，请先安装 Node.js 20+"))

        val guestStagePath = "${runtime.homePath}/.cache/agclio-dsh-stage-${UUID.randomUUID()}"
        val hostStageDir = RuntimeEnvironments.guestHostFile(app, runtime, guestStagePath)
            ?: return Result.failure(IOException("无法解析 DSH 暂存目录：$guestStagePath"))

        return try {
            val publishedVersion = RuntimeEnvironments.withUse(runtime) {
                Files.createDirectories(hostStageDir.toPath())
                if (exdevPreview) {
                    Files.writeString(File(hostStageDir, "package.json").toPath(),
                        """{"name":"agclio-dsh-exdev-preview","version":"0.0.0","private":true}""",
                        java.nio.file.StandardOpenOption.CREATE_NEW)
                }
                val hasExplicitRegistry = installEnv.keys.any { it.equals("npm_config_registry", ignoreCase = true) }
                val registries: List<String?> = when {
                    exdevPreview -> listOf("https://registry.npmjs.org")
                    hasExplicitRegistry -> listOf(null)
                    else -> LinuxImageSources.npmRegistries()
                }
                var lastFailure: String? = null
                var installedOk = false
                for ((idx, registry) in registries.withIndex()) {
                    val sourceLabel = registry ?: "自定义 npm registry"
                    onProgressLine("正在从 $sourceLabel 下载 $NPM_PACKAGE 到独立目录（完成后自动归档至公共软件仓库）…")
                    val argv = buildList {
                        add(npm)
                        add("install")
                        add("--prefix")
                        add(guestStagePath)
                        if (registry != null) {
                            add("--registry")
                            add(registry)
                        }
                        add("--no-audit")
                        add("--no-fund")
                        add("--no-update-notifier")
                        add("--prefer-offline")
                        add("--progress=false")
                        add("--loglevel=http")
                        add("--fetch-retries=3")
                        add("--fetch-retry-mintimeout=2000")
                        add("--fetch-retry-maxtimeout=10000")
                        if (exdevPreview) {
                            add("--ignore-scripts")
                            add("--save-exact")
                            add("--strict-ssl=true")
                            add("--include=optional")
                            add("--userconfig=$guestStagePath/.agclio-qa-user-npmrc")
                            add("--globalconfig=$guestStagePath/.agclio-qa-global-npmrc")
                        }
                        val version = if (exdevPreview) DshExdevPreview.UPSTREAM else "latest"
                        add("$NPM_PACKAGE@$version")
                    }
                    val result = runtime.executeArgvLive(
                        argv = argv,
                        workingDir = runtime.homePath,
                        environment = installEnv,
                    ) { line -> onProgressLine(RustManagedDaemon.redactSensitive(line)) }
                    if (result.exitCode == 0) {
                        installedOk = true
                        break
                    }
                    lastFailure = "安装 $NPM_PACKAGE 失败 (exit=${result.exitCode}): ${RustManagedDaemon.redactSensitive(result.output).takeLast(300)}"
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
                if (exdevPreview) {
                    check(detectedVersion == DshExdevPreview.UPSTREAM) { "Wrong DSH preview version" }
                    DshExdevPreview.patchStage(app, hostStageDir)
                }
                val binDir = File(hostStageDir, "bin")
                Files.createDirectories(binDir.toPath())
                val launcher = File(binDir, "dsh")
                launcher.writeText(DSH_LAUNCHER_SCRIPT, Charsets.UTF_8)
                check(launcher.setExecutable(true, true)) { "无法设置 dsh 启动脚本可执行权限" }
                if (exdevPreview) DshExdevPreview.verifyStage(app, runtime, guestStagePath, hostStageDir)
                onProgressLine("下载完成（${detectedVersion ?: "unknown"}），正在归档到公共软件仓库…")
                SharedTools.captureDshPackageToStore(
                    app, env, hostStageDir,
                    if (exdevPreview) DSH_EXDEV_PREVIEW_VERSION else detectedVersion,
                    activate = !exdevPreview,
                )
            }
            if (exdevPreview) return Result.success(publishedVersion)
            onProgressLine("已写入公共软件仓库（$publishedVersion），正在导入到 ${env.title}…")
            val imported = SharedTools.importCliToEnvironment(app, "dsh", env, requestedVersion = publishedVersion, force = true)
            if (!imported.success || imported.executablePath.isNullOrBlank()) {
                return Result.failure(IOException(imported.message.ifBlank { "导入 DSH 到 ${env.title} 失败" }))
            }
            onProgressLine("已导入 dsh $publishedVersion 到 ${env.title}（其他兼容环境可直接离线导入）")
            Result.success(imported.executablePath)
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
        stillRequested: () -> Boolean = { true },
    ): RunningSession = startGate.start(userInitiated, {
        stillRequested() && (userInitiated || mayConnectPassively(context))
    }) {
        if (userInitiated) LocalAgentLifecycleSignal.userStart(context, AgentKind.DSH, RuntimeEnvironments.current(context).id)
        daemon.ensureStarted(
            context = context,
            preferredPort = preferredPort,
            autoInstallIfMissing = autoInstallIfMissing,
        ).toRunningSession()
    } ?: throw ExplicitlyStopped()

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
        startGate.stop(userInitiated = false) {
            LocalAgentLifecycleSignal.manualStop(context, AgentKind.DSH, runtimeId)
            daemon.stop(runtimeId)
        }
    }

    internal suspend fun stop(runtimeId: String) =
        startGate.stop(userInitiated = false) { daemon.stop(runtimeId) }

    suspend fun restart(context: Context, preferredPort: Int = DEFAULT_PORT): RunningSession =
        requireNotNull(startGate.start(userInitiated = true) {
            LocalAgentLifecycleSignal.userStart(context, AgentKind.DSH, RuntimeEnvironments.current(context).id)
            daemon.restart(context, preferredPort = preferredPort).toRunningSession()
        })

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
    )
}
