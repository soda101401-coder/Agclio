package ai.antigem

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import android.app.Application
import kotlinx.coroutines.launch
import ai.antigem.data.adb.AdbConnectManager
import ai.antigem.data.updater.UpdateCheckWorker
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class AgclioApplication : Application(), coil.ImageLoaderFactory, androidx.work.Configuration.Provider {
    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder().build()

    /**
     * Images that live on the bridge (a server's files, attachments) need the security header, which Coil's
     * default client does not send. Only requests to the bridge address get it.
     */
    override fun newImageLoader(): coil.ImageLoader {
        val client = ai.antigem.data.local.SharedHttpClient.root.newBuilder()
            .dns(ai.antigem.data.local.GitHubNetworkHelper.ipv4PreferredDns)
            .addInterceptor { chain ->
                val req = chain.request()
                ai.antigem.data.local.RustPublicServices.route(req)?.let { return@addInterceptor chain.proceed(it) }
                val bridge = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull()
                val sameServer = bridge != null && req.url.host == bridge.host && req.url.port == bridge.port
                chain.proceed(
                    if (sameServer) req.newBuilder()
                        .header(ai.antigem.data.preferences.AuthPreferences.currentFramedHeader, "true")
                        .apply { ai.antigem.data.preferences.AuthPreferences.edgeHeader()?.let { (n, v) -> header(n, v) } }
                        .build()
                    else req
                )
            }
            .build()
        return coil.ImageLoader.Builder(this)
            .okHttpClient(client)
            .diskCache {
                coil.disk.DiskCache.Builder()
                    .directory(cacheDir.resolve("coil_media_cache"))
                    .maxSizeBytes(256L * 1024L * 1024L)
                    .build()
            }
            .components {
                add(ai.antigem.ui.components.DataUriFetcher.Factory())
                add(ai.antigem.ui.components.AgclioMediaFetcher.Factory())
                add(ai.antigem.ui.components.NativeAnimatedImageDecoder.Factory())
                add(coil.decode.SvgDecoder.Factory())
            }
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        // Private Android runtime: only native host hooks, no UI stack,
        // application migrations, remote tunnel or scheduled UI jobs.
        if (ai.antigem.data.local.RuntimeHostService.isRuntimeProcess(this)) {
            ai.antigem.data.local.RuntimeBridgeHooks.executeSessionHostCapability =
                { ctx, req -> AndroidCliHost.execute(ctx.applicationContext as Application, req) }
            ai.antigem.data.preferences.AuthPreferences.configureBuildPorts(
                bridgePort = BuildConfig.BRIDGE_PORT, hubPort = BuildConfig.HUB_PORT
            )
            ai.antigem.data.local.RustCodexRuntime.configure(BuildConfig.RUST_CODEX_PACKAGED)
            return
        }
        // a crash opens the crash screen (with the report) instead of the app just vanishing
        ai.antigem.crash.CrashHandler.install(this)
        // the crash screen's own process needs none of the startup below
        if (ai.antigem.crash.CrashHandler.isCrashProcess(this)) return
        ai.antigem.data.local.LinuxBrowserBridge.attach(this)
        ai.antigem.data.local.GitHubNetworkHelper.observeNetworkChanges(this)
        // Configure build metadata, ports, runtime hooks, and inspector callbacks before hydration
        ai.antigem.data.preferences.ComposerGlowPrefs.init(this)
        ai.antigem.data.preferences.ChatDisplayPrefs.init(this)
        ai.antigem.data.preferences.AppBuildConfig.configure(
            applicationId = BuildConfig.APPLICATION_ID,
            targetAbi = BuildConfig.TARGET_ABI,
            versionCode = BuildConfig.VERSION_CODE,
            versionName = BuildConfig.VERSION_NAME,
            bridgePort = BuildConfig.BRIDGE_PORT,
            hubPort = BuildConfig.HUB_PORT,
            browserMcpPort = BuildConfig.BROWSER_MCP_PORT,
            apkSuffix = BuildConfig.APK_SUFFIX,
            isDebug = BuildConfig.DEBUG,
            sourceCommit = BuildConfig.SOURCE_COMMIT
        )
        ai.antigem.data.preferences.AuthPreferences.configureBuildPorts(
            bridgePort = BuildConfig.BRIDGE_PORT,
            hubPort = BuildConfig.HUB_PORT
        )
        val memory = ai.antigem.data.memory.AgentMemory
        ai.antigem.data.local.RuntimeBridgeHooks.apply {
            readNativeMemoryPolicy = { ctx ->
                memory.init(ctx)
                if (memory.extractMode.value != "opencode") null else {
                    val primary = memory.opencodeModel.value.trim().ifBlank { "deepseek-v4.1-flash-free" }
                    val models = (listOf(primary) + if (memory.opencodeFallback.value)
                        memory.OPENCODE_FREE_MODELS.map { it.first } else emptyList()).distinct()
                    ai.antigem.data.local.RuntimeBridgeHooks.NativeMemoryPolicy(models,
                        ai.antigem.domain.model.AgentKind.entries.filter(memory::canWrite)
                            .map { it.name.lowercase(java.util.Locale.ROOT) }.toSet())
                }
            }
            nativeMemoryChanges = listOf(memory.enabled, memory.agents, memory.writeAgents,
                memory.extractMode, memory.opencodeModel, memory.opencodeFallback).map { flow -> flow.map { Unit } }.merge()
            executeSessionHostCapability = { ctx, req -> AndroidCliHost.execute(ctx.applicationContext as Application, req) }
            notifyLocalStopped = { ai.antigem.data.remote.AgyBridgeService.instance.notifyLocalStopped() }
            remoteAutoStart = { ctx -> ai.antigem.data.remote.RemoteServerManager.autoStart(ctx) }
            remoteStart = { ctx, force -> ai.antigem.data.remote.RemoteServerManager.start(ctx, force) }
            remoteStop = { ai.antigem.data.remote.RemoteServerManager.stop() }
            remoteDisconnect = { ai.antigem.data.remote.RemoteServerManager.disconnect() }
            remoteRestart = { ctx -> ai.antigem.data.remote.RemoteServerManager.restart(ctx) }
            remoteStopCompletely = { ai.antigem.data.remote.RemoteServerManager.stopCompletely() }
            onAppForegroundedRemote = { ctx -> ai.antigem.data.remote.RemoteServerManager.onAppForegrounded(ctx) }
            evictHttpConnections = { ai.antigem.data.remote.AgyBridgeService.instance.evictIdleConnections() }
            friendlyError = { err -> ai.antigem.data.remote.RemoteServerManager.friendly(err) }
        }
        // loads the saved server addresses, Remote mode and the SSH key into memory before anything connects
        ai.antigem.data.preferences.AuthPreferences.getInstance(this)
        ai.antigem.data.session.RustBridgeControlStore.initializeAgyCloud(this)
        ai.antigem.data.local.RustCodexRuntime.configure(BuildConfig.RUST_CODEX_PACKAGED)
        ai.antigem.data.remote.DataUiBridge.showToast = { message, isError, isSuccess ->
            val type = when {
                isError -> ai.antigem.ui.components.ChatToastType.ERROR
                isSuccess -> ai.antigem.ui.components.ChatToastType.SUCCESS
                else -> ai.antigem.ui.components.ChatToastType.INFO
            }
            ai.antigem.ui.components.AppToastHelper.showToast(message, type)
        }
        ai.antigem.data.remote.DataUiBridge.onWebViewRendererGone = { view ->
            ai.antigem.ui.components.ChatWebViewCache.onRendererGone(view)
        }
        ai.antigem.data.remote.DataUiBridge.downloadRemoteFile = { remotePath, dest, onProgress ->
            val r = ai.antigem.data.files.FileExplorerApi.download(remotePath, dest, onProgress)
            r.ok to r.error
        }
        ai.antigem.data.remote.DataUiBridge.localBridgeDefaultPortProvider = {
            ai.antigem.data.remote.AndroidLocalBridgeServer.DEFAULT_PORT
        }
        ai.antigem.data.remote.DataUiBridge.localBridgeBoundPortProvider = {
            ai.antigem.data.remote.AndroidLocalBridgeServer.instance.boundPort
        }
        ai.antigem.data.adb.DeviceBridgeHooks.apply {
            remoteExec = { command, timeoutMs ->
                val s = ai.antigem.data.remote.RemoteServerManager.controlSession()
                if (s == null) -1 to "未连接远程服务器"
                else runCatching {
                    ai.antigem.data.remote.RemoteServerManager.exec(s, "( $command ) < /dev/null", timeoutMs.toLong())
                }.getOrElse { -1 to (it.message ?: "执行失败") }
            }
            installServerAdb = { ai.antigem.data.remote.AdbTunnel.installServerAdb() }
            connectServerAdb = { ctx, port -> ai.antigem.data.remote.AdbTunnel.connectServer(ctx, port) }
            disconnectServerAdb = { ctx -> ai.antigem.data.remote.AdbTunnel.disconnectServer(ctx) }
            pairServerAdb = { ctx, code, port -> ai.antigem.data.remote.AdbTunnel.pairServer(ctx, code, port) }
        }
        ai.antigem.data.remote.DataUiBridge.stopForegroundService = { ctx ->
            ai.antigem.data.service.AgclioService.stop(ctx)
        }
        ai.antigem.data.automation.LocalAutomationHooks.wake = { ctx, done ->
            // The original alarm callback may have a legitimate start exemption.
            // Do not assume WorkManager retains it after an arbitrary queue delay.
            if(ai.antigem.data.automation.LocalAutomationScheduler.needsNativeWake(ctx)) {
                runCatching { ai.antigem.data.service.AgclioService.startAutomationWake(ctx) }
            }
            LocalAutomationWorker.enqueue(ctx, done)
        }
        ai.antigem.data.automation.LocalAutomationHooks.ensureForeground =
            ai.antigem.data.service.AgclioService.Companion::awaitAutomationForeground
        ai.antigem.data.agent.BackgroundChatTurn.ensureForeground = { context ->
            val mode = ai.antigem.data.preferences.AndroidHostModePreferences.mode(context).value
            // A new retained chat is a real request; in on-demand mode do not let a stale
            // isRunning observation race the previous idle service stop.
            if (mode == ai.antigem.data.preferences.AndroidHostMode.CONTINUOUS &&
                ai.antigem.data.service.AgclioService.isRunning) true
            else runCatching { ai.antigem.data.service.AgclioService.start(context); true }.getOrDefault(false)
        }
        ai.antigem.ui.components.CodeBlockHooks.commandRunDialog = { cmd, onDismiss ->
            ai.antigem.ui.components.ChatCommandRunDialog(command = cmd, onDismiss = onDismiss)
        }
        ai.antigem.data.remote.LocalMcpRegistry.register(object : ai.antigem.data.remote.LocalMcpEndpointProvider {
            override val endpoint = ai.antigem.data.remote.AndroidLocalBridgeServer.McpEndpoint.THEME
            override fun instructions(context: android.content.Context?): String = ai.antigem.theme.ThemeMcp.INSTRUCTIONS
            override suspend fun tools(context: android.content.Context) = ai.antigem.theme.ThemeMcp.tools()
            override fun canHandleTool(toolName: String): Boolean = toolName.startsWith("theme_")
            override suspend fun callTool(context: android.content.Context, toolName: String, args: org.json.JSONObject) =
                ai.antigem.theme.ThemeMcp.call(toolName, args)
        })
        ai.antigem.data.remote.LocalMcpRegistry.register(ai.antigem.data.webpreview.WebPreviewMcp)
        // the chosen light / dark themes and the custom ones, before the first screen draws
        ai.antigem.theme.ThemeManager.onThemeColorsApplied = { colors ->
            ai.antigem.theme.ThemeTerminal.apply(colors)
        }
        ai.antigem.theme.ThemeManager.init(this)
        ai.antigem.data.local.LocalAgentLifecycleSignal.install(this)
        // Non-UI-blocking startup initialization runs sequentially off the main thread.
        applicationScope.launch {
            runStartupStep("LinuxMaintenanceRecovery") {
                ai.antigem.data.local.LinuxEnvironmentManager.recoverInterruptedOnStartup(applicationContext)
            }
            runStartupStep("LocalCliJobs") { ai.antigem.data.local.LocalCliJobs.initialize(applicationContext) }
            runStartupStep("RustPublicServices") {
                ai.antigem.data.local.RustPublicServices.initialize(applicationContext)
                ai.antigem.data.remote.RemoteServerManager.initContext(applicationContext)
                ai.antigem.data.local.observeRemoteRustConnection(applicationContext)
            }
            runStartupStep("LocalSkillsService") { ai.antigem.data.local.LocalSkillsService.initialize(applicationContext) }
            runStartupStep("BackgroundChatTurn") { ai.antigem.data.agent.BackgroundChatTurn.initialize(applicationContext) }
            // Reconnects adb when Wireless debugging turns back on (it gets a new port every time)
            runStartupStep("LinuxShizukuBridge") { ai.antigem.data.adb.LinuxShizukuBridge.attach(this@AgclioApplication) }
            runStartupStep("AdbConnectManager") { AdbConnectManager.init(applicationContext) }
            // Initialize local independent Linux runtime selection and network observers
            runStartupStep("RuntimeEnvironments") { ai.antigem.data.local.RuntimeEnvironments.initialize(applicationContext) }
            runStartupStep("SshSessionFactory") { ai.antigem.data.ssh.SshSessionFactory.init(applicationContext) }
            runStartupStep("UpdateCheckWorker") { UpdateCheckWorker.schedule(applicationContext) }
            runStartupStep("LocalAutomationScheduler") {
                ai.antigem.data.automation.LocalAutomationScheduler.initialize(applicationContext)
            }
            runStartupStep("NativeTeamEvents") { ai.antigem.data.agent.team.NativeTeamRuntime.get(this@AgclioApplication) }
            runStartupStep("LocalServerManagerPrewarm") {
                // An Alarm/Worker may cold-start the Application without any visible Activity.
                // In on-demand mode that wake must not prewarm every CLI; MainActivity and native
                // task admission already start their own actual owner through the same route.
                val mode = ai.antigem.data.preferences.AndroidHostModePreferences.mode(applicationContext).value
                if (mode == ai.antigem.data.preferences.AndroidHostMode.CONTINUOUS ||
                    ai.antigem.data.local.LocalAgentLifecycleSignal.window.value.foreground) {
                    ai.antigem.data.local.LocalServerManager.autoStartOnAppLaunch(applicationContext)
                }
            }
            runStartupStep("ExternalMcpGateway") {
                ai.antigem.data.remote.ExternalMcpGateway.configure(
                    context = applicationContext,
                    agentBridge = ai.antigem.data.remote.AppExternalMcpAgentBridge(this@AgclioApplication),
                    checkPermission = { check ->
                        val status = ai.antigem.data.automation.LocalAutomationPermissions.check(applicationContext)
                        when (check) {
                            ai.antigem.data.remote.ExternalMcpGateway.Check.ALARM -> status.canScheduleExactAlarms
                            ai.antigem.data.remote.ExternalMcpGateway.Check.NOTIFICATIONS -> status.notificationsEnabled
                            ai.antigem.data.remote.ExternalMcpGateway.Check.BATTERY -> status.ignoringBatteryOptimizations
                        }
                    }
                )
                ai.antigem.data.remote.ExternalMcpGateway.autoStartIfEnabled()
            }
        }
    }

    private val applicationScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // A headless terminal/DNS process must not load UI caches merely
        // because Android delivers the same memory callback to its Application.
        if (ai.antigem.data.local.RuntimeHostService.isRuntimeProcess(this)) return
        // Android 14+ (API 34+) dispatches TRIM_MEMORY_UI_HIDDEN and TRIM_MEMORY_BACKGROUND
        // instead of the deprecated TRIM_MEMORY_RUNNING_* levels.
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            runCatching { ai.antigem.ui.components.VideoThumbnailCache.clear() }
            runCatching { coil.Coil.imageLoader(this).memoryCache?.clear() }
        }
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            runCatching { ai.antigem.data.remote.HubMediaResolver.clearRamCache() }
            // Only release shared projections. A live chat retains its own parsed rows.
            runCatching { ai.antigem.ui.chat.ChatFeedCache.clear() }
            runCatching { ai.antigem.ui.components.CodeBlockCache.trimMemory() }
            runCatching { ai.antigem.ui.components.MarkdownTextCache.trimMemory() }
            runCatching { ai.antigem.ui.components.trimNativeMathCache() }
            ai.antigem.data.local.LocalAgentLifecycleSignal.notifyTrimMemory(level)
            applicationScope.launch {
                runCatching { ai.antigem.data.files.CacheJanitor.trimAll(applicationContext) }
            }
        }
    }

    private inline fun runStartupStep(name: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            android.util.Log.e("AgclioApplication", "Non-critical startup step '$name' failed", t)
        }
    }
}
