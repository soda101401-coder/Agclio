package com.agclio

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import android.app.Application
import kotlinx.coroutines.launch
import com.agclio.data.adb.AdbConnectManager
import com.agclio.data.updater.UpdateCheckWorker
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class AgclioApplication : Application(), coil.ImageLoaderFactory, androidx.work.Configuration.Provider {
    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder().build()

    /**
     * Images that live on the bridge (a server's files, attachments) need the security header, which Coil's
     * default client does not send. Only requests to the bridge address get it.
     */
    override fun newImageLoader(): coil.ImageLoader {
        val client = com.agclio.data.local.SharedHttpClient.root.newBuilder()
            .dns(com.agclio.data.local.GitHubNetworkHelper.ipv4PreferredDns)
            .addInterceptor { chain ->
                val req = chain.request()
                com.agclio.data.local.RustPublicServices.route(req)?.let { return@addInterceptor chain.proceed(it) }
                val bridge = com.agclio.data.preferences.AuthPreferences.currentBridgeHttpUrl.toHttpUrlOrNull()
                val sameServer = bridge != null && req.url.host == bridge.host && req.url.port == bridge.port
                chain.proceed(
                    if (sameServer) req.newBuilder()
                        .header(com.agclio.data.preferences.AuthPreferences.currentFramedHeader, "true")
                        .apply { com.agclio.data.preferences.AuthPreferences.edgeHeader()?.let { (n, v) -> header(n, v) } }
                        .build()
                    else req
                )
            }
            .build()
        return coil.ImageLoader.Builder(this)
            .okHttpClient(client)
            .memoryCache {
                coil.memory.MemoryCache.Builder(this)
                    .maxSizePercent(0.12)
                    .build()
            }
            .diskCache {
                coil.disk.DiskCache.Builder()
                    .directory(cacheDir.resolve("coil_media_cache"))
                    .maxSizeBytes(256L * 1024L * 1024L)
                    .build()
            }
            .components {
                add(com.agclio.ui.components.DataUriFetcher.Factory())
                add(com.agclio.ui.components.AgclioMediaFetcher.Factory())
                add(com.agclio.ui.components.NativeAnimatedImageDecoder.Factory())
                add(coil.decode.SvgDecoder.Factory())
            }
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        // Both the UI and private runtime issue local v2 requests. Install the
        // process-local Context before either can dispatch (no I/O or host wake).
        com.agclio.data.local.RustPublicServices.initialize(applicationContext)
        // Private Android runtime: only native host hooks, no UI stack,
        // application migrations, remote tunnel or scheduled UI jobs.
        if (com.agclio.data.local.RuntimeHostService.isRuntimeProcess(this)) {
            com.agclio.data.local.RuntimeBridgeHooks.executeSessionHostCapability =
                { ctx, req -> AndroidCliHost.execute(ctx.applicationContext as Application, req) }
            com.agclio.data.local.RuntimeBridgeHooks.serveVideoExportJobs =
                com.agclio.core.video.VideoExportHost::serve
            com.agclio.data.preferences.AuthPreferences.configureBuildPorts(
                bridgePort = BuildConfig.BRIDGE_PORT, hubPort = BuildConfig.HUB_PORT
            )
            com.agclio.data.local.RustCodexRuntime.configure(BuildConfig.RUST_CODEX_PACKAGED)
            return
        }
        // a crash opens the crash screen (with the report) instead of the app just vanishing
        com.agclio.crash.CrashHandler.install(this)
        // the crash screen's own process needs none of the startup below
        if (com.agclio.crash.CrashHandler.isCrashProcess(this)) return
        com.agclio.data.automation.background.ExperimentalPhoneSession.attachAudioRecovery(this)
        com.agclio.data.local.LinuxBrowserBridge.attach(this)
        com.agclio.data.local.GitHubNetworkHelper.observeNetworkChanges(this)
        // Configure build metadata, ports, runtime hooks, and inspector callbacks before hydration
        com.agclio.data.preferences.ComposerGlowPrefs.init(this)
        com.agclio.data.preferences.ChatDisplayPrefs.init(this)
        com.agclio.data.preferences.AppBuildConfig.configure(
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
        com.agclio.data.preferences.AuthPreferences.configureBuildPorts(
            bridgePort = BuildConfig.BRIDGE_PORT,
            hubPort = BuildConfig.HUB_PORT
        )
        val memory = com.agclio.data.memory.AgentMemory
        com.agclio.data.local.RuntimeBridgeHooks.apply {
            readNativeMemoryPolicy = { ctx ->
                memory.init(ctx)
                if (memory.extractMode.value != "opencode") null else {
                    val primary = memory.opencodeModel.value.trim().ifBlank { "deepseek-v4.1-flash-free" }
                    val models = (listOf(primary) + if (memory.opencodeFallback.value)
                        memory.OPENCODE_FREE_MODELS.map { it.first } else emptyList()).distinct()
                    com.agclio.data.local.RuntimeBridgeHooks.NativeMemoryPolicy(models,
                        com.agclio.domain.model.AgentKind.entries.filter(memory::canWrite)
                            .map { it.name.lowercase(java.util.Locale.ROOT) }.toSet())
                }
            }
            nativeMemoryChanges = listOf(memory.enabled, memory.agents, memory.writeAgents,
                memory.extractMode, memory.opencodeModel, memory.opencodeFallback).map { flow -> flow.map { Unit } }.merge()
            executeSessionHostCapability = { ctx, req -> AndroidCliHost.execute(ctx.applicationContext as Application, req) }
            serveVideoExportJobs = com.agclio.core.video.VideoExportHost::serve
            browserMcpEndpoint = {
                val bridge = com.agclio.data.remote.AndroidLocalBridgeServer.instance
                bridge.start(this@AgclioApplication)
                bridge.webPreviewMcpEndpoint() ?: kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeoutOrNull(1500L) {
                        bridge.listeningPortState.first { it != null }
                        bridge.webPreviewMcpEndpoint()
                    }
                }
            }
            agyPhoneMcpEndpoint = {
                // Transport registration describes the host, not the current
                // accessibility grant. Its actual calls enforce Android readiness.
                com.agclio.data.remote.AndroidLocalBridgeServer.instance.androidAutomationPreset()
                    ?.let { preset ->
                        org.json.JSONObject().put("serverUrl", preset.url)
                            .put("headers", org.json.JSONObject(preset.headers))
                    }
            }
            browserToolCatalog = com.agclio.data.webpreview.WebPreviewMcp::nativeTools
            executeBrowserTool = com.agclio.ui.components.NativeBrowserSessions::execute
            retireBrowserHost = com.agclio.ui.components.NativeBrowserSessions::retireBridge
            notifyLocalStopped = { com.agclio.data.remote.AgyBridgeService.instance.notifyLocalStopped() }
            remoteAutoStart = { ctx -> com.agclio.data.remote.RemoteServerManager.autoStart(ctx) }
            remoteStart = { ctx, force -> com.agclio.data.remote.RemoteServerManager.start(ctx, force) }
            remoteStop = { com.agclio.data.remote.RemoteServerManager.stop() }
            remoteDisconnect = { com.agclio.data.remote.RemoteServerManager.disconnect() }
            remoteRestart = { ctx -> com.agclio.data.remote.RemoteServerManager.restart(ctx) }
            remoteStopCompletely = { com.agclio.data.remote.RemoteServerManager.stopCompletely() }
            onAppForegroundedRemote = { ctx -> com.agclio.data.remote.RemoteServerManager.onAppForegrounded(ctx) }
            evictHttpConnections = { com.agclio.data.remote.AgyBridgeService.instance.evictIdleConnections() }
            friendlyError = { err -> com.agclio.data.remote.RemoteServerManager.friendly(err) }
        }
        // loads the saved server addresses, Remote mode and the SSH key into memory before anything connects
        com.agclio.data.preferences.AuthPreferences.getInstance(this)
        com.agclio.data.session.RustBridgeControlStore.initializeAgyCloud(this)
        com.agclio.data.session.RustBridgeControlStore.initializeAuthObservation(this)
        com.agclio.data.local.RustCodexRuntime.configure(BuildConfig.RUST_CODEX_PACKAGED)
        com.agclio.data.remote.DataUiBridge.showToast = { message, isError, isSuccess ->
            val type = when {
                isError -> com.agclio.ui.components.ChatToastType.ERROR
                isSuccess -> com.agclio.ui.components.ChatToastType.SUCCESS
                else -> com.agclio.ui.components.ChatToastType.INFO
            }
            com.agclio.ui.components.AppToastHelper.showToast(message, type)
        }
        com.agclio.data.remote.DataUiBridge.onWebViewRendererGone = { view ->
            com.agclio.ui.components.ChatWebViewCache.onRendererGone(view)
        }
        com.agclio.data.remote.DataUiBridge.downloadRemoteFile = { remotePath, dest, onProgress ->
            val r = com.agclio.data.files.FileExplorerApi.download(remotePath, dest, onProgress)
            r.ok to r.error
        }
        com.agclio.data.remote.DataUiBridge.localBridgeDefaultPortProvider = {
            com.agclio.data.remote.AndroidLocalBridgeServer.DEFAULT_PORT
        }
        com.agclio.data.remote.DataUiBridge.localBridgeBoundPortProvider = {
            com.agclio.data.remote.AndroidLocalBridgeServer.instance.boundPort
        }
        com.agclio.data.adb.DeviceBridgeHooks.apply {
            remoteExec = { command, timeoutMs ->
                val s = com.agclio.data.remote.RemoteServerManager.controlSession()
                if (s == null) -1 to "未连接远程服务器"
                else runCatching {
                    com.agclio.data.remote.RemoteServerManager.exec(s, "( $command ) < /dev/null", timeoutMs.toLong())
                }.getOrElse { -1 to (it.message ?: "执行失败") }
            }
            installServerAdb = { com.agclio.data.remote.AdbTunnel.installServerAdb() }
            connectServerAdb = { ctx, port -> com.agclio.data.remote.AdbTunnel.connectServer(ctx, port) }
            disconnectServerAdb = { ctx -> com.agclio.data.remote.AdbTunnel.disconnectServer(ctx) }
            pairServerAdb = { ctx, code, port -> com.agclio.data.remote.AdbTunnel.pairServer(ctx, code, port) }
        }
        com.agclio.data.remote.DataUiBridge.stopForegroundService = { ctx ->
            com.agclio.data.service.AgclioService.stop(ctx)
        }
        com.agclio.data.automation.LocalAutomationHooks.wake = { ctx, done ->
            // The original alarm callback may have a legitimate start exemption.
            // Do not assume WorkManager retains it after an arbitrary queue delay.
            if(com.agclio.data.automation.LocalAutomationScheduler.needsNativeWake(ctx)) {
                runCatching { com.agclio.data.service.AgclioService.startAutomationWake(ctx) }
            }
            LocalAutomationWorker.enqueue(ctx, done)
        }
        com.agclio.data.automation.background.ExperimentalPhoneSession.onForegroundRequested = { ctx ->
            if (!com.agclio.data.service.AgclioService.isRunning) {
                com.agclio.data.service.AgclioService.startAutomationWake(ctx)
            }
        }
        com.agclio.data.automation.LocalAutomationHooks.ensureForeground =
            com.agclio.data.service.AgclioService.Companion::awaitAutomationForeground
        com.agclio.data.agent.BackgroundChatTurn.ensureForeground = { context ->
            val mode = com.agclio.data.preferences.AndroidHostModePreferences.mode(context).value
            // A new retained chat is a real request; in on-demand mode do not let a stale
            // isRunning observation race the previous idle service stop.
            if (mode == com.agclio.data.preferences.AndroidHostMode.CONTINUOUS &&
                com.agclio.data.service.AgclioService.isRunning) true
            else runCatching { com.agclio.data.service.AgclioService.start(context); true }.getOrDefault(false)
        }
        com.agclio.ui.components.CodeBlockHooks.commandRunDialog = { cmd, onDismiss ->
            com.agclio.ui.components.ChatCommandRunDialog(command = cmd, onDismiss = onDismiss)
        }
        com.agclio.data.remote.LocalMcpRegistry.register(object : com.agclio.data.remote.LocalMcpEndpointProvider {
            override val endpoint = com.agclio.data.remote.AndroidLocalBridgeServer.McpEndpoint.THEME
            override fun instructions(context: android.content.Context?): String = com.agclio.theme.ThemeMcp.INSTRUCTIONS
            override suspend fun tools(context: android.content.Context) = com.agclio.theme.ThemeMcp.tools()
            override fun canHandleTool(toolName: String): Boolean = toolName.startsWith("theme_")
            override suspend fun callTool(context: android.content.Context, toolName: String, args: org.json.JSONObject) =
                com.agclio.theme.ThemeMcp.call(toolName, args)
        })
        com.agclio.data.remote.LocalMcpRegistry.register(com.agclio.data.webpreview.WebPreviewMcp)
        // the chosen light / dark themes and the custom ones, before the first screen draws
        com.agclio.theme.ThemeManager.onThemeColorsApplied = { colors ->
            com.agclio.theme.ThemeTerminal.apply(colors)
        }
        com.agclio.theme.ThemeManager.init(this)
        com.agclio.data.local.LocalAgentLifecycleSignal.install(this)
        com.agclio.data.agent.AgentApprovalNotification.install(this)
        // Non-UI-blocking startup initialization runs sequentially off the main thread.
        applicationScope.launch {
            runStartupStep("ExitReasonRecorder") {
                com.agclio.crash.ExitReasonRecorder.collect(applicationContext)
            }
            runStartupStep("LinuxMaintenanceRecovery") {
                com.agclio.data.local.LinuxEnvironmentManager.recoverInterruptedOnStartup(applicationContext)
            }
            runStartupStep("LocalCliJobs") { com.agclio.data.local.LocalCliJobs.initialize(applicationContext) }
            runStartupStep("RemoteRustConnection") {
                com.agclio.data.remote.RemoteServerManager.initContext(applicationContext)
                com.agclio.data.local.observeRemoteRustConnection(applicationContext)
            }
            runStartupStep("LocalSkillsService") { com.agclio.data.local.LocalSkillsService.initialize(applicationContext) }
            runStartupStep("BackgroundChatTurn") { com.agclio.data.agent.BackgroundChatTurn.initialize(applicationContext) }
            // Reconnects adb when Wireless debugging turns back on (it gets a new port every time)
            runStartupStep("LinuxShizukuBridge") { com.agclio.data.adb.LinuxShizukuBridge.attach(this@AgclioApplication) }
            runStartupStep("AdbConnectManager") { AdbConnectManager.init(applicationContext) }
            // Initialize local independent Linux runtime selection and network observers
            runStartupStep("RuntimeEnvironments") { com.agclio.data.local.RuntimeEnvironments.initialize(applicationContext) }
            runStartupStep("SshSessionFactory") { com.agclio.data.ssh.SshSessionFactory.init(applicationContext) }
            runStartupStep("UpdateCheckWorker") { UpdateCheckWorker.schedule(applicationContext) }
            runStartupStep("LocalAutomationScheduler") {
                com.agclio.data.automation.LocalAutomationScheduler.initialize(applicationContext)
            }
            runStartupStep("NativeTeamEvents") { com.agclio.data.agent.team.NativeTeamRuntime.get(this@AgclioApplication) }
            runStartupStep("LocalServerManagerPrewarm") {
                // An Alarm/Worker may cold-start the Application without any visible Activity.
                // In on-demand mode that wake must not prewarm every CLI; MainActivity and native
                // task admission already start their own actual owner through the same route.
                val mode = com.agclio.data.preferences.AndroidHostModePreferences.mode(applicationContext).value
                if (mode == com.agclio.data.preferences.AndroidHostMode.CONTINUOUS ||
                    com.agclio.data.local.LocalAgentLifecycleSignal.window.value.foreground) {
                    com.agclio.data.local.LocalServerManager.autoStartOnAppLaunch(applicationContext)
                }
            }
            runStartupStep("ExternalMcpGateway") {
                com.agclio.data.remote.ExternalMcpExtensions.hostServiceController = { ctx, active ->
                    com.agclio.data.service.ExternalMcpHostService.sync(ctx, active)
                }
                com.agclio.data.remote.ExternalMcpGateway.configure(
                    context = applicationContext,
                    agentBridge = com.agclio.data.remote.AppExternalMcpAgentBridge(this@AgclioApplication),
                    checkPermission = { check ->
                        val status = com.agclio.data.automation.LocalAutomationPermissions.check(applicationContext)
                        when (check) {
                            com.agclio.data.remote.ExternalMcpGateway.Check.ALARM -> status.canScheduleExactAlarms
                            com.agclio.data.remote.ExternalMcpGateway.Check.NOTIFICATIONS -> status.notificationsEnabled
                            com.agclio.data.remote.ExternalMcpGateway.Check.BATTERY -> status.ignoringBatteryOptimizations
                        }
                    }
                )
                com.agclio.data.remote.ExternalMcpGateway.autoStartIfEnabled()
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
        if (com.agclio.data.local.RuntimeHostService.isRuntimeProcess(this)) return
        // Android 14+ (API 34+) dispatches TRIM_MEMORY_UI_HIDDEN and TRIM_MEMORY_BACKGROUND
        // instead of the deprecated TRIM_MEMORY_RUNNING_* levels.
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            runCatching { com.agclio.ui.components.VideoThumbnailCache.clear() }
            runCatching { coil.Coil.imageLoader(this).memoryCache?.clear() }
        }
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            runCatching { com.agclio.data.remote.HubMediaResolver.clearRamCache() }
            // Only release shared projections. A live chat retains its own parsed rows.
            runCatching { com.agclio.ui.chat.ChatFeedCache.clear() }
            runCatching { com.agclio.ui.components.CodeBlockCache.trimMemory() }
            runCatching { com.agclio.ui.components.MarkdownTextCache.trimMemory() }
            runCatching { com.agclio.ui.components.trimNativeMathCache() }
            runCatching { com.agclio.data.local.AndroidVoiceInference.trimMemory() }
            com.agclio.data.local.LocalAgentLifecycleSignal.notifyTrimMemory(level)
            applicationScope.launch {
                runCatching { com.agclio.data.files.CacheJanitor.trimAll(applicationContext) }
            }
        }
        // Only evict idle HTTP connections under critical memory pressure so normal background
        // switches keep warm TCP/TLS sockets intact and avoid reconnect latency on resume.
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            runCatching { com.agclio.data.local.SharedHttpClient.root.connectionPool.evictAll() }
            runCatching { com.agclio.data.remote.AgyBridgeService.instance.evictIdleConnections() }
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
