package ai.antigem

import ai.antigem.core.resources.R
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.widget.Toast
import ai.antigem.data.adb.AdbConnectManager
import ai.antigem.data.updater.PluginUpdateCheckWorker
import ai.antigem.data.updater.UpdateCheckWorker
import com.telemetrydeck.sdk.TelemetryDeck
import com.telemetrydeck.sdk.TelemetryDeckSessionManagerProvider
import com.telemetrydeck.sdk.TelemetryDeckSignalProcessor
import java.security.MessageDigest
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class AntiGemApplication : Application(), coil.ImageLoaderFactory {
    /**
     * Images that live on the bridge (a server's files, attachments) need the security header, which Coil's
     * default client does not send. Only requests to the bridge address get it.
     */
    override fun newImageLoader(): coil.ImageLoader {
        val client = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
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
            .components {
                add(coil.decode.SvgDecoder.Factory())
            }
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        // a crash opens the crash screen (with the report) instead of the app just vanishing
        ai.antigem.crash.CrashHandler.install(this)
        // the crash screen's own process needs none of the startup below
        if (ai.antigem.crash.CrashHandler.isCrashProcess(this)) return
        // Configure build metadata, ports, runtime hooks, and inspector callbacks before hydration
        ai.antigem.data.preferences.ComposerGlowPrefs.init(this)
        ai.antigem.data.preferences.AppBuildConfig.configure(
            applicationId = BuildConfig.APPLICATION_ID,
            targetAbi = BuildConfig.TARGET_ABI,
            versionCode = BuildConfig.VERSION_CODE,
            versionName = BuildConfig.VERSION_NAME,
            bridgePort = BuildConfig.BRIDGE_PORT,
            hubPort = BuildConfig.HUB_PORT,
            browserMcpPort = BuildConfig.BROWSER_MCP_PORT,
            apkSuffix = BuildConfig.APK_SUFFIX,
            hasChroot = BuildConfig.HAS_CHROOT,
            isDebug = BuildConfig.DEBUG
        )
        ai.antigem.data.preferences.AuthPreferences.configureBuildPorts(
            bridgePort = BuildConfig.BRIDGE_PORT,
            hubPort = BuildConfig.HUB_PORT
        )
        ai.antigem.data.local.RuntimeBridgeHooks.apply {
            fastHttpClient = { ai.antigem.data.remote.AgyBridgeService.instance.fastClient }
            isBridgeOffline = { ai.antigem.data.remote.AgyBridgeService.instance.systemConnectionState.value is ai.antigem.data.remote.SystemConnectionState.Offline }
            notifyLocalStopped = { ai.antigem.data.remote.AgyBridgeService.instance.notifyLocalStopped() }
            remoteAutoStart = { ctx -> ai.antigem.data.remote.RemoteServerManager.autoStart(ctx) }
            remoteStart = { ctx, force -> ai.antigem.data.remote.RemoteServerManager.start(ctx, force) }
            remoteStop = { ai.antigem.data.remote.RemoteServerManager.stop() }
            remoteDisconnect = { ai.antigem.data.remote.RemoteServerManager.disconnect() }
            remoteRestart = { ctx -> ai.antigem.data.remote.RemoteServerManager.restart(ctx) }
            remoteRestartAndWait = { ctx -> ai.antigem.data.remote.RemoteServerManager.restartAndWait(ctx) }
            remoteStopCompletely = { ai.antigem.data.remote.RemoteServerManager.stopCompletely() }
            friendlyError = { err -> ai.antigem.data.remote.RemoteServerManager.friendly(err) }
            termuxApiBuiltInMethods = { ai.antigem.data.receiver.TermuxApiReceiver.BUILT_IN_METHODS }
        }
        // loads the saved server addresses, Remote mode and the SSH key into memory before anything connects
        ai.antigem.data.preferences.AuthPreferences.getInstance(this)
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
        ai.antigem.data.remote.DataUiBridge.extensionHostPortProvider = {
            ai.antigem.ui.browser.BrowserExtensionManager.instance.hostPort()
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
        ai.antigem.data.remote.DataUiBridge.pluginExists = { id ->
            ai.antigem.ui.browser.BrowserExtensionManager.instance.extensions.any { it.isEnabled && it.id.equals(id, ignoreCase = true) }
        }
        ai.antigem.data.remote.DataUiBridge.pluginGuide = { pluginId, skillName ->
            ai.antigem.ui.browser.BrowserPromptHooks.pluginGuide(pluginId, skillName)
        }
        ai.antigem.data.remote.DataUiBridge.pluginSuggestions = { afterExt ->
            ai.antigem.ui.browser.BrowserPromptHooks.pluginSuggestions(afterExt)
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
            ai.antigem.data.service.AntiGemService.stop(ctx)
        }
        ai.antigem.ui.components.CodeBlockHooks.commandRunDialog = { cmd, onDismiss ->
            ai.antigem.ui.components.ChatCommandRunDialog(command = cmd, onDismiss = onDismiss)
        }
        ai.antigem.ui.components.CodeBlockHooks.changelogScreen = { bg, border ->
            ai.antigem.ui.settings.ChangelogScreen(cardBg = bg, cardBorder = border)
        }
        ai.antigem.ui.components.CodeBlockHooks.whatsNewCard = { bg, border, onClick ->
            ai.antigem.ui.settings.WhatsNewCard(cardBg = bg, cardBorder = border, onClick = onClick)
        }
        ai.antigem.ui.browser.BrowserMcpRegistration.registerAll()
        // the chosen light / dark themes and the custom ones, before the first screen draws
        ai.antigem.theme.ThemeManager.onThemeColorsApplied = { colors ->
            ai.antigem.theme.ThemeTerminal.apply(colors)
        }
        ai.antigem.theme.ThemeManager.init(this)
        runStartupStep("UpdateCheckWorker") { UpdateCheckWorker.schedule(this) }
        runStartupStep("PluginUpdateCheckWorker") { PluginUpdateCheckWorker.schedule(this) }
        // mini app reminders and exact-time tasks: alarms again (Android may have dropped them), off the main thread
        runStartupStep("MiniAppScheduler") { ai.antigem.data.miniapps.MiniAppScheduler.rearmAsync(this) }
        Thread { runStartupStep("MiniAppShortcuts") { ai.antigem.ui.miniapps.MiniAppShortcuts.migrate(this) } }.start()
        // Reconnects adb when Wireless debugging turns back on (it gets a new port every time)
        runStartupStep("AdbConnectManager") { AdbConnectManager.init(this) }
        // the rooted Ubuntu chroot runtime: its installs and which one is in use (no root call here)
        runStartupStep("ChrootManager") { ai.antigem.data.local.chroot.ChrootManager.init(this) }
        runStartupStep("SshSessionFactory") { ai.antigem.data.ssh.SshSessionFactory.init(this) }
        // the cloud project new Antigravity chats start in (Remote Agents), before the first chat is created
        runStartupStep("AgyCloud") { ai.antigem.data.agent.agy.AgyCloud.init(this) }
        // Forks build with their own key, so only official release APKs report real usage.
        if (!BuildConfig.DEBUG && !isOfficialRelease()) {
            Toast.makeText(
                this,
                R.string.native_unofficial_build,
                Toast.LENGTH_LONG
            ).show()
            return
        }
        TelemetryDeck.start(
            this,
            TelemetryDeck.Builder()
                .appID("5BE26330-812A-4293-AFB7-F5C98EAE4B82")
                .namespace("ai.antigem")
                .defaultUser(SimpleTelemetryId.getUniqueUserId(this))
                .testMode(BuildConfig.DEBUG)
                .showDebugLogs(BuildConfig.DEBUG)
                // Only installs and updates are reported (the free plan counts every signal): nothing per app open,
                // and no session tracking (the SDK's would send a signal per open and time how long the app is used)
                .sendNewSessionBeganSignal(false)
                .sessionProvider(NoSessionTracking())
        )
        reportInstallOrUpdate()
    }

    /**
     * One signal per install ("App.installed") and per update ("App.updated"); TelemetryDeck adds the app version,
     * Android version and device to it. The version last reported is remembered, so each one is sent only once.
     */
    private fun reportInstallOrUpdate() = runCatching {
        val info = packageManager.getPackageInfo(packageName, 0)
        val version = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
        val prefs = getSharedPreferences("telemetry_device_prefs", MODE_PRIVATE)
        val reported = prefs.getLong("reported_version_code", -1L)
        if (reported == version) return@runCatching
        // nothing reported yet: a fresh install, or an update from a version that didn't report updates
        val installed = reported == -1L && info.firstInstallTime == info.lastUpdateTime
        val params = if (reported == -1L) emptyMap() else mapOf("previousVersionCode" to reported.toString())
        TelemetryDeck.signal(if (installed) "App.installed" else "App.updated", params, null, null)
        prefs.edit().putLong("reported_version_code", version).apply()
    }

    /** Session tracking that does nothing: keeps one session ID per app start, sends no signals. */
    private class NoSessionTracking : TelemetryDeckSessionManagerProvider {
        private var sessionId: UUID = UUID.randomUUID()
        override fun register(ctx: Context?, client: TelemetryDeckSignalProcessor) {}
        override fun stop() {}
        override fun getCurrentSessionID(): UUID = sessionId
        override fun startNewSession(sessionID: UUID) { sessionId = sessionID }
        override fun setFirstSessionID(sessionID: UUID) { sessionId = sessionID }
    }

    private fun isOfficialRelease(): Boolean = runCatching {
        val signatures: Array<Signature>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo ?: return false
            if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures
        }
        signatures.orEmpty().any { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                .joinToString("") { "%02X".format(it) } == RELEASE_CERT_SHA256
        }
    }.getOrDefault(false)

    private inline fun runStartupStep(name: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            android.util.Log.e("AntiGemApplication", "Non-critical startup step '$name' failed", t)
        }
    }

    private companion object {
        // SHA-256 of the release.jks certificate (alias "antigem"). Public, safe to commit.
        const val RELEASE_CERT_SHA256 = "CCF2C681063BA941641519E4EAC7F024E92880CCD06EED5070DAA9717380F315"
    }
}
