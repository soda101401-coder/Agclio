package ai.antigem.ui.settings

import androidx.compose.foundation.layout.navigationBarsPadding
import ai.antigem.ui.designsystem.DsActionGroup
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsTextLogPanel
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.data.local.TermuxStorageSetupManager
import ai.antigem.ui.components.rememberStoragePermission
import ai.antigem.ui.components.ChatToastType

import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.LinuxDistroBrandLogo
import ai.antigem.ui.components.toDsStatusTone
import ai.antigem.ui.designsystem.dsStatusContentColor

import ai.antigem.ui.designsystem.DsRoundedIcons

import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role

import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeEnvironmentHealth
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.data.ssh.SshSessionFactory
import ai.antigem.theme.AppColors
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

private fun describeNetworkError(e: Throwable): String = when (e) {
    is java.net.UnknownHostException -> "找不到主机名"
    is java.net.SocketTimeoutException -> "连接超时（防火墙或端口不对？）"
    is java.net.ConnectException -> "连接被拒绝（服务没在运行，或端口没开？）"
    is javax.net.ssl.SSLException -> "TLS 问题：${e.message?.take(80)}"
    is java.net.SocketException, is java.io.EOFException ->
        "连接被关闭（需要校验访问头的代理，在请求头缺失或错误时会断开：检查「代理访问头」）"
    else -> {
        val m = e.message.orEmpty()
        if (m.contains("unexpected end of stream", true) || m.contains("connection reset", true))
            "连接被关闭且没有回应：需要校验访问头的代理在请求头缺失或值不对时会这样（对照代理检查「代理访问头」）"
        else m.take(100).ifBlank { e.javaClass.simpleName }
    }
}

private suspend fun probeHub(url: String, edge: Pair<String, String>? = null): Pair<Boolean, String> = withContext(Dispatchers.IO) {
    try {
        val conn = URL(url).openConnection() as HttpURLConnection
        edge?.let { conn.setRequestProperty(it.first, it.second) }
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        val code = try { conn.responseCode } finally { conn.disconnect() }
        when {
            code in 502..504 -> false to "代理返回 $code：它连不上 hub（agy --hub 在那个端口上跑着吗？）"
            code in 200..499 -> true to "返回 HTTP $code"
            else -> false to "返回 HTTP $code"
        }
    } catch (e: Exception) {
        false to describeNetworkError(e)
    }
}

private suspend fun probeBridge(base: String, token: String, edge: Pair<String, String>? = null): Pair<Boolean, String> = withContext(Dispatchers.IO) {
    val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS)
        .build()
    try {
        val health = client.newCall(Request.Builder().url("${base.trimEnd('/')}/api/health").apply { edge?.let { header(it.first, it.second) } }.build()).execute()
        health.use {
            if (!it.isSuccessful) return@withContext false to "健康检查返回 HTTP ${it.code}"
        }
        val header = AuthPreferences.buildFramedHeader(token)
        val info = client.newCall(
            Request.Builder().url("${base.trimEnd('/')}/api/server/info").header(header, "true").apply { edge?.let { header(it.first, it.second) } }.build()
        ).execute()
        info.use {
            when (it.code) {
                200 -> {
                    val json = runCatching { JSONObject(it.body?.string().orEmpty()) }.getOrNull()
                    val os = json?.optString("os").orEmpty()
                    val arch = json?.optString("arch").orEmpty()
                    val home = json?.optString("home").orEmpty()
                    true to "$os/$arch" + if (home.isNotBlank()) ", 主目录 $home" else ""
                }
                401 -> false to "能连上，但 token 被拒绝：可能和服务器启动时用的不一样，或代理丢掉了带下划线的请求头（nginx 需要开启 underscores_in_headers;）"
                404 -> true to "能连上（旧版桥接，没有服务器信息）"
                429 -> false to "token 错误次数太多，暂时被挡，请稍后再试"
                else -> false to "info 接口返回 HTTP ${it.code}"
            }
        }
    } catch (e: Exception) {
        false to describeNetworkError(e)
    }
}

@Composable
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
internal fun ServersSubScreen(
    currentHubUrl: String,
    currentBridgeUrl: String,
    isServerOnline: Boolean,
    isBridgeOnline: Boolean = false,
    cardBg: Color,
    cardBorder: BorderStroke,
    onSaveServerUrls: suspend (String, String) -> Unit,
    onInstallTermux: () -> Unit = {},
    onOpenLocalTerminal: () -> Unit = {},
    onManageChroot: (String) -> Unit = {},
    backRequest: Int = 0,
    onNavigateBack: () -> Unit = {}
) {
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    val authPrefs = remember(context) { AuthPreferences.getInstance(context) }

    val initSecurityToken = remember { authPrefs.getSecurityTokenSync() }
    var securityToken by remember { mutableStateOf(initSecurityToken) }

    var remote by remember { mutableStateOf(AuthPreferences.currentRemoteMode) }
    var tunnel by remember { mutableStateOf(AuthPreferences.currentRemoteMode && AuthPreferences.currentRemoteTunnel) }
    val savedEnvironment by authPrefs.observeEnvironmentType().collectAsState(authPrefs.getEnvironmentTypeSync())
    var phoneLinux by remember { mutableStateOf(RuntimeEnvironments.independentDistro(authPrefs.getEnvironmentTypeSync())) }
    var phoneChroot by remember { mutableStateOf(authPrefs.isChrootModeSync()) }
    var showFactoryReset by remember { mutableStateOf(false) }
    val installerState by LocalEnvironmentManager.installerState.collectAsState()
    val builtinInstalled = remember(context, installerState) { LocalEnvironmentManager.isTermuxInstalled(context) }
    val canFactoryReset = !remote && !phoneChroot && phoneLinux == null && builtinInstalled
    val ubuntuInstalls by ai.antigem.data.local.chroot.ChrootManager.installs.collectAsState()
    var showGuide by remember { mutableStateOf(false) }
    var hubText by remember { mutableStateOf(currentHubUrl.ifBlank { AuthPreferences.DEFAULT_HUB_URL }) }
    var bridgeText by remember { mutableStateOf(currentBridgeUrl.ifBlank { AuthPreferences.DEFAULT_BRIDGE_HTTP_URL }) }

    fun custom(value: String, default: String) = value.trim().takeIf { it != default.trim() }.orEmpty()
    var agyBinPath by remember { mutableStateOf(custom(authPrefs.getAgyBinaryPathSync(), authPrefs.getDefaultAgyBinaryPath())) }
    var claudeBinPath by remember { mutableStateOf(custom(authPrefs.getClaudeBinaryPathSync(), authPrefs.getDefaultClaudeBinaryPath())) }
    var openCodeBinPath by remember { mutableStateOf(custom(authPrefs.getOpenCodeBinaryPathSync(), authPrefs.getDefaultOpenCodeBinaryPath())) }
    var codexBinPath by remember { mutableStateOf(custom(authPrefs.getCodexBinaryPathSync(), authPrefs.getDefaultCodexBinaryPath())) }

    var chrootAgyBin by remember { mutableStateOf(authPrefs.getChrootAgyBinSync()) }
    var chrootClaudeBin by remember { mutableStateOf(authPrefs.getChrootClaudeBinSync()) }
    var chrootOpenCodeBin by remember { mutableStateOf(authPrefs.getChrootOpenCodeBinSync()) }
    var chrootCodexBin by remember { mutableStateOf(authPrefs.getChrootCodexBinSync()) }

    var sshHost by remember { mutableStateOf("") }
    var sshPort by remember { mutableStateOf("22") }
    var sshUser by remember { mutableStateOf("") }
    var sshPass by remember { mutableStateOf("") }
    var sshKey by remember { mutableStateOf(AuthPreferences.currentSshPrivateKey) }
    var sshPassphrase by remember { mutableStateOf(AuthPreferences.currentSshKeyPassphrase) }

    fun storedBridgeBin() = custom(authPrefs.getRemoteBridgeBinSync(), RemoteServerManager.defaultBridgeBin(authPrefs.getRemoteInstallDirSync()))
    fun storedAgyBin() = custom(authPrefs.getRemoteAgyBinSync(), RemoteServerManager.DEFAULT_AGY_BIN)
    fun storedClaudeBin() = custom(authPrefs.getRemoteClaudeBinSync(), RemoteServerManager.DEFAULT_CLAUDE_BIN)
    fun storedOpenCodeBin() = custom(authPrefs.getRemoteOpenCodeBinSync(), RemoteServerManager.DEFAULT_OPENCODE_BIN)
    fun storedCodexBin() = custom(authPrefs.getRemoteCodexBinSync(), RemoteServerManager.DEFAULT_CODEX_BIN)
    var remoteBridgeBin by remember { mutableStateOf(storedBridgeBin()) }
    var remoteAgyBin by remember { mutableStateOf(storedAgyBin()) }
    var remoteClaudeBin by remember { mutableStateOf(storedClaudeBin()) }
    var remoteOpenCodeBin by remember { mutableStateOf(storedOpenCodeBin()) }
    var remoteCodexBin by remember { mutableStateOf(storedCodexBin()) }
    var remoteInstallDir by remember { mutableStateOf(authPrefs.getRemoteInstallDirSync()) }
    val (initListenBridge, initListenHub, initListenBind) = remember { authPrefs.getRemoteListenSync() }
    var listenBridge by remember { mutableStateOf(initListenBridge) }
    var listenHub by remember { mutableStateOf(initListenHub) }
    var listenBind by remember { mutableStateOf(initListenBind) }
    var runtimePage by remember { mutableStateOf<RuntimePage?>(null) }

    val (initEdgeName, initEdgeValue) = remember { authPrefs.getEdgeHeaderSync() }
    var edgeName by remember { mutableStateOf(initEdgeName) }
    var edgeValue by remember { mutableStateOf(initEdgeValue) }
    fun edgeOrNull(): Pair<String, String>? =
        if (remote && !tunnel && edgeName.trim().isNotEmpty() && edgeValue.trim().isNotEmpty()) edgeName.trim() to edgeValue.trim() else null

    var hubTestStatus by remember { mutableStateOf<Pair<Boolean?, String>?>(null) }
    var isTestingHub by remember { mutableStateOf(false) }
    var bridgeTestStatus by remember { mutableStateOf<Pair<Boolean?, String>?>(null) }
    var isTestingBridge by remember { mutableStateOf(false) }
    var sshTestStatus by remember { mutableStateOf<Pair<Boolean?, String>?>(null) }
    var isTestingSsh by remember { mutableStateOf(false) }
    var saveFeedback by remember { mutableStateOf<String?>(null) }
    var saveIsError by remember { mutableStateOf(false) }
    var applying by remember { mutableStateOf(false) }
    var showRestartDialog by remember { mutableStateOf(false) }
    var showUnsavedDialog by remember { mutableStateOf(false) }
    var showServerLog by remember { mutableStateOf(false) }
    var showProfileMenu by remember { mutableStateOf(false) }
    var showSaveProfile by remember { mutableStateOf(false) }
    var profileName by remember { mutableStateOf("") }
    var profileWithSecrets by remember { mutableStateOf(false) }
    var profileToDelete by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var profileToUpdate by remember { mutableStateOf<JSONObject?>(null) }
    var loadedProfile by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var profileTick by remember { mutableIntStateOf(0) }

    fun snapshot() = listOf(
        remote, tunnel, phoneChroot, phoneLinux?.container, hubText.trim(), bridgeText.trim(), agyBinPath.trim(), claudeBinPath.trim(), openCodeBinPath.trim(), codexBinPath.trim(),
        chrootAgyBin.trim(), chrootClaudeBin.trim(), chrootOpenCodeBin.trim(), chrootCodexBin.trim(),
        securityToken.trim(), sshHost.trim(), sshPort.trim(), sshUser.trim(), sshPass, sshKey.trim(), sshPassphrase,
        remoteBridgeBin.trim(), remoteAgyBin.trim(), remoteClaudeBin.trim(), remoteOpenCodeBin.trim(), remoteCodexBin.trim(), remoteInstallDir.trim(),
        listenBridge.trim(), listenHub.trim(), listenBind.trim(), edgeName.trim(), edgeValue.trim()
    ).joinToString("\u0001")

    fun profileJson(forRemote: Boolean, withSecrets: Boolean): JSONObject = JSONObject().apply {
        put("hub", hubText.trim()); put("bridge", bridgeText.trim())
        if (forRemote) {
            put("tunnel", tunnel)
            put("sshHost", sshHost.trim()); put("sshPort", sshPort.trim()); put("sshUser", sshUser.trim())
            put("edgeName", edgeName.trim())
            if (withSecrets) { put("sshPass", sshPass); put("sshKey", sshKey.trim()); put("sshPassphrase", sshPassphrase); put("edgeValue", edgeValue.trim()) }
            put("bridgeBin", remoteBridgeBin.trim()); put("agyBin", remoteAgyBin.trim()); put("claudeBin", remoteClaudeBin.trim())
            put("openCodeBin", remoteOpenCodeBin.trim())
            put("codexBin", remoteCodexBin.trim())
            put("installDir", remoteInstallDir.trim())
            put("listenBridge", listenBridge.trim()); put("listenHub", listenHub.trim()); put("listenBind", listenBind.trim())
        } else {
            put("phoneChroot", phoneChroot)
            put("phoneLinux", phoneLinux?.let(RuntimeEnvironments::independentSelection))
            put("chrootAgyBin", chrootAgyBin.trim())
            put("chrootClaudeBin", chrootClaudeBin.trim()); put("chrootOpenCodeBin", chrootOpenCodeBin.trim()); put("chrootCodexBin", chrootCodexBin.trim())
            put("agyBin", agyBinPath.trim()); put("claudeBin", claudeBinPath.trim())
            put("openCodeBin", openCodeBinPath.trim())
            put("codexBin", codexBinPath.trim())
        }
    }

    fun applyProfile(forRemote: Boolean, o: JSONObject) {
        hubText = o.optString("hub", hubText); bridgeText = o.optString("bridge", bridgeText)
        tunnel = forRemote && o.optBoolean("tunnel", false)
        if (forRemote) {
            sshHost = o.optString("sshHost"); sshPort = o.optString("sshPort", "22").ifBlank { "22" }
            sshUser = o.optString("sshUser")
            if (o.has("sshPass")) { sshPass = o.optString("sshPass"); sshKey = o.optString("sshKey"); sshPassphrase = o.optString("sshPassphrase") }
            edgeName = o.optString("edgeName").ifBlank { AuthPreferences.DEFAULT_EDGE_HEADER_NAME }
            if (o.has("edgeValue")) edgeValue = o.optString("edgeValue")
            remoteInstallDir = o.optString("installDir").ifBlank { ".antigem" }
            remoteBridgeBin = custom(o.optString("bridgeBin"), RemoteServerManager.defaultBridgeBin(remoteInstallDir))
            remoteAgyBin = custom(o.optString("agyBin"), RemoteServerManager.DEFAULT_AGY_BIN)
            remoteClaudeBin = custom(o.optString("claudeBin"), RemoteServerManager.DEFAULT_CLAUDE_BIN)
            remoteOpenCodeBin = custom(o.optString("openCodeBin"), RemoteServerManager.DEFAULT_OPENCODE_BIN)
            remoteCodexBin = custom(o.optString("codexBin"), RemoteServerManager.DEFAULT_CODEX_BIN)
            listenBridge = o.optString("listenBridge"); listenHub = o.optString("listenHub"); listenBind = o.optString("listenBind")
        } else {
            phoneChroot = o.optBoolean("phoneChroot", phoneChroot)
            phoneLinux = RuntimeEnvironments.independentDistro(o.optString("phoneLinux"))
            chrootAgyBin = o.optString("chrootAgyBin", chrootAgyBin)
            chrootClaudeBin = o.optString("chrootClaudeBin", chrootClaudeBin)
            chrootOpenCodeBin = o.optString("chrootOpenCodeBin", chrootOpenCodeBin)
            chrootCodexBin = o.optString("chrootCodexBin", chrootCodexBin)
            agyBinPath = custom(o.optString("agyBin", agyBinPath), authPrefs.getDefaultAgyBinaryPath())
            claudeBinPath = custom(o.optString("claudeBin", claudeBinPath), authPrefs.getDefaultClaudeBinaryPath())
            openCodeBinPath = custom(o.optString("openCodeBin", openCodeBinPath), authPrefs.getDefaultOpenCodeBinaryPath())
            codexBinPath = custom(o.optString("codexBin", codexBinPath), authPrefs.getDefaultCodexBinaryPath())
        }
    }

    fun selectMode(r: Boolean, t: Boolean) {
        if (r == remote && t == tunnel) return
        saveFeedback = null; hubTestStatus = null; bridgeTestStatus = null
        val bridgeLoopback = AuthPreferences.isLoopbackHost(AuthPreferences.hostOf(AuthPreferences.normalizeServerUrl(bridgeText, ai.antigem.data.preferences.AppBuildConfig.bridgePort).orEmpty()))
        val hubLoopback = AuthPreferences.isLoopbackHost(AuthPreferences.hostOf(AuthPreferences.normalizeServerUrl(hubText, ai.antigem.data.preferences.AppBuildConfig.hubPort).orEmpty()))
        when {
            !r -> { hubText = AuthPreferences.DEFAULT_HUB_URL; bridgeText = AuthPreferences.DEFAULT_BRIDGE_HTTP_URL }
            t -> {
                if (!bridgeLoopback) bridgeText = AuthPreferences.DEFAULT_BRIDGE_HTTP_URL
                if (!hubLoopback) hubText = AuthPreferences.DEFAULT_HUB_URL
            }
            bridgeLoopback -> { hubText = ""; bridgeText = "" }
        }
        remote = r; tunnel = r && t
    }

    fun selectPhone(chroot: Boolean) {
        if (!remote && chroot == phoneChroot && phoneLinux == null) return
        phoneLinux = null
        val wasRemote = remote
        selectMode(false, false)
        phoneChroot = chroot
        val h = hubText.trim().trimEnd('/')
        val b = bridgeText.trim().trimEnd('/')
        if (wasRemote || h.isEmpty() || h == AuthPreferences.defaultLocalHubUrl(!chroot)) hubText = AuthPreferences.defaultLocalHubUrl(chroot)
        if (wasRemote || b.isEmpty() || b == AuthPreferences.defaultLocalBridgeUrl(!chroot)) bridgeText = AuthPreferences.defaultLocalBridgeUrl(chroot)
    }

    var savedSnapshot by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        val bridgeHost = AuthPreferences.hostOf(currentBridgeUrl)
        val storedHost = authPrefs.termuxSshHost.first()
        sshHost = if (AuthPreferences.currentRemoteMode && AuthPreferences.isLoopbackHost(storedHost) && bridgeHost.isNotBlank() && !AuthPreferences.isLoopbackHost(bridgeHost)) bridgeHost
        else if (AuthPreferences.currentRemoteMode) storedHost else ""
        sshPort = (if (AuthPreferences.currentRemoteMode) authPrefs.termuxSshPort.first() else 22).toString()
        sshUser = if (AuthPreferences.currentRemoteMode) authPrefs.termuxSshUser.first() else ""
        sshPass = if (AuthPreferences.currentRemoteMode) authPrefs.termuxSshPass.first() else ""
        savedSnapshot = snapshot()
    }
    val hasUnsavedChanges = savedSnapshot != null && snapshot() != savedSnapshot

    fun requestLeave() {
        if (!applying) {
            if (hasUnsavedChanges) showUnsavedDialog = true else onNavigateBack()
        }
    }
    var handledBackRequest by remember { mutableIntStateOf(backRequest) }
    LaunchedEffect(backRequest) {
        if (backRequest != handledBackRequest) {
            handledBackRequest = backRequest
            requestLeave()
        }
    }
    androidx.activity.compose.BackHandler(enabled = (hasUnsavedChanges || applying) && runtimePage == null) { requestLeave() }

    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val text = runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            }.getOrNull().orEmpty()
            if (SshSessionFactory.looksLikePrivateKey(text)) {
                sshKey = text.trim()
                saveFeedback = null
            } else {
                AppToastHelper.showToast(context.getString(R.string.settings_invalid_key), ChatToastType.ERROR, longDuration = true)
            }
        }
    }

    if (showUnsavedDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.servers_settings_screen_unsaved_server_settings),
            message = stringResource(R.string.servers_settings_screen_you_have_unsaved_changes_in_the_server),
            confirmLabel = stringResource(R.string.git_source_control_view_discard_changes),
            dismissLabel = stringResource(R.string.servers_settings_screen_keep_editing),
            destructive = true,
            onConfirm = {
                showUnsavedDialog = false
                onNavigateBack()
            },
            onDismiss = { showUnsavedDialog = false }
        )
    }

    if (showRestartDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.servers_settings_screen_reopen_antigem),
            message = if (remote) stringResource(R.string.servers_settings_screen_settings_saved_reopening_the_app_connects_over)
            else stringResource(R.string.servers_settings_screen_settings_saved_reopening_the_app_restarts_the),
            confirmLabel = stringResource(R.string.servers_settings_screen_reopen_now),
            dismissLabel = stringResource(R.string.bridge_ui_later),
            onConfirm = {
                showRestartDialog = false
                val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
                if (intent != null) {
                    context.startActivity(Intent.makeRestartActivityTask(intent.component))
                    Runtime.getRuntime().exit(0)
                }
            },
            onDismiss = { showRestartDialog = false }
        )
    }

    if (showProfileMenu) {
        val list = remember(profileTick) { authPrefs.listProfiles(true) + authPrefs.listProfiles(false) }
        SettingsEditor(title = stringResource(R.string.agclio_ui_saved_profiles),
            onBack = { showProfileMenu = false }, onSave = { showProfileMenu = false }) {
            if (list.isEmpty()) {
                DsEmptyState(icon = DsRoundedIcons.Folder, title = "暂无配置")
            } else {
                DsSettingsGroup(list.size, containerColor = cardBg) { index ->
                    val o = list[index]
                    val r = o.optBoolean("remote")
                    val type = if (r && o.optBoolean("tunnel")) "SSH 隧道" else if (r) "远程服务器"
                        else if (o.optBoolean("phoneChroot")) "Ubuntu chroot" else "Agclio"
                    DsSettingsRow(title = o.optString("name"), subtitle = type,
                        icon = if (r) DsRoundedIcons.Server else DsRoundedIcons.Terminal,
                        trailing = {
                            DsIconButton(icon = DsRoundedIcons.Edit, label = "更新配置", enabled = r == remote,
                                onClick = { profileToUpdate = o })
                            DsIconButton(icon = DsRoundedIcons.Delete, label = "删除配置",
                                tint = MaterialTheme.colorScheme.error,
                                onClick = { profileToDelete = r to o.optString("name") })
                        },
                        onClick = {
                            remote = r
                            applyProfile(r, o)
                            loadedProfile = r to o.optString("name")
                            showProfileMenu = false
                            saveFeedback = "已加载配置「${o.optString("name")}」，应用后生效。"
                            saveIsError = false
                        })
                }
            }
        }
    }

    if (showSaveProfile) {
        DsConfirmDialog(
            title = if (remote) stringResource(R.string.servers_settings_screen_save_server_profile) else stringResource(R.string.servers_settings_screen_save_local_profile),
            confirmLabel = stringResource(R.string.claude_providers_page_save),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            confirmEnabled = profileName.isNotBlank(),
            onConfirm = {
                authPrefs.saveProfile(remote, profileName.trim(), profileJson(remote, remote && profileWithSecrets))
                showSaveProfile = false; profileTick++
                saveFeedback = "配置「${profileName.trim()}」已保存在本机。"; saveIsError = false
            },
            onDismiss = { showSaveProfile = false }
        ) {
            DsTextField(
                value = profileName,
                onValueChange = { profileName = it },
                label = stringResource(R.string.servers_settings_screen_profile_name),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                placeholder = "例如 家里主机",
                colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
            )
            if (remote) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { profileWithSecrets = !profileWithSecrets }) {
                    DsCheckbox(checked = profileWithSecrets, onCheckedChange = { profileWithSecrets = it })
                    Column {
                        Text(stringResource(R.string.servers_settings_screen_include_ssh_password_and_key), style = AntiGemDesign.typography.rowSubtitle)
                        Text(stringResource(R.string.servers_settings_screen_off_by_default_anyone_using_this_phone), style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (profileWithSecrets) {
                    DsHintBanner(
                        text = "SSH 密码、私钥和代理密钥将随配置保存在本机应用数据中，请注意设备访问安全。",
                        icon = DsRoundedIcons.Warning,
                        tone = DsStatusTone.WARNING
                    )
                }
            }
            if (authPrefs.listProfiles(remote).any { it.optString("name") == profileName.trim() } && profileName.isNotBlank()) {
                DsHintBanner(
                    text = stringResource(R.string.servers_settings_screen_a_profile_with_this_name_will_be),
                    icon = DsRoundedIcons.Warning,
                    tone = DsStatusTone.WARNING
                )
            }
        }
    }

    profileToUpdate?.let { o ->
        val uRemote = o.optBoolean("remote")
        val uName = o.optString("name")
        val hadSecrets = o.has("sshPass")
        DsConfirmDialog(
            title = stringResource(R.string.servers_settings_screen_update_profile),
            message = "“$uName”将被表单中当前的值覆盖" +
                (if (uRemote) (if (hadSecrets) "，包括 SSH 密码和密钥（之前就有）。" else "，不含 SSH 密码和密钥（之前也没有）。") else "。"),
            confirmLabel = stringResource(R.string.claude_settings_screen_update),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = {
                authPrefs.saveProfile(uRemote, uName, profileJson(uRemote, uRemote && hadSecrets))
                profileToUpdate = null; profileTick++
                saveFeedback = "配置「$uName」已更新。"; saveIsError = false
            },
            onDismiss = { profileToUpdate = null }
        )
    }

    profileToDelete?.let { (delRemote, name) ->
        DsConfirmDialog(
            title = stringResource(R.string.servers_settings_screen_delete_profile),
            message = stringResource(R.string.servers_settings_screen_will_be_removed_from_this_phone, name, if (delRemote) "服务器" else "本地"),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = { authPrefs.deleteProfile(delRemote, name); profileToDelete = null; profileTick++ },
            onDismiss = { profileToDelete = null }
        )
    }

    val subtle = MaterialTheme.colorScheme.onSurfaceVariant

    val linuxStates by LinuxEnvironmentManager.states.collectAsState()
    val installedDistros = remember(context, linuxStates) {
        LinuxTerminalRuntime.entries.filter { LinuxEnvironmentManager.installed(context, it) }
    }
    val linuxModeLabel = stringResource(R.string.linux_independent_no_root)
    val runtimeModes = listOf(
        Triple("phone", stringResource(R.string.app_name), if (builtinInstalled) "已安装 · 无需 Root" else "未安装 · 无需 Root"),
        Triple("chroot", "Ubuntu chroot", if (ubuntuInstalls.isNotEmpty()) "已安装 · 需要 Root" else "本机 Ubuntu · 需要 Root"),
        Triple("server", stringResource(R.string.agclio_ui_runtime_server), stringResource(R.string.agclio_ui_runtime_server_detail)),
        Triple("tunnel", stringResource(R.string.agclio_ui_runtime_tunnel), stringResource(R.string.agclio_ui_runtime_tunnel_detail))
    ) + (installedDistros + listOfNotNull(phoneLinux, RuntimeEnvironments.independentDistro(savedEnvironment)))
        .distinct().map { distro ->
            val status = stringResource(if (distro in installedDistros) R.string.linux_maintenance_installed else R.string.linux_maintenance_absent)
            Triple(RuntimeEnvironments.independentSelection(distro), distro.title, "$status · $linuxModeLabel")
        }
    val runtime = when {
        !remote -> phoneLinux?.let(RuntimeEnvironments::independentSelection) ?: if (phoneChroot) "chroot" else "phone"
        tunnel -> "tunnel"
        else -> "server"
    }
    val activeRuntime = when {
        !AuthPreferences.currentRemoteMode -> RuntimeEnvironments.independentDistro(savedEnvironment)
            ?.let(RuntimeEnvironments::independentSelection) ?: if (savedEnvironment == "UBUNTU_CHROOT") "chroot" else "phone"
        AuthPreferences.currentRemoteTunnel -> "tunnel"
        else -> "server"
    }
    val rustHostStatus by LocalServerManager.rustHostStatus.collectAsState()
    val liveBridge = if (remote)
        runtime == activeRuntime && bridgeText.trim().trimEnd('/') == currentBridgeUrl.trim().trimEnd('/') && isBridgeOnline
        else rustHostStatus is LocalServerStatus.Running && LocalServerManager.rustHostConnection().generation != null
    val liveHub = remote && runtime == activeRuntime &&
        hubText.trim().trimEnd('/') == currentHubUrl.trim().trimEnd('/') && isServerOnline
    var previousInstallerState by remember { mutableStateOf(installerState) }
    LaunchedEffect(installerState) {
        if (previousInstallerState !is ai.antigem.data.local.LocalInstallerState.Success && installerState is ai.antigem.data.local.LocalInstallerState.Success && !remote && !phoneChroot) {
            hubText = AuthPreferences.currentHubUrl
            bridgeText = AuthPreferences.currentBridgeHttpUrl
        }
        previousInstallerState = installerState
    }
    Column(
        modifier = Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        DsSectionHeader(stringResource(R.string.linux_guide_mode_title))
        Column(Modifier.selectableGroup()) {
            DsSettingsGroup(runtimeModes.size, containerColor = cardBg) { index ->
                val (target, title, subtitle) = runtimeModes[index]
                val checked = target == runtime
                DsSettingsRow(title = title, subtitle = if (checked && runtime != activeRuntime) "$subtitle · 待应用" else subtitle,
                    modifier = Modifier.selectable(selected = checked, enabled = !applying &&
                        (RuntimeEnvironments.independentDistro(target)?.let {
                            RuntimeEnvironments.independentLinux(context, it).supportsStdio
                        } ?: true), role = Role.RadioButton, onClick = {
                        when (target) {
                            "phone" -> selectPhone(false)
                            "chroot" -> selectPhone(true)
                            "server" -> selectMode(true, false)
                            "tunnel" -> selectMode(true, true)
                            else -> RuntimeEnvironments.independentDistro(target)?.let {
                                selectPhone(false)
                                phoneLinux = it
                            }
                        }
                    }),
                    icon = if (target != "server" && target != "tunnel") DsRoundedIcons.Terminal else DsRoundedIcons.Server,
                    leading = when {
                        target == "phone" -> { @Composable { ai.antigem.ui.components.AppIconImage(contentDescription = null, modifier = Modifier.size(24.dp)) } }
                        target == "chroot" -> { @Composable { LinuxDistroBrandLogo(LinuxTerminalRuntime.UBUNTU.name) } }
                        else -> RuntimeEnvironments.independentDistro(target)?.let { distro ->
                            @Composable { LinuxDistroBrandLogo(distro.name) }
                        }
                    },
                    trailing = { if (checked) Icon(DsRoundedIcons.Check, null, tint = MaterialTheme.colorScheme.onSurface) else Spacer(Modifier.size(24.dp)) })
            }
        }
        DsSectionHeader(stringResource(R.string.linux_settings_local_management))
        DsSettingsGroup(2, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow(title = stringResource(R.string.linux_independent_title),
                    icon = DsRoundedIcons.Runtime, enabled = !applying, showChevron = true,
                    onClick = { runtimePage = RuntimePage.LINUX })
                1 -> DsSettingsRow(title = stringResource(R.string.linux_settings_host_tasks),
                    icon = DsRoundedIcons.Server, enabled = !applying, showChevron = true,
                    onClick = { runtimePage = RuntimePage.HOST_TASKS })
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val allFilesGranted by rememberStoragePermission()
            DsSettingsGroup(1, containerColor = cardBg) {
                DsSettingsRow(title = stringResource(R.string.runtime_all_files_access),
                    icon = DsRoundedIcons.Folder,
                    trailing = { SettingsSwitch(allFilesGranted, onCheckedChange = {
                        TermuxStorageSetupManager.requestStoragePermission(context)
                    }) })
            }
        }
        DsSectionHeader(stringResource(R.string.linux_settings_connection_group))
        val pages = buildList {
            if (!remote && phoneChroot) add(RuntimePage.UBUNTU)
            add(RuntimePage.CONNECTION)
            if (remote || phoneLinux == null) add(RuntimePage.PATHS)
            if (remote) add(RuntimePage.SSH)
            if (remote && !tunnel) add(RuntimePage.PROXY)
            if (remote) add(RuntimePage.FORWARDS)
            add(RuntimePage.SECURITY)
        }
        DsSettingsGroup(pages.size, containerColor = cardBg) { index ->
            val page = pages[index]
            val value = when (page) {
                RuntimePage.CONNECTION -> if (!remote)
                    stringResource(if (liveBridge) R.string.linux_guide_host_connected else R.string.linux_guide_host_disconnected)
                else if (liveHub && liveBridge) "已连接" else "未完全连接"
                RuntimePage.UBUNTU -> ubuntuInstalls.size.toString()
                else -> null
            }
            DsSettingsRow(title = if (page == RuntimePage.CONNECTION && !remote)
                    stringResource(R.string.rust_host_title) else page.title,
                icon = page.icon, enabled = !applying, showChevron = true,
                trailing = { if (value != null) Text(value, style = AntiGemDesign.typography.rowSubtitle,
                    color = if (page == RuntimePage.CONNECTION && liveBridge && (!remote || liveHub)) QuotaGreen else subtle) },
                onClick = { runtimePage = page })
        }
        DsSectionHeader(stringResource(R.string.agclio_ui_runtime_profiles))
        val profileCount = remember(profileTick) { authPrefs.listProfiles(true).size + authPrefs.listProfiles(false).size }
        DsSettingsGroup(2, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow(stringResource(R.string.agclio_ui_saved_profiles), icon = DsRoundedIcons.Folder, enabled = !applying,
                    trailingText = profileCount.toString(), showChevron = true,
                    onClick = { profileTick++; showProfileMenu = true })
                1 -> DsSettingsRow(stringResource(R.string.servers_settings_screen_save_as_profile), icon = DsRoundedIcons.Save, enabled = !applying,
                    showChevron = true,
                    onClick = { profileName = loadedProfile?.takeIf { it.first == remote }?.second.orEmpty(); profileWithSecrets = false; showSaveProfile = true })
            }
        }
        FeatureGuideRow(title = stringResource(R.string.agclio_ui_runtime_guide),
            subtitle = stringResource(R.string.linux_guide_runtime_subtitle), onClick = { showGuide = true })
        if (canFactoryReset) DsSettingsGroup(1, containerColor = cardBg) {
            DsSettingsRow(stringResource(R.string.agclio_ui_factory_reset),
                destructive = true, enabled = !applying, showChevron = true, onClick = { showFactoryReset = true })
        }
        saveFeedback?.let {
            DsHintBanner(text = it, icon = if (saveIsError) DsRoundedIcons.Error else DsRoundedIcons.Success,
                tone = if (saveIsError) DsStatusTone.DANGER else DsStatusTone.SUCCESS)
        }
        if (hasUnsavedChanges || applying) {
        DsButton(
            text = stringResource(if (!remote && !AuthPreferences.currentRemoteMode && runtime != activeRuntime)
                R.string.linux_apply_default_runtime else R.string.linux_save_runtime_settings),
            enabled = !applying, loading = applying,
            leadingIcon = DsRoundedIcons.Save,
            modifier = Modifier.fillMaxWidth(),
            minHeight = 48.dp,
            onClick = {
                val hub = AuthPreferences.normalizeServerUrl(hubText, ai.antigem.data.preferences.AppBuildConfig.hubPort)
                val bridge = if (remote) AuthPreferences.normalizeServerUrl(bridgeText, ai.antigem.data.preferences.AppBuildConfig.bridgePort)
                    else AuthPreferences.defaultLocalBridgeUrl(phoneChroot)
                val problem = when {
                    !remote && phoneLinux?.let { it !in installedDistros } == true ->
                        "所选独立 Linux 环境尚未安装。"
                    !remote && phoneChroot && ai.antigem.data.local.chroot.ChrootManager.activeInstall(context) == null ->
                        "请先安装 Ubuntu chroot（上方「安装或查找」），或选择 Agclio。"
                    bridge == null -> "IDE 桥接地址无效。"
                    hub == null -> "AGY Hub 地址无效。"
                    remote && tunnel && (!AuthPreferences.isLoopbackHost(AuthPreferences.hostOf(bridge)) || !AuthPreferences.isLoopbackHost(AuthPreferences.hostOf(hub))) ->
                        "SSH 隧道模式下两个地址都用 127.0.0.1，加上服务在服务器上监听的端口，例如 http://127.0.0.1:${ai.antigem.data.preferences.AppBuildConfig.bridgePort}。"
                    remote && tunnel && (bridge.startsWith("https://") || hub.startsWith("https://")) ->
                        "SSH 隧道模式下请用 http://（SSH 已经加密连接）。"
                    remote && tunnel && runCatching { java.net.URI(bridge).port == java.net.URI(hub).port }.getOrDefault(false) ->
                        "桥接服务和 hub 需要两个不同的端口。"
                    remote && AuthPreferences.isLoopbackHost(AuthPreferences.hostOf(bridge)) && sshHost.isBlank() ->
                        "远程服务器需要填写它的地址（不能是 127.0.0.1），或填 SSH 主机。"
                    remote && sshHost.isBlank() -> "请填写 SSH 主机。"
                    remote && sshUser.isBlank() -> "请填写 SSH 用户名。"
                    remote && sshPass.isBlank() && !SshSessionFactory.looksLikePrivateKey(sshKey) -> "请填写 SSH 密码或私钥。"
                    remote && sshKey.isNotBlank() && !SshSessionFactory.looksLikePrivateKey(sshKey) -> "SSH 密钥不是有效的私钥。"
                    remote && !tunnel && edgeValue.isNotBlank() && !AuthPreferences.isValidEdgeName(edgeName.trim()) ->
                        "访问头名称只能包含字母、数字和短横线。"
                    remote && !tunnel && edgeValue.isNotBlank() && !AuthPreferences.isValidEdgeValue(edgeValue.trim()) ->
                        "访问头的值必须是 8 到 200 个可见字符，不能包含引号或反斜杠。"
                    else -> null
                }
                if (problem != null || hub == null || bridge == null) {
                    saveFeedback = problem ?: "请检查地址。"
                    saveIsError = true
                    return@DsButton
                }
                hubText = hub
                bridgeText = bridge
                val tokenToSave = if (securityToken.length == AuthPreferences.TOKEN_LENGTH) securityToken else AuthPreferences.generateRandomToken()
                securityToken = tokenToSave
                applying = true
                coroutineScope.launch {
                    try {
                    val switchingLocalRuntime = !AuthPreferences.currentRemoteMode && runtime != activeRuntime
                    if (!remote && runtime != activeRuntime && phoneLinux != null) {
                        val distro = checkNotNull(phoneLinux)
                        val target = RuntimeEnvironments.independentLinux(context, distro)
                        when (val health = target.health()) {
                            RuntimeEnvironmentHealth.Available -> Unit
                            RuntimeEnvironmentHealth.Missing -> error("所选独立 Linux 环境尚未安装。")
                            is RuntimeEnvironmentHealth.Unavailable -> error(health.reason)
                        }
                        check(target.supportsStdio) { "所选环境不支持当前执行引擎。" }
                    }
                    suspend fun applySettings() {
                    onSaveServerUrls(hub, bridge)
                    authPrefs.saveSecurityToken(tokenToSave)
                    authPrefs.saveRemoteModeSync(remote)
                    authPrefs.saveRemoteTunnelSync(remote && tunnel)
                    if (!remote) {
                        val independent = phoneLinux
                        if (independent != null) {
                            authPrefs.setEnvironmentType(RuntimeEnvironments.independentSelection(independent))
                            authPrefs.applyLocalRuntimeUrls(chroot = false)
                        } else if (phoneChroot) ai.antigem.data.local.chroot.ChrootManager.activeInstall(context)?.let {
                            ai.antigem.data.local.chroot.ChrootManager.activate(context, it)
                        } else ai.antigem.data.local.chroot.ChrootManager.useTermux(context)
                    }
                    if (remote) {
                        authPrefs.saveSshSettings(sshHost.trim(), sshPort.toIntOrNull() ?: 22, sshUser.trim(), sshPass)
                        authPrefs.saveSshKeySync(sshKey, sshPassphrase)
                        authPrefs.saveRemoteBinariesSync(remoteBridgeBin, remoteAgyBin, remoteClaudeBin, remoteOpenCodeBin, remoteCodexBin)
                        authPrefs.saveRemoteInstallDirSync(remoteInstallDir)
                        authPrefs.saveRemoteListenSync(listenBridge, listenHub, listenBind)
                        authPrefs.saveEdgeHeaderSync(edgeName, edgeValue)
                    } else {
                        // A Linux guest resolves its own CLI. Do not write hidden paths
                        // belonging to other environments when applying its selection.
                        if (phoneLinux == null && !phoneChroot) {
                            authPrefs.saveAgyBinaryPath(agyBinPath.trim().ifBlank { authPrefs.getDefaultAgyBinaryPath() })
                            authPrefs.saveClaudeBinaryPath(claudeBinPath.trim().ifBlank { authPrefs.getDefaultClaudeBinaryPath() })
                            authPrefs.saveOpenCodeBinaryPath(openCodeBinPath.trim().ifBlank { authPrefs.getDefaultOpenCodeBinaryPath() })
                            authPrefs.saveCodexBinaryPath(codexBinPath.trim().ifBlank { authPrefs.getDefaultCodexBinaryPath() })
                        } else if (phoneChroot) {
                            authPrefs.saveChrootBinariesSync(authPrefs.getChrootBridgeBinSync(), chrootAgyBin, chrootClaudeBin, chrootOpenCodeBin, chrootCodexBin)
                        }
                    }
                    }
                    when {
                        switchingLocalRuntime && remote -> LocalServerManager.leaveLocalRuntime(context) { applySettings() }
                        switchingLocalRuntime -> LocalServerManager.applyLocalRuntimeSelection(context) { applySettings() }
                        else -> applySettings()
                    }
                    savedSnapshot = snapshot()
                    saveFeedback = if (switchingLocalRuntime && !remote) "已保存新任务的默认运行环境。"
                        else "服务器、连接和安全设置已保存。"
                    saveIsError = false
                    if (!switchingLocalRuntime) showRestartDialog = true
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        saveFeedback = error.message?.take(512)?.ifBlank { null } ?: "保存失败，请重试。"
                        saveIsError = true
                    } finally {
                        applying = false
                    }
                }
            }
        )


        }
    }

    FactoryResetDialogs(showFactoryReset) { showFactoryReset = false }
    runtimePage?.let { page ->
        if (page == RuntimePage.LINUX) {
            SettingsSubPage(title = stringResource(R.string.linux_independent_title), onBack = { runtimePage = null }) {
                IndependentLinuxSettings(cardBg, onOpenLocalTerminal, onInstallTermux)
            }
        } else if (page == RuntimePage.HOST_TASKS) {
            SettingsSubPage(title = stringResource(R.string.linux_settings_host_tasks), onBack = { runtimePage = null }) {
                RuntimeHostSettings(cardBg)
            }
        } else if (page == RuntimePage.CONNECTION && !remote) {
            SettingsSubPage(title = stringResource(R.string.rust_host_title), onBack = { runtimePage = null }) {
                RustHostControls()
            }
        } else SettingsEditor(title = page.title, onBack = { runtimePage = null }, onSave = { runtimePage = null }) {
            when (page) {
                RuntimePage.LINUX, RuntimePage.HOST_TASKS -> Unit // Separate pages handled above.
                RuntimePage.CONNECTION -> {
            if (!remote) {
                Unit // Local Rust host has its own read-only configuration page above.
            } else {
            if (tunnel) Hint("SSH 隧道使用 127.0.0.1 与服务端监听端口。")
            RuntimeFormCard {
                Text("IDE Bridge", style = AntiGemDesign.typography.rowTitle)
                StatusLine(bridgeTestStatus?.first ?: liveBridge, "Bridge", AuthPreferences.normalizeServerUrl(bridgeText, ai.antigem.data.preferences.AppBuildConfig.bridgePort) ?: "地址无效")
                bridgeTestStatus?.let {
                    if (it.first == null) DsLoadingRow(label = it.second)
                    else DsHintBanner(text = it.second, tone = if (it.first == true) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
                }
                ai.antigem.ui.agents.BridgeVersionLine()

                DsTextField(
                    value = bridgeText,
                    onValueChange = { bridgeText = it; saveFeedback = null; bridgeTestStatus = null },
                    label = stringResource(R.string.servers_settings_screen_ide_bridge_address),
                    placeholder = if (remote && !tunnel) "https://bridge.example.com" else AuthPreferences.DEFAULT_BRIDGE_HTTP_URL,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                )

                DsButton(
                        text = stringResource(R.string.servers_settings_screen_test_bridge),
                        kind = DsButtonKind.SECONDARY,
                        enabled = !isTestingBridge,
                        loading = isTestingBridge,
                        modifier = Modifier.fillMaxWidth(),
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = {
                            val url = AuthPreferences.normalizeServerUrl(bridgeText, ai.antigem.data.preferences.AppBuildConfig.bridgePort)
                            if (url == null) { bridgeTestStatus = false to "地址无效"; return@DsButton }
                            isTestingBridge = true
                            bridgeTestStatus = null to "正在连接 $url…"
                            coroutineScope.launch {
                                val (ok, msg) = probeBridge(url, securityToken, edgeOrNull())
                                isTestingBridge = false
                                bridgeTestStatus = ok to (if (ok) "桥接可访问（$msg）" else "桥接：$msg")
                            }
                        }
                    )
            }
            RuntimeFormCard {
                Text("AGY Hub", style = AntiGemDesign.typography.rowTitle)
                StatusLine(hubTestStatus?.first ?: liveHub, "Hub", AuthPreferences.normalizeServerUrl(hubText, ai.antigem.data.preferences.AppBuildConfig.hubPort) ?: "地址无效")
                AgyRemoteControlStatus(online = liveHub && AuthPreferences.normalizeServerUrl(hubText,
                    ai.antigem.data.preferences.AppBuildConfig.hubPort) == AuthPreferences.normalizeServerUrl(
                    AuthPreferences.currentHubUrl, ai.antigem.data.preferences.AppBuildConfig.hubPort))
                hubTestStatus?.let {
                    if (it.first == null) DsLoadingRow(label = it.second)
                    else DsHintBanner(text = it.second, tone = if (it.first == true) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
                }
                DsTextField(
                    value = hubText,
                    onValueChange = { hubText = it; saveFeedback = null; hubTestStatus = null },
                    label = stringResource(R.string.servers_settings_screen_agy_hub_address),
                    placeholder = if (remote && !tunnel) "https://hub.example.com" else AuthPreferences.DEFAULT_HUB_URL,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                )


                DsButton(
                        text = stringResource(R.string.servers_settings_screen_test_hub),
                        kind = DsButtonKind.SECONDARY,
                        enabled = !isTestingHub,
                        loading = isTestingHub,
                        modifier = Modifier.fillMaxWidth(),
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = {
                            val url = AuthPreferences.normalizeServerUrl(hubText, ai.antigem.data.preferences.AppBuildConfig.hubPort)
                            if (url == null) { hubTestStatus = false to "地址无效"; return@DsButton }
                            isTestingHub = true
                            hubTestStatus = null to "正在连接 $url…"
                            coroutineScope.launch {
                                val (ok, msg) = probeHub(url, edgeOrNull())
                                isTestingHub = false
                                hubTestStatus = ok to (if (ok) "Hub 可访问（$msg）" else "Hub：$msg")
                            }
                        }
                    )
            }
            if (remote && !tunnel) RuntimeFormCard {

                    Text(stringResource(R.string.servers_settings_screen_ports_on_the_server), style = AntiGemDesign.typography.rowTitle)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                        DsTextField(
                            value = listenBridge,
                            onValueChange = { listenBridge = it.filter(Char::isDigit); saveFeedback = null },
                            label = stringResource(R.string.servers_settings_screen_bridge_listens_on),
                            placeholder = ai.antigem.data.preferences.AppBuildConfig.bridgePort.toString(),
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                        DsTextField(
                            value = listenHub,
                            onValueChange = { listenHub = it.filter(Char::isDigit); saveFeedback = null },
                            label = stringResource(R.string.servers_settings_screen_hub_listens_on),
                            placeholder = ai.antigem.data.preferences.AppBuildConfig.hubPort.toString(),
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                    }
                    DsTextField(
                        value = listenBind,
                        onValueChange = { listenBind = it; saveFeedback = null },
                        label = stringResource(R.string.servers_settings_screen_bridge_bind_address),
                        placeholder = stringResource(R.string.servers_settings_bind_placeholder),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                
            }
            if (remote && AuthPreferences.currentRemoteMode) {
                RemoteServerCard(cardBg, subtle, onShowLog = {
                    RemoteServerManager.refreshLog(context)
                    showServerLog = true
                })
            }

            }
                }
                RuntimePage.PATHS -> {
            // Local Bridge is the authenticated APK-owned Rust host, not a user-selected executable.
            DsSettingsGroup(if (remote) 5 else 4, containerColor = cardBg) { index ->
                when (if (remote) index else index + 1) {
                    0 -> RuntimePathField("IDE Bridge", remoteBridgeBin, RemoteServerManager.defaultBridgeBin(remoteInstallDir)) { value ->
                        remoteBridgeBin = value
                        saveFeedback = null
                    }
                    1 -> RuntimePathField("Antigravity", if (remote) remoteAgyBin else if (phoneChroot) chrootAgyBin else agyBinPath,
                        if (remote) RemoteServerManager.DEFAULT_AGY_BIN else if (phoneChroot) RemoteServerManager.DEFAULT_AGY_BIN else authPrefs.getDefaultAgyBinaryPath()) { value ->
                        when { remote -> remoteAgyBin = value; phoneChroot -> chrootAgyBin = value; else -> agyBinPath = value }
                        saveFeedback = null
                    }
                    2 -> RuntimePathField("Claude Code", if (remote) remoteClaudeBin else if (phoneChroot) chrootClaudeBin else claudeBinPath,
                        if (remote) RemoteServerManager.DEFAULT_CLAUDE_BIN else if (phoneChroot) RemoteServerManager.DEFAULT_CLAUDE_BIN else authPrefs.getDefaultClaudeBinaryPath()) { value ->
                        when { remote -> remoteClaudeBin = value; phoneChroot -> chrootClaudeBin = value; else -> claudeBinPath = value }
                        saveFeedback = null
                    }
                    3 -> RuntimePathField("OpenCode", if (remote) remoteOpenCodeBin else if (phoneChroot) chrootOpenCodeBin else openCodeBinPath,
                        if (remote) RemoteServerManager.DEFAULT_OPENCODE_BIN else if (phoneChroot) RemoteServerManager.DEFAULT_OPENCODE_BIN else authPrefs.getDefaultOpenCodeBinaryPath()) { value ->
                        when { remote -> remoteOpenCodeBin = value; phoneChroot -> chrootOpenCodeBin = value; else -> openCodeBinPath = value }
                        saveFeedback = null
                    }
                    4 -> RuntimePathField("Codex", if (remote) remoteCodexBin else if (phoneChroot) chrootCodexBin else codexBinPath,
                        if (remote) RemoteServerManager.DEFAULT_CODEX_BIN else if (phoneChroot) RemoteServerManager.DEFAULT_CODEX_BIN else authPrefs.getDefaultCodexBinaryPath()) { value ->
                        when { remote -> remoteCodexBin = value; phoneChroot -> chrootCodexBin = value; else -> codexBinPath = value }
                        saveFeedback = null
                    }

                }
            }
            DsSettingsGroup(1, containerColor = cardBg) {
                DsSettingsRow(title = "恢复默认路径", icon = DsRoundedIcons.Refresh, onClick = {
                    when {
                        remote -> { remoteBridgeBin = ""; remoteAgyBin = ""; remoteClaudeBin = ""; remoteOpenCodeBin = ""; remoteCodexBin = ""; remoteInstallDir = ".antigem" }
                        phoneChroot -> { chrootAgyBin = ""; chrootClaudeBin = ""; chrootOpenCodeBin = ""; chrootCodexBin = "" }
                        else -> { agyBinPath = ""; claudeBinPath = ""; openCodeBinPath = ""; codexBinPath = "" }
                    }
                    saveFeedback = null
                })
            }
            if (remote) RuntimeFormCard {
                DsTextField(value = remoteInstallDir, onValueChange = {
                    if (remoteBridgeBin == RemoteServerManager.defaultBridgeBin(remoteInstallDir)) remoteBridgeBin = RemoteServerManager.defaultBridgeBin(it)
                    remoteInstallDir = it; saveFeedback = null
                }, label = stringResource(R.string.servers_settings_screen_bridge_folder_in_the_server_home), modifier = Modifier.fillMaxWidth(),
                    placeholder = "例如 ~/.local/share/agclio")
            }

                }
                RuntimePage.SSH -> {
            // ----- SSH -----
            DsGroupedCard(containerColor = cardBg) {
                Column(Modifier.padding(AntiGemDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(DsRoundedIcons.Terminal, null, tint = subtle, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.servers_settings_screen_ssh_access), style = AntiGemDesign.typography.rowTitle)
                            Text(stringResource(R.string.servers_settings_screen_used_to_install_start_and_stop_the), style = AntiGemDesign.typography.rowSubtitle, color = subtle)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                        DsTextField(
                            value = sshHost,
                            onValueChange = { sshHost = it; sshTestStatus = null; saveFeedback = null },
                            label = stringResource(R.string.servers_settings_screen_ssh_host),
                            placeholder = stringResource(R.string.servers_settings_screen_server_host_or_ip),
                            modifier = Modifier.weight(2f),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                        )
                        DsTextField(
                            value = sshPort,
                            onValueChange = { sshPort = it.filter(Char::isDigit); sshTestStatus = null; saveFeedback = null },
                            label = stringResource(R.string.cloud_preview_port),
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            placeholder = "22"
                        )
                    }
                    DsTextField(
                        value = sshUser,
                        onValueChange = { sshUser = it; sshTestStatus = null; saveFeedback = null },
                        label = stringResource(R.string.servers_settings_screen_user),
                        placeholder = stringResource(R.string.servers_settings_screen_not_root_if_you_can_avoid_it),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    var authTab by remember(sshKey.isNotBlank()) { mutableStateOf(if (sshKey.isNotBlank()) "key" else "password") }
                    Text("认证凭据", style = AntiGemDesign.typography.rowTitle)
                    SettingsSegments(listOf("password" to "密码", "key" to "私钥"), authTab, { authTab = it })
                    if (authTab == "password") {
                    DsPasswordField(
                        value = sshPass,
                        onValueChange = { sshPass = it; sshTestStatus = null; saveFeedback = null },
                        label = stringResource(R.string.servers_settings_screen_password_optional_when_a_key_is_set),
                        showDescription = "显示密码",
                        hideDescription = "隐藏密码",
                        modifier = Modifier.fillMaxWidth()
                    )

                        if (sshKey.isNotBlank()) {
                            Hint("已配置私钥，连接时仍可使用私钥。")
                            DsSettingsRow(title = "移除私钥", destructive = true, onClick = {
                                sshKey = ""; sshPassphrase = ""; sshTestStatus = null; saveFeedback = null
                            })
                        }
                    } else {
                    DsTextField(
                        value = sshKey,
                        onValueChange = { sshKey = it; sshTestStatus = null; saveFeedback = null },
                        label = stringResource(R.string.servers_settings_screen_private_key_recommended),
                        placeholder = "-----BEGIN OPENSSH PRIVATE KEY-----",
                        singleLine = false,
                        minLines = 3,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                        DsButton(
                            text = stringResource(R.string.servers_settings_screen_choose_key_file),
                            kind = DsButtonKind.SECONDARY,
                            modifier = Modifier.weight(1f),
                            minHeight = AntiGemDesign.sizes.touchTarget,
                            onClick = { keyPicker.launch(arrayOf("*/*")) }
                        )
                        DsButton(
                            text = stringResource(R.string.servers_settings_screen_paste_key),
                            kind = DsButtonKind.SECONDARY,
                            modifier = Modifier.weight(1f),
                            minHeight = AntiGemDesign.sizes.touchTarget,
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                val text = cm?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                                if (SshSessionFactory.looksLikePrivateKey(text)) { sshKey = text.trim(); saveFeedback = null }
                                else AppToastHelper.showToast(context.getString(R.string.settings_no_private_key), ChatToastType.ERROR)
                            }
                        )
                    }
                    if (sshKey.isNotBlank()) {
                        DsPasswordField(
                            value = sshPassphrase,
                            onValueChange = { sshPassphrase = it; saveFeedback = null },
                            label = stringResource(R.string.servers_settings_screen_key_passphrase_if_it_has_one),
                            showDescription = "显示口令",
                            hideDescription = "隐藏口令",
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    DsPasswordField(
                        value = sshPass,
                        onValueChange = { sshPass = it; sshTestStatus = null; saveFeedback = null },
                        label = stringResource(R.string.servers_settings_screen_password_optional_when_a_key_is_set),
                        showDescription = "显示密码",
                        hideDescription = "隐藏密码",
                        modifier = Modifier.fillMaxWidth()
                    )

                    }
                    sshTestStatus?.let {
                        if (it.first == null) DsLoadingRow(label = it.second)
                        else DsHintBanner(text = it.second, tone = if (it.first == true) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                        DsButton(
                            text = stringResource(R.string.servers_settings_screen_test_ssh),
                            kind = DsButtonKind.SECONDARY,
                            enabled = !isTestingSsh,
                            loading = isTestingSsh,
                            modifier = Modifier.weight(1f),
                            minHeight = AntiGemDesign.sizes.touchTarget,
                            onClick = {
                                val host = sshHost.trim()
                                if (host.isBlank() || sshUser.isBlank()) { sshTestStatus = false to "请先填写主机和用户名"; return@DsButton }
                                isTestingSsh = true
                                sshTestStatus = null to "正在连接 $host…"
                                val prevKey = AuthPreferences.currentSshPrivateKey
                                val prevPass = AuthPreferences.currentSshKeyPassphrase
                                AuthPreferences.currentSshPrivateKey = sshKey.trim()
                                AuthPreferences.currentSshKeyPassphrase = sshPassphrase
                                coroutineScope.launch {
                                    val res = RemoteServerManager.testSsh(host, sshPort.toIntOrNull() ?: 22, sshUser.trim(), sshPass)
                                    AuthPreferences.currentSshPrivateKey = prevKey
                                    AuthPreferences.currentSshKeyPassphrase = prevPass
                                    isTestingSsh = false
                                    sshTestStatus = res.fold(
                                        { true to ("SSH 可用：" + it.replace('\n', ' ')) },
                                        { false to (it.message ?: "SSH 连接失败") }
                                    )
                                }
                            }
                        )
                        DsButton(
                            text = stringResource(R.string.servers_settings_screen_forget_host_key),
                            kind = DsButtonKind.SECONDARY,
                            modifier = Modifier.weight(1f),
                            minHeight = AntiGemDesign.sizes.touchTarget,
                            onClick = {
                                SshSessionFactory.forgetHostKey(sshHost.trim(), sshPort.toIntOrNull() ?: 22)
                                AppToastHelper.showToast(context.getString(R.string.settings_host_key_forgotten), ChatToastType.SUCCESS, longDuration = true)
                            }
                        )
                    }
                    Hint(stringResource(R.string.servers_settings_screen_the_server_s_ssh_key_is_pinned))

                }
            }

                }
                RuntimePage.PROXY -> {
            DsGroupedCard(containerColor = cardBg) {
                Column(Modifier.padding(AntiGemDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(DsRoundedIcons.Security, null, tint = subtle, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.servers_settings_screen_proxy_access_header_second_layer), style = AntiGemDesign.typography.rowTitle)
                            Text("可选：为发往反向代理的请求附加校验头，不校验请留空。", style = AntiGemDesign.typography.rowSubtitle, color = subtle)
                        }
                    }
                    DsTextField(
                        value = edgeName,
                        onValueChange = { edgeName = it.trim(); saveFeedback = null },
                        label = stringResource(R.string.servers_settings_screen_header_name),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = "例如 X-Access-Token"
                    )
                    DsPasswordField(
                        value = edgeValue,
                        onValueChange = { edgeValue = it.trim(); saveFeedback = null },
                        label = stringResource(R.string.servers_settings_screen_header_value_secret),
                        showDescription = "显示密钥",
                        hideDescription = "隐藏密钥",
                        supportingText = stringResource(R.string.servers_settings_screen_empty_off),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                        DsButton(
                            text = stringResource(R.string.servers_settings_screen_generate),
                            kind = DsButtonKind.SECONDARY,
                            leadingIcon = DsRoundedIcons.RouteSwitch,
                            modifier = Modifier.weight(1f),
                            minHeight = AntiGemDesign.sizes.touchTarget,
                            onClick = { edgeValue = AuthPreferences.generateEdgeHeaderValue(); saveFeedback = null }
                        )
                        DsButton(
                            text = stringResource(R.string.servers_settings_screen_copy_nginx_rule),
                            kind = DsButtonKind.SECONDARY,
                            enabled = edgeValue.isNotBlank(),
                            leadingIcon = DsRoundedIcons.Copy,
                            modifier = Modifier.weight(1f),
                            minHeight = AntiGemDesign.sizes.touchTarget,
                            onClick = {
                                val nginxVar = "http_" + edgeName.trim().lowercase().replace('-', '_')
                                val snippet = "map \$$nginxVar \$antigem_key_ok { default 0; \"${edgeValue.trim()}\" 1; }\n\n" +
                                    "# put this in every server { } block of the bridge and of the hub:\nif (\$antigem_key_ok = 0) { return 444; }"
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                cm?.setPrimaryClip(android.content.ClipData.newPlainText("nginx rule", snippet))
                                AppToastHelper.showToast(context.getString(R.string.settings_nginx_rule_copied), ChatToastType.SUCCESS)
                            }
                        )
                    }
                }
            }


                }
                RuntimePage.SECURITY -> {
        // ----- Security token -----
        DsGroupedCard(containerColor = cardBg) {
            Column(Modifier.padding(AntiGemDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(DsRoundedIcons.Security, null, tint = subtle, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.servers_settings_screen_security_token_header_obfuscation), style = AntiGemDesign.typography.rowTitle)
                        Text(
                            if (remote && tunnel) stringResource(R.string.servers_settings_screen_the_secret_that_protects_the_bridge_the)
                            else if (remote) stringResource(R.string.servers_settings_screen_the_secret_that_protects_the_bridge_the_2)
                            else stringResource(R.string.servers_settings_screen_12_char_token_framing_localhost_requests_to),
                            style = AntiGemDesign.typography.rowSubtitle, color = subtle
                        )
                    }
                }
                DsPasswordField(
                    value = securityToken,
                    onValueChange = {
                        securityToken = it.take(AuthPreferences.TOKEN_LENGTH).filter { c -> c.isLetterOrDigit() }
                        saveFeedback = null
                    },
                    label = stringResource(R.string.servers_settings_screen_12_character_secret_token),
                    modifier = Modifier.fillMaxWidth(),
                    showDescription = "显示令牌",
                    hideDescription = "隐藏令牌",
                    supportingText = "${securityToken.length}/12 位字符"
                )
                val framedHeader = AuthPreferences.buildFramedHeader(securityToken)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    DsButton(
                        text = stringResource(R.string.servers_settings_screen_randomize),
                        kind = DsButtonKind.SECONDARY,
                        leadingIcon = DsRoundedIcons.RouteSwitch,
                        modifier = Modifier.weight(1f),
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = { securityToken = AuthPreferences.generateRandomToken(); saveFeedback = null }
                    )
                    DsButton(
                        text = stringResource(R.string.servers_settings_screen_copy_header),
                        kind = DsButtonKind.SECONDARY,
                        leadingIcon = DsRoundedIcons.Copy,
                        modifier = Modifier.weight(1f),
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Framed Security Header", framedHeader))
                            AppToastHelper.showToast("已复制认证请求头", ChatToastType.SUCCESS)
                        }
                    )
                }
            }
        }


                }
                RuntimePage.FORWARDS -> {
            val reservedPorts = buildSet {
                if (tunnel) {
                    AuthPreferences.normalizeServerUrl(bridgeText, ai.antigem.data.preferences.AppBuildConfig.bridgePort)?.let { runCatching { java.net.URI(it).port }.getOrNull() }?.takeIf { it > 0 }?.let(::add)
                    AuthPreferences.normalizeServerUrl(hubText, ai.antigem.data.preferences.AppBuildConfig.hubPort)?.let { runCatching { java.net.URI(it).port }.getOrNull() }?.takeIf { it > 0 }?.let(::add)
                }
                add(ai.antigem.data.remote.AndroidLocalBridgeServer.instance.boundPort)
            }
            PortForwardsCard(cardBg, subtle, reservedPorts)


                }
                RuntimePage.UBUNTU -> {
                ai.antigem.ui.settings.chroot.ChrootRuntimeCard(cardBg, cardBorder, onManage = { path ->
                    if (hasUnsavedChanges) {
                        runtimePage = null
                        saveFeedback = "请先应用运行环境配置，再管理 Ubuntu。"
                        saveIsError = false
                    } else { runtimePage = null; onManageChroot(path) }
                }, onInstalled = {
                    hubText = AuthPreferences.currentHubUrl
                    bridgeText = AuthPreferences.currentBridgeHttpUrl
                    runtimePage = null
                    if (!AuthPreferences.currentRemoteMode && !hasUnsavedChanges) showRestartDialog = true
                })

                }
            }
        }
    }
    if (showServerLog) ServerLogDialog(context) { showServerLog = false }

    if (showGuide) {
        FeatureGuideDialog(title = stringResource(R.string.agclio_ui_runtime_guide), onDismiss = { showGuide = false }) {
            FeatureGuideSection(stringResource(R.string.linux_guide_mode_title),
                stringResource(R.string.linux_guide_termux),
                stringResource(R.string.linux_guide_independent),
                stringResource(R.string.linux_guide_chroot),
                stringResource(R.string.linux_guide_remote),
                stringResource(R.string.linux_guide_tunnel))
            FeatureGuideSection(stringResource(R.string.linux_guide_get_started),
                stringResource(R.string.linux_guide_install),
                stringResource(R.string.linux_guide_select),
                stringResource(R.string.linux_guide_components),
                stringResource(R.string.linux_guide_guest_cli))
            FeatureGuideSection(stringResource(R.string.linux_settings_host_tasks),
                stringResource(R.string.runtime_host_boundary),
                stringResource(R.string.linux_guide_services))
            FeatureGuideSection(stringResource(R.string.linux_guide_proxy_title),
                stringResource(R.string.linux_guide_proxy),
                stringResource(R.string.linux_guide_headers),
                stringResource(R.string.linux_guide_forward))
        }
    }
}

@Composable
private fun RuntimeFormCard(content: @Composable () -> Unit) {
    SettingsGroupCard {
        Column(Modifier.padding(SettingsDesign.PageGutter),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) { content() }
    }
}

private enum class RuntimePage(val title: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    CONNECTION("服务连接", DsRoundedIcons.Runtime),
    HOST_TASKS("后台任务与服务", DsRoundedIcons.Server),
    PATHS("智能体路径", DsRoundedIcons.Terminal),
    SSH("SSH 配置", DsRoundedIcons.Lock),
    PROXY("代理访问头", DsRoundedIcons.Security),
    FORWARDS("端口转发", DsRoundedIcons.Ethernet),
    SECURITY("安全设置", DsRoundedIcons.Security),
    UBUNTU("Ubuntu 管理", DsRoundedIcons.Runtime),
    LINUX("Linux", DsRoundedIcons.Runtime)
}

@Composable
private fun RuntimePathField(title: String, value: String, default: String, onChange: (String) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    DsSettingsRow(title = title, icon = DsRoundedIcons.Terminal,
        trailingText = if (value.isBlank() || value == default) "默认" else "自定义",
        showChevron = true, onClick = { draft = value; editing = true })
    if (editing) DsConfirmDialog(title = title,
        confirmLabel = "确定", dismissLabel = "取消",
        onConfirm = { onChange(draft.trim()); editing = false },
        onDismiss = { editing = false }) {
        DsTextField(value = draft, onValueChange = { draft = it }, label = "二进制文件路径",
            placeholder = default, modifier = Modifier.fillMaxWidth(), supportingText = "留空使用默认路径")
    }
}

@Composable
private fun PortForwardsCard(cardBg: Color, subtle: Color, reservedPorts: Set<Int>) {
    val context = LocalContext.current
    val prefs = remember(context) { AuthPreferences.getInstance(context) }
    var list by remember { mutableStateOf(prefs.getPortForwardsSync()) }
    var editing by remember { mutableStateOf<Int?>(null) }
    var deleting by remember { mutableStateOf<Int?>(null) }
    var serverPort by remember { mutableStateOf("") }
    var localPort by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val tunnels by RemoteServerManager.tunnels.collectAsState()
    val ssh by RemoteServerManager.sshState.collectAsState()
    val live = AuthPreferences.currentRemoteMode

    fun persist(next: List<AuthPreferences.PortForward>) {
        list = next
        prefs.savePortForwardsSync(next)
        RemoteServerManager.resyncTunnels()
    }
    fun edit(index: Int) {
        val item = list.getOrNull(index)
        serverPort = item?.serverPort?.toString().orEmpty()
        localPort = item?.localPort?.toString().orEmpty()
        name = item?.name.orEmpty()
        error = null
        editing = index
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("转发规则（${list.size}）", style = AntiGemDesign.typography.rowTitle, modifier = Modifier.weight(1f))
        DsIconButton(icon = DsRoundedIcons.Add, label = "添加转发", onClick = { edit(-1) })
    }
    Hint("修改立即生效。")
    if (list.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Server, title = "暂无端口转发")
    else DsSettingsGroup(list.size, containerColor = cardBg) { index ->
        val f = list[index]
        val active = live && tunnels.any { it.startsWith("phone 127.0.0.1:${f.localPort} ") }
        val failed = live && tunnels.any { it.contains("phone port ${f.localPort} not forwarded") }
        val state = when {
            !f.enabled -> "已关闭"
            active -> "已启用"
            failed -> "端口打开失败"
            !live -> "应用服务器模式后启动"
            !ssh.connected -> "等待 SSH 连接"
            else -> "正在打开…"
        }
        DsSettingsRow(title = f.name.ifBlank { "端口 ${f.serverPort}" },
            subtitle = "${f.serverPort} → ${f.localPort} · $state",
            leading = { Surface(Modifier.size(8.dp), shape = CircleShape,
                color = when { active && f.enabled -> QuotaGreen; failed && f.enabled -> AppColors.danger; f.enabled -> AppColors.warning; else -> subtle }) {} },
            trailing = { DsSwitch(checked = f.enabled, onCheckedChange = { on ->
                persist(list.toMutableList().also { it[index] = f.copy(enabled = on) })
            }) }, showChevron = true, onClick = { edit(index) })
    }
    editing?.let { index ->
        DsConfirmDialog(title = if (index < 0) "添加转发" else "编辑转发", confirmLabel = "保存", dismissLabel = "取消",
            onDismiss = { editing = null },
            onConfirm = {
                val sp = serverPort.toIntOrNull()
                val lp = localPort.toIntOrNull() ?: sp
                error = when {
                    sp == null || sp !in 1..65535 -> "请输入服务器端口（1-65535）。"
                    lp == null || lp !in 1024..65535 -> "手机端口需在 1024-65535 之间。"
                    lp in reservedPorts -> "手机端口已被应用占用。"
                    list.withIndex().any { it.index != index && it.value.localPort == lp } -> "手机端口已在列表中。"
                    else -> null
                }
                if (error == null && sp != null && lp != null) {
                    val item = AuthPreferences.PortForward(sp, lp, name.trim(), list.getOrNull(index)?.enabled ?: true)
                    persist(if (index < 0) list + item else list.toMutableList().also { it[index] = item })
                    editing = null
                }
            }) {
            DsTextField(name, { name = it.take(40) }, label = "名称（可选）", placeholder = "例如 Web 预览", colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
            Row(horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                DsTextField(serverPort, { serverPort = it.filter(Char::isDigit).take(5); error = null }, label = "服务器端口",
                    modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        placeholder = "例如 3000",
                        colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                DsTextField(localPort, { localPort = it.filter(Char::isDigit).take(5); error = null }, label = "手机端口",
                    placeholder = serverPort, modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            }
            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            list.getOrNull(index)?.let { item ->
                DsSettingsRow(title = "复制地址", icon = DsRoundedIcons.Copy, onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("Forwarded address", "http://127.0.0.1:${item.localPort}"))
                    AppToastHelper.showToast("已复制地址", ChatToastType.SUCCESS)
                })
                DsSettingsRow(title = "删除转发", destructive = true, onClick = { editing = null; deleting = index })
            }
        }
    }
    deleting?.let { index ->
        DsConfirmDialog(title = "删除端口转发？", confirmLabel = "删除", dismissLabel = "取消", destructive = true,
            onConfirm = { persist(list.filterIndexed { i, _ -> i != index }); deleting = null },
            onDismiss = { deleting = null })
    }
}

@Composable
internal fun AgyHubOwnerControls() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val statuses by LocalServerManager.agyHubStatuses.collectAsState()
    val currentRuntime by RuntimeEnvironments.observeCurrent(context).collectAsState(
        initial = remember { RuntimeEnvironments.current(context) }
    )
    val currentRuntimeLabel = when (currentRuntime.identity.type) {
        ai.antigem.data.local.RuntimeEnvironmentType.TERMUX -> "Termux"
        ai.antigem.data.local.RuntimeEnvironmentType.INDEPENDENT_LINUX ->
            RuntimeEnvironments.independentDistro(currentRuntime)?.title ?: currentRuntime.id
        ai.antigem.data.local.RuntimeEnvironmentType.UBUNTU_CHROOT -> "Ubuntu Chroot"
        ai.antigem.data.local.RuntimeEnvironmentType.ANDROID_NATIVE -> "Android Native"
    }
    val state = statuses[currentRuntime.id] ?: LocalServerManager.AgyHubPreviewStatus(runtimeId = currentRuntime.id)
    val available = LocalServerManager.agyHubSelectionAvailable(context)
    var busy by remember(currentRuntime.id) { mutableStateOf(false) }
    var action by remember(currentRuntime.id) { mutableStateOf<String?>(null) }
    var error by remember(currentRuntime.id) { mutableStateOf<String?>(null) }
    val phase = when (state.phase) {
        LocalServerManager.AgyHubPreviewPhase.READY -> if (state.loggedIn == true) "已认证" else "已启动 · 待登录"
        LocalServerManager.AgyHubPreviewPhase.STARTING -> "正在启动"
        LocalServerManager.AgyHubPreviewPhase.FAILED -> if (state.selected) "未确认 · 保留所有权保护" else "启动失败"
        LocalServerManager.AgyHubPreviewPhase.UNREACHABLE -> "原生连接未确认"
        LocalServerManager.AgyHubPreviewPhase.EXITED -> "已退出"
        LocalServerManager.AgyHubPreviewPhase.STOPPED -> "已停止"
    }
    DsStatusPill(label = "Rust Hub · $phase", tone = when (state.phase) {
        LocalServerManager.AgyHubPreviewPhase.READY -> if (state.loggedIn == true) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
        LocalServerManager.AgyHubPreviewPhase.FAILED, LocalServerManager.AgyHubPreviewPhase.UNREACHABLE -> DsStatusTone.WARNING
        else -> DsStatusTone.NEUTRAL
    })
    state.runtimeLabel?.let { label ->
        val exec = state.executor?.let { " · 执行器 $it" }.orEmpty()
        Text("实际运行环境：$label$exec", style = AntiGemDesign.typography.rowSubtitle)
    }
    state.cliPath?.let {
        Text("CLI 路径：$it", style = AntiGemDesign.typography.rowSubtitle)
    }
    state.componentVersion?.let {
        Text("已绑定 AGY CLI：$it", style = AntiGemDesign.typography.rowSubtitle)
    }
    state.lsVersion?.let {
        Text("原生语言服务：$it", style = AntiGemDesign.typography.rowSubtitle)
    }
    state.exitCode?.let { code ->
        Text("退出码：$code", style = AntiGemDesign.typography.rowSubtitle)
    }
    state.exitedAtMs?.let { time ->
        Text("退出时间：${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(time))}",
            style = AntiGemDesign.typography.rowSubtitle)
    }
    state.error?.takeIf { state.phase in setOf(LocalServerManager.AgyHubPreviewPhase.FAILED, LocalServerManager.AgyHubPreviewPhase.UNREACHABLE) }?.let {
        DsHintBanner(text = it, tone = DsStatusTone.WARNING)
    }
    if (available || state.selected) {
        DsActionGroup(actions = buildList {
            val startLabel = when {
                state.selected -> "重启 Rust Hub"
                else -> "启动 Rust Hub"
            }
            add(DsAction(startLabel, { action = "restart" },
                DsButtonKind.SECONDARY,
                enabled = !busy && state.phase != LocalServerManager.AgyHubPreviewPhase.STARTING))
            if (state.selected) add(DsAction("停止 Rust Hub", { action = "stop" }, DsButtonKind.DANGER, enabled = !busy))
        })
    }
    if (busy) DsLoadingRow(label = "等待原生服务确认…")
    error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
    action?.let { requested ->
        DsConfirmDialog(title = when {
            requested == "stop" -> "停止 Rust Hub"
            state.selected -> "重启 Rust Hub"
            else -> "启动 Rust Hub"
        }, message = if (!state.selected && requested != "stop") {
            "在 $currentRuntimeLabel 启动独立 AGY Hub，其他环境不受影响。"
        } else {
            "仅操作 $currentRuntimeLabel 的 Hub，现有账户和会话文件保留。"
        },
            confirmLabel = "继续", dismissLabel = "取消", destructive = requested == "stop",
            confirmEnabled = !busy, onDismiss = { action = null },
            onConfirm = {
                action = null
                if (ai.antigem.data.remote.AgyAccounts.replyRunningForRuntime(currentRuntime.id) ||
                    ai.antigem.data.remote.AgyAccounts.busyForRuntime(currentRuntime.id)) {
                    error = "AGY 仍有运行任务，请先停止任务。"
                } else {
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            if (requested == "stop") LocalServerManager.stopSelectedAgyHub(currentRuntime.id)
                            else LocalServerManager.restartSelectedAgyHub(context, currentRuntime)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (failure: Exception) {
                            error = failure.message?.take(200) ?: "Hub 操作未确认"
                        } finally { busy = false }
                    }
                }
            })
    }
}

@Composable
private fun RustHostControls() {
    val context = LocalContext.current
    val status by LocalServerManager.rustHostStatus.collectAsState()
    val connection = LocalServerManager.rustHostConnection()
    val scope = rememberCoroutineScope()
    var version by remember(connection.generation, status) { mutableStateOf<String?>(null) }
    var tested by remember(connection.generation, status) { mutableStateOf<Boolean?>(null) }
    var testing by remember(connection.generation, status) { mutableStateOf(false) }
    LaunchedEffect(connection.generation, status) {
        version = LocalServerManager.rustHostVersion(connection.generation)
    }
    val label = when (status) {
        is LocalServerStatus.Running -> R.string.rust_host_running
        is LocalServerStatus.Starting -> R.string.rust_host_starting
        is LocalServerStatus.Stopping -> R.string.rust_host_stopping
        is LocalServerStatus.Error -> R.string.rust_host_failed
        else -> R.string.rust_host_stopped
    }
    val running = status is LocalServerStatus.Running
    val busy = status is LocalServerStatus.Starting || status is LocalServerStatus.Stopping
    RuntimeFormCard {
        Text(stringResource(R.string.rust_host_title), style = AntiGemDesign.typography.rowTitle)
        DsStatusPill(label = stringResource(label),
            tone = status.toDsStatusTone(), lifecycleDot = true)
        (status as? LocalServerStatus.Error)?.let {
            DsHintBanner(text = it.message, tone = DsStatusTone.DANGER)
        }
        connection.baseUrl?.let { Text(it, style = AntiGemDesign.typography.rowSubtitle) }
        version?.let { Text("版本 $it", style = AntiGemDesign.typography.rowSubtitle) }
        tested?.let {
            DsHintBanner(text = if (it) "桥接可访问" else "桥接不可访问",
                tone = if (it) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
        }
        DsButton(text = stringResource(R.string.servers_settings_screen_test_bridge),
            kind = DsButtonKind.SECONDARY, enabled = running && !testing, loading = testing,
            onClick = {
                testing = true
                scope.launch {
                    val observed = LocalServerManager.rustHostVersion(connection.generation)
                    version = observed
                    tested = observed != null
                    testing = false
                }
            })
        DsActionGroup(actions = listOf(
            DsAction(stringResource(if (running) R.string.codex_settings_screen_restart else R.string.servers_settings_screen_start),
                onClick = { LocalServerManager.startRustHost(context, restart = running) }, enabled = !busy),
            DsAction(stringResource(R.string.chat_input_bar_stop),
                onClick = LocalServerManager::stopRustHost, enabled = !busy && (running || status is LocalServerStatus.Error))
        ))
    }
}

@Composable
private fun StatusLine(online: Boolean, label: String, address: String) {
    DsStatusPill(label = "$label: " + if (online) "已连接" else if (address == "地址无效") address else "未连接",
        tone = if (online) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL, lifecycleDot = true)
}

@Composable
private fun RemoteServerCard(cardBg: Color, subtle: Color, onShowLog: () -> Unit) {
    val context = LocalContext.current
    val status by LocalServerManager.status.collectAsState()
    val ssh by RemoteServerManager.sshState.collectAsState()
    val detail by RemoteServerManager.detail.collectAsState()
    val tunnels by RemoteServerManager.tunnels.collectAsState()

    val label = when (val s = status) {
        is LocalServerStatus.Running -> "桥接正在服务器上运行"
        is LocalServerStatus.Starting -> "启动中…"
        is LocalServerStatus.Stopping -> "停止中…"
        is LocalServerStatus.Stopped -> "桥接已停止"
        is LocalServerStatus.Error -> s.message
        is LocalServerStatus.Idle -> "未启动"
    }
    val tone = status.toDsStatusTone()

    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.padding(AntiGemDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
            Text(stringResource(R.string.servers_settings_screen_server_control), style = AntiGemDesign.typography.rowTitle)
            Row(verticalAlignment = Alignment.Top) {
                Column {
                    DsStatusPill(label = label, tone = tone, lifecycleDot = true)
                    if (detail.isNotBlank()) Text(detail, style = AntiGemDesign.typography.rowSubtitle, color = subtle)
                }
            }
            Text("SSH: " + ssh.message, style = AntiGemDesign.typography.rowSubtitle,
                color = if (ssh.connected) dsStatusContentColor(DsStatusTone.SUCCESS) else subtle)
            if (tunnels.isNotEmpty()) {
                Text(stringResource(R.string.servers_settings_screen_ssh_tunnels), style = AntiGemDesign.typography.rowSubtitle, color = subtle)
                tunnels.forEach { Text("• $it", style = AntiGemDesign.typography.codeInline, color = subtle) }
            }
            val running = status is LocalServerStatus.Running
            val busy = status is LocalServerStatus.Starting || status is LocalServerStatus.Stopping
            DsActionGroup(actions = listOf(
                DsAction(stringResource(R.string.servers_settings_screen_start),
                    onClick = { LocalServerManager.startServer(context, forceRestart = false) },
                    kind = if (running) DsButtonKind.SECONDARY else DsButtonKind.PRIMARY, enabled = !busy),
                DsAction(stringResource(R.string.codex_settings_screen_restart),
                    onClick = { LocalServerManager.restartServer(context) },
                    kind = if (running) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY, enabled = !busy),
                DsAction(stringResource(R.string.chat_input_bar_stop),
                    onClick = { LocalServerManager.stopServer() }, enabled = status !is LocalServerStatus.Stopping)
            ))
            DsButton(text = stringResource(R.string.servers_settings_screen_server_log), kind = DsButtonKind.TEXT, modifier = Modifier.fillMaxWidth(), minHeight = AntiGemDesign.sizes.touchTarget, onClick = onShowLog)
        }
    }
}

@Composable
private fun ServerLogDialog(context: Context, onDismiss: () -> Unit) {
    val log by RemoteServerManager.log.collectAsState()
    DsConfirmDialog(
        title = stringResource(R.string.servers_settings_screen_server_log),
        confirmLabel = stringResource(R.string.agent_sheet_ui_refresh),
        dismissLabel = stringResource(R.string.accounts_ui_close),
        onConfirm = { RemoteServerManager.refreshLog(context) },
        onDismiss = onDismiss
    ) {
        DsTextLogPanel(text = log.ifBlank { "（空：桥接还没有输出，或 SSH 未连接）" }, maxHeight = 340.dp)
    }
}
