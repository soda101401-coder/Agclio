package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalEnvironmentManager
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
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import android.content.Context
import android.content.Intent
import android.widget.Toast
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Shuffle
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.WarningAmber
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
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
    onSaveServerUrls: (String, String) -> Unit,
    onInstallTermux: () -> Unit = {},
    onManageChroot: (String) -> Unit = {}
) {
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    val authPrefs = remember(context) { AuthPreferences.getInstance(context) }

    val initSecurityToken = remember { authPrefs.getSecurityTokenSync() }
    var securityToken by remember { mutableStateOf(initSecurityToken) }

    var remote by remember { mutableStateOf(AuthPreferences.currentRemoteMode) }
    var tunnel by remember { mutableStateOf(AuthPreferences.currentRemoteMode && AuthPreferences.currentRemoteTunnel) }
    var phoneChroot by remember { mutableStateOf(authPrefs.isChrootModeSync()) }
    var showFactoryReset by remember { mutableStateOf(false) }
    val installerState by LocalEnvironmentManager.installerState.collectAsState()
    val canFactoryReset = !remote && !phoneChroot && remember(context, installerState) {
        LocalEnvironmentManager.isTermuxInstalled(context)
    }
    var showGuide by remember { mutableStateOf(false) }
    var hubText by remember { mutableStateOf(currentHubUrl.ifBlank { AuthPreferences.DEFAULT_HUB_URL }) }
    var bridgeText by remember { mutableStateOf(currentBridgeUrl.ifBlank { AuthPreferences.DEFAULT_BRIDGE_HTTP_URL }) }

    fun custom(value: String, default: String) = value.trim().takeIf { it != default.trim() }.orEmpty()
    var bridgeBinPath by remember { mutableStateOf(custom(authPrefs.getAgyBridgeBinaryPathSync(), authPrefs.getDefaultBridgeBinaryPath())) }
    var agyBinPath by remember { mutableStateOf(custom(authPrefs.getAgyBinaryPathSync(), authPrefs.getDefaultAgyBinaryPath())) }
    var claudeBinPath by remember { mutableStateOf(custom(authPrefs.getClaudeBinaryPathSync(), authPrefs.getDefaultClaudeBinaryPath())) }
    var openCodeBinPath by remember { mutableStateOf(custom(authPrefs.getOpenCodeBinaryPathSync(), authPrefs.getDefaultOpenCodeBinaryPath())) }
    var codexBinPath by remember { mutableStateOf(custom(authPrefs.getCodexBinaryPathSync(), authPrefs.getDefaultCodexBinaryPath())) }

    var chrootBridgeBin by remember { mutableStateOf(authPrefs.getChrootBridgeBinSync()) }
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
    var showAdvanced by remember { mutableStateOf(false) }

    val (initEdgeName, initEdgeValue) = remember { authPrefs.getEdgeHeaderSync() }
    var edgeName by remember { mutableStateOf(initEdgeName) }
    var edgeValue by remember { mutableStateOf(initEdgeValue) }
    fun edgeOrNull(): Pair<String, String>? =
        if (remote && !tunnel && edgeName.trim().isNotEmpty() && edgeValue.trim().isNotEmpty()) edgeName.trim() to edgeValue.trim() else null

    var hubTestStatus by remember { mutableStateOf<String?>(null) }
    var isTestingHub by remember { mutableStateOf(false) }
    var bridgeTestStatus by remember { mutableStateOf<String?>(null) }
    var isTestingBridge by remember { mutableStateOf(false) }
    var sshTestStatus by remember { mutableStateOf<String?>(null) }
    var isTestingSsh by remember { mutableStateOf(false) }
    var saveFeedback by remember { mutableStateOf<String?>(null) }
    var saveIsError by remember { mutableStateOf(false) }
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
        remote, tunnel, phoneChroot, hubText.trim(), bridgeText.trim(), bridgeBinPath.trim(), agyBinPath.trim(), claudeBinPath.trim(), openCodeBinPath.trim(), codexBinPath.trim(),
        chrootBridgeBin.trim(), chrootAgyBin.trim(), chrootClaudeBin.trim(), chrootOpenCodeBin.trim(), chrootCodexBin.trim(),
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
            put("bridgeBin", bridgeBinPath.trim()); put("agyBin", agyBinPath.trim()); put("claudeBin", claudeBinPath.trim())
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
            bridgeBinPath = custom(o.optString("bridgeBin", bridgeBinPath), authPrefs.getDefaultBridgeBinaryPath())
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
        if (!remote && chroot == phoneChroot) return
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

    androidx.activity.compose.BackHandler(enabled = hasUnsavedChanges) { showUnsavedDialog = true }

    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val text = runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            }.getOrNull().orEmpty()
            if (SshSessionFactory.looksLikePrivateKey(text)) {
                sshKey = text.trim()
                saveFeedback = null
            } else {
                Toast.makeText(context, context.getString(R.string.settings_invalid_key), Toast.LENGTH_LONG).show()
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
                remote = AuthPreferences.currentRemoteMode
                tunnel = AuthPreferences.currentRemoteMode && AuthPreferences.currentRemoteTunnel
                hubText = currentHubUrl
                bridgeText = currentBridgeUrl
                securityToken = initSecurityToken
                bridgeBinPath = custom(authPrefs.getAgyBridgeBinaryPathSync(), authPrefs.getDefaultBridgeBinaryPath())
                agyBinPath = custom(authPrefs.getAgyBinaryPathSync(), authPrefs.getDefaultAgyBinaryPath())
                claudeBinPath = custom(authPrefs.getClaudeBinaryPathSync(), authPrefs.getDefaultClaudeBinaryPath())
                openCodeBinPath = custom(authPrefs.getOpenCodeBinaryPathSync(), authPrefs.getDefaultOpenCodeBinaryPath())
                codexBinPath = custom(authPrefs.getCodexBinaryPathSync(), authPrefs.getDefaultCodexBinaryPath())
                sshKey = AuthPreferences.currentSshPrivateKey
                sshPassphrase = AuthPreferences.currentSshKeyPassphrase
                remoteBridgeBin = storedBridgeBin()
                remoteAgyBin = storedAgyBin()
                remoteClaudeBin = storedClaudeBin()
                remoteOpenCodeBin = storedOpenCodeBin()
                remoteCodexBin = storedCodexBin()
                remoteInstallDir = authPrefs.getRemoteInstallDirSync()
                listenBridge = initListenBridge; listenHub = initListenHub; listenBind = initListenBind
                edgeName = initEdgeName; edgeValue = initEdgeValue
                coroutineScope.launch {
                    sshHost = authPrefs.termuxSshHost.first().takeIf { AuthPreferences.currentRemoteMode } ?: ""
                    sshPort = (authPrefs.termuxSshPort.first().takeIf { AuthPreferences.currentRemoteMode } ?: 22).toString()
                    sshUser = authPrefs.termuxSshUser.first().takeIf { AuthPreferences.currentRemoteMode } ?: ""
                    sshPass = authPrefs.termuxSshPass.first().takeIf { AuthPreferences.currentRemoteMode } ?: ""
                }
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
        DsBottomSheet(onDismiss = { showProfileMenu = false }, skipPartiallyExpanded = true) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                Text(stringResource(R.string.servers_settings_screen_saved_profiles), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    stringResource(R.string.servers_settings_screen_tap_one_to_load_it_its_mode),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp, bottom = 12.dp)
                )
                if (list.isEmpty()) {
                    DsEmptyState(
                        icon = Icons.Outlined.Dns,
                        title = stringResource(R.string.servers_settings_screen_saved_profiles),
                        subtitle = stringResource(R.string.servers_settings_screen_nothing_saved_yet_fill_in_the_settings)
                    )
                } else {
                    Column(Modifier.verticalScroll(rememberScrollState()).heightIn(max = 460.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        list.forEach { o ->
                            val r = o.optBoolean("remote")
                            val where = AuthPreferences.hostOf(o.optString("bridge")).ifBlank { AuthPreferences.hostOf(o.optString("hub")) }
                                .let { h -> if (r && o.optString("sshUser").isNotBlank()) "${o.optString("sshUser")}@${o.optString("sshHost").ifBlank { h }}" else h }
                            DsGroupedCard(
                                containerColor = cardBg,
                                modifier = Modifier.clickable {
                                    remote = r
                                    applyProfile(r, o)
                                    loadedProfile = r to o.optString("name")
                                    showProfileMenu = false
                                    saveFeedback = "已加载配置「${o.optString("name")}」。点下方「保存」应用。"
                                    saveIsError = false
                                }
                            ) {
                                Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(if (r) Icons.Outlined.Dns else Icons.Outlined.Terminal, null, tint = if (r) QuotaGreen else AppColors.primary, modifier = Modifier.size(22.dp))
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text(o.optString("name"), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                            DsStatusPill(
                                                label = if (r && o.optBoolean("tunnel")) stringResource(R.string.servers_settings_screen_ssh_tunnel)
                                                else if (r) stringResource(R.string.servers_settings_badge_server)
                                                else stringResource(R.string.servers_settings_badge_local),
                                                tone = if (r) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
                                            )
                                        }
                                        if (where.isNotBlank()) Text(where, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                    }
                                    DsButton(
                                        text = stringResource(R.string.claude_settings_screen_update),
                                        enabled = r == remote,
                                        kind = DsButtonKind.TEXT,
                                        minHeight = 34.dp,
                                        onClick = { profileToUpdate = o }
                                    )
                                    DsButton(
                                        text = stringResource(R.string.browser_screen_delete),
                                        kind = DsButtonKind.TEXT,
                                        contentColor = MaterialTheme.colorScheme.error,
                                        minHeight = 34.dp,
                                        onClick = { profileToDelete = r to o.optString("name") }
                                    )
                                }
                            }
                        }
                    }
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
                modifier = Modifier.fillMaxWidth()
            )
            if (remote) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { profileWithSecrets = !profileWithSecrets }) {
                    DsCheckbox(checked = profileWithSecrets, onCheckedChange = { profileWithSecrets = it })
                    Column {
                        Text(stringResource(R.string.servers_settings_screen_include_ssh_password_and_key), fontSize = 13.sp)
                        Text(stringResource(R.string.servers_settings_screen_off_by_default_anyone_using_this_phone), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (profileWithSecrets) {
                    DsHintBanner(
                        text = "SSH 密码、私钥和代理密钥将随配置保存在本机应用数据中，请注意设备访问安全。",
                        icon = Icons.Outlined.WarningAmber,
                        tone = DsStatusTone.WARNING
                    )
                }
            }
            if (authPrefs.listProfiles(remote).any { it.optString("name") == profileName.trim() } && profileName.isNotBlank()) {
                DsHintBanner(
                    text = stringResource(R.string.servers_settings_screen_a_profile_with_this_name_will_be),
                    icon = Icons.Outlined.WarningAmber,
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

    if (showServerLog) ServerLogDialog(context) { showServerLog = false }

    val subtle = MaterialTheme.colorScheme.onSurfaceVariant

    Column(
        modifier = Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        SettingsSectionTitle(stringResource(R.string.settings_terminal_runtime))
        val runtimeModes = listOf(
            Triple("phone", stringResource(R.string.app_name), stringResource(R.string.agclio_ui_runtime_builtin)),
            Triple("chroot", "Ubuntu chroot", stringResource(R.string.agclio_ui_runtime_chroot)),
            Triple("server", stringResource(R.string.agclio_ui_runtime_server), stringResource(R.string.agclio_ui_runtime_server_detail)),
            Triple("tunnel", stringResource(R.string.agclio_ui_runtime_tunnel), stringResource(R.string.agclio_ui_runtime_tunnel_detail))
        )
        val runtime = when {
            !remote && phoneChroot -> "chroot"
            !remote -> "phone"
            tunnel -> "tunnel"
            else -> "server"
        }
        SettingsRadioGroup(
            runtimeModes,
            selected = runtimeModes.first { it.first == runtime },
            title = { it.second },
            description = { it.third },
            icon = { if (it.first in setOf("phone", "chroot")) Icons.Outlined.Terminal else Icons.Outlined.Dns }
        ) { (target) ->
            when (target) {
                "phone" -> selectPhone(false)
                "chroot" -> selectPhone(true)
                "server" -> selectMode(true, false)
                "tunnel" -> selectMode(true, true)
                else -> Unit
            }
        }
        DsSectionHeader(stringResource(R.string.agclio_ui_runtime_profiles))
        val profileCount = remember(profileTick) { authPrefs.listProfiles(true).size + authPrefs.listProfiles(false).size }
        DsSettingsGroup(2, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow(stringResource(R.string.agclio_ui_saved_profiles),
                    trailingText = profileCount.toString(), showChevron = true,
                    onClick = { profileTick++; showProfileMenu = true })
                1 -> DsSettingsRow(stringResource(R.string.servers_settings_screen_save_as_profile),
                    showChevron = true,
                    onClick = { profileName = loadedProfile?.takeIf { it.first == remote }?.second.orEmpty(); showSaveProfile = true })
            }
        }

        if (!remote) {
            if (phoneChroot) {
                ai.antigem.ui.settings.chroot.ChrootRuntimeCard(cardBg, cardBorder, onManage = onManageChroot, onInstalled = {
                    hubText = AuthPreferences.currentHubUrl
                    bridgeText = AuthPreferences.currentBridgeHttpUrl
                    savedSnapshot = snapshot()
                    if (!AuthPreferences.currentRemoteMode) showRestartDialog = true
                })
            } else {
                ai.antigem.ui.settings.chroot.TermuxRuntimeCard(cardBg, cardBorder, onInstall = onInstallTermux,
                    onInstalled = {
                        phoneChroot = false
                        hubText = AuthPreferences.currentHubUrl
                        bridgeText = AuthPreferences.currentBridgeHttpUrl
                        savedSnapshot = snapshot()
                    })
            }
        }
        FactoryResetDialogs(showFactoryReset) { showFactoryReset = false }

        // ----- The two addresses -----
        DsGroupedCard(containerColor = cardBg) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.servers_settings_screen_server_addresses), style = AntiGemDesign.typography.rowTitle)
                if (remote && tunnel) {
                    Text("SSH 隧道：填写 127.0.0.1 与服务端监听端口。", style = AntiGemDesign.typography.rowSubtitle, color = subtle)
                }

                DsTextField(
                    value = bridgeText,
                    onValueChange = { bridgeText = it; saveFeedback = null; bridgeTestStatus = null },
                    label = stringResource(R.string.servers_settings_screen_ide_bridge_address),
                    placeholder = if (remote && !tunnel) "https://bridge.example.com" else AuthPreferences.DEFAULT_BRIDGE_HTTP_URL,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                )
                DsTextField(
                    value = hubText,
                    onValueChange = { hubText = it; saveFeedback = null; hubTestStatus = null },
                    label = stringResource(R.string.servers_settings_screen_agy_hub_address),
                    placeholder = if (remote && !tunnel) "https://hub.example.com" else AuthPreferences.DEFAULT_HUB_URL,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                )

                if (remote && !tunnel) {
                    DsHairlineDivider()
                    Text(stringResource(R.string.servers_settings_screen_ports_on_the_server), fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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

                StatusLine(isServerOnline || hubTestStatus?.startsWith("✓") == true, "Hub", AuthPreferences.normalizeServerUrl(hubText, ai.antigem.data.preferences.AppBuildConfig.hubPort) ?: "地址无效")
                hubTestStatus?.let {
                    DsHintBanner(text = it, icon = if (it.startsWith("✓")) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline, tone = if (it.startsWith("✓")) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
                }
                StatusLine(isBridgeOnline || bridgeTestStatus?.startsWith("✓") == true, "Bridge", AuthPreferences.normalizeServerUrl(bridgeText, ai.antigem.data.preferences.AppBuildConfig.bridgePort) ?: "地址无效")
                bridgeTestStatus?.let {
                    DsHintBanner(text = it, icon = if (it.startsWith("✓")) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline, tone = if (it.startsWith("✓")) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
                }
                ai.antigem.ui.agents.BridgeVersionLine()

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DsButton(
                        text = stringResource(R.string.servers_settings_screen_test_hub),
                        kind = DsButtonKind.OUTLINE,
                        enabled = !isTestingHub,
                        loading = isTestingHub,
                        modifier = Modifier.weight(1f),
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = {
                            val url = AuthPreferences.normalizeServerUrl(hubText, ai.antigem.data.preferences.AppBuildConfig.hubPort)
                            if (url == null) { hubTestStatus = "✗ 地址无效"; return@DsButton }
                            isTestingHub = true
                            hubTestStatus = "正在连接 $url…"
                            coroutineScope.launch {
                                val (ok, msg) = probeHub(url, edgeOrNull())
                                isTestingHub = false
                                hubTestStatus = if (ok) "✓ Hub 可访问（$msg）" else "✗ Hub：$msg"
                            }
                        }
                    )
                    DsButton(
                        text = stringResource(R.string.servers_settings_screen_test_bridge),
                        kind = DsButtonKind.OUTLINE,
                        enabled = !isTestingBridge,
                        loading = isTestingBridge,
                        modifier = Modifier.weight(1f),
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = {
                            val url = AuthPreferences.normalizeServerUrl(bridgeText, ai.antigem.data.preferences.AppBuildConfig.bridgePort)
                            if (url == null) { bridgeTestStatus = "✗ 地址无效"; return@DsButton }
                            isTestingBridge = true
                            bridgeTestStatus = "正在连接 $url…"
                            coroutineScope.launch {
                                val (ok, msg) = probeBridge(url, securityToken, edgeOrNull())
                                isTestingBridge = false
                                bridgeTestStatus = if (ok) "✓ 桥接可访问（$msg）" else "✗ 桥接：$msg"
                            }
                        }
                    )
                }
            }
        }

        if (remote) {
            if (!tunnel) DsGroupedCard(containerColor = cardBg) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Security, null, tint = QuotaGreen, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.servers_settings_screen_proxy_access_header_second_layer), fontSize = 14.5.sp, fontWeight = FontWeight.Bold)
                            Text("可选：为发往反向代理的请求附加校验头，不校验请留空。", fontSize = 11.5.sp, color = subtle)
                        }
                    }
                    DsTextField(
                        value = edgeName,
                        onValueChange = { edgeName = it.trim(); saveFeedback = null },
                        label = stringResource(R.string.servers_settings_screen_header_name),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    DsTextField(
                        value = edgeValue,
                        onValueChange = { edgeValue = it.trim(); saveFeedback = null },
                        label = stringResource(R.string.servers_settings_screen_header_value_secret),
                        placeholder = stringResource(R.string.servers_settings_screen_empty_off),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DsButton(
                            text = stringResource(R.string.servers_settings_screen_generate),
                            kind = DsButtonKind.OUTLINE,
                            leadingIcon = Icons.Outlined.Shuffle,
                            modifier = Modifier.weight(1f),
                            minHeight = AntiGemDesign.sizes.touchTarget,
                            onClick = { edgeValue = AuthPreferences.generateEdgeHeaderValue(); saveFeedback = null }
                        )
                        DsButton(
                            text = stringResource(R.string.servers_settings_screen_copy_nginx_rule),
                            kind = DsButtonKind.OUTLINE,
                            enabled = edgeValue.isNotBlank(),
                            leadingIcon = Icons.Outlined.ContentCopy,
                            modifier = Modifier.weight(1f),
                            minHeight = AntiGemDesign.sizes.touchTarget,
                            onClick = {
                                val nginxVar = "http_" + edgeName.trim().lowercase().replace('-', '_')
                                val snippet = "map \$$nginxVar \$antigem_key_ok { default 0; \"${edgeValue.trim()}\" 1; }\n\n" +
                                    "# put this in every server { } block of the bridge and of the hub:\nif (\$antigem_key_ok = 0) { return 444; }"
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                cm?.setPrimaryClip(android.content.ClipData.newPlainText("nginx rule", snippet))
                                Toast.makeText(context, context.getString(R.string.settings_nginx_rule_copied), Toast.LENGTH_SHORT).show()
                            }
                        )
                    }
                }
            }

            // ----- SSH -----
            DsGroupedCard(containerColor = cardBg) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Terminal, null, tint = AppColors.primary, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.servers_settings_screen_ssh_access), fontSize = 14.5.sp, fontWeight = FontWeight.Bold)
                            Text(stringResource(R.string.servers_settings_screen_used_to_install_start_and_stop_the), fontSize = 11.5.sp, color = subtle)
                        }
                    }
                    DsHintBanner(
                        text = "SSH 凭据与私钥保存在本机应用私有存储中，用于远程拉起桥接、终端及端口转发。建议使用非 root 账户并优先使用私钥认证。",
                        icon = Icons.Outlined.WarningAmber,
                        tone = DsStatusTone.WARNING
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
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
                    DsPasswordField(
                        value = sshPass,
                        onValueChange = { sshPass = it; sshTestStatus = null; saveFeedback = null },
                        label = stringResource(R.string.servers_settings_screen_password_optional_when_a_key_is_set),
                        showDescription = "显示密码",
                        hideDescription = "隐藏密码",
                        modifier = Modifier.fillMaxWidth()
                    )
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
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DsButton(
                            text = stringResource(R.string.servers_settings_screen_choose_key_file),
                            kind = DsButtonKind.OUTLINE,
                            modifier = Modifier.weight(1f),
                            minHeight = AntiGemDesign.sizes.touchTarget,
                            onClick = { keyPicker.launch(arrayOf("*/*")) }
                        )
                        DsButton(
                            text = stringResource(R.string.servers_settings_screen_paste_key),
                            kind = DsButtonKind.OUTLINE,
                            modifier = Modifier.weight(1f),
                            minHeight = AntiGemDesign.sizes.touchTarget,
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                val text = cm?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                                if (SshSessionFactory.looksLikePrivateKey(text)) { sshKey = text.trim(); saveFeedback = null }
                                else Toast.makeText(context, context.getString(R.string.settings_no_private_key), Toast.LENGTH_SHORT).show()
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
                    sshTestStatus?.let {
                        DsHintBanner(text = it, icon = if (it.startsWith("✓")) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline, tone = if (it.startsWith("✓")) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DsButton(
                            text = stringResource(R.string.servers_settings_screen_test_ssh),
                            kind = DsButtonKind.OUTLINE,
                            enabled = !isTestingSsh,
                            loading = isTestingSsh,
                            modifier = Modifier.weight(1f),
                            minHeight = AntiGemDesign.sizes.touchTarget,
                            onClick = {
                                val host = sshHost.trim()
                                if (host.isBlank() || sshUser.isBlank()) { sshTestStatus = "✗ 请先填写主机和用户名"; return@DsButton }
                                isTestingSsh = true
                                sshTestStatus = "正在连接 $host…"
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
                                        { "✓ SSH 可用：" + it.replace('\n', ' ') },
                                        { "✗ ${it.message}" }
                                    )
                                }
                            }
                        )
                        DsButton(
                            text = stringResource(R.string.servers_settings_screen_forget_host_key),
                            kind = DsButtonKind.OUTLINE,
                            modifier = Modifier.weight(1f),
                            minHeight = AntiGemDesign.sizes.touchTarget,
                            onClick = {
                                SshSessionFactory.forgetHostKey(sshHost.trim(), sshPort.toIntOrNull() ?: 22)
                                Toast.makeText(context, context.getString(R.string.settings_host_key_forgotten), Toast.LENGTH_LONG).show()
                            }
                        )
                    }
                    Hint(stringResource(R.string.servers_settings_screen_the_server_s_ssh_key_is_pinned))

                    DsHairlineDivider()
                    DsDisclosureHeader(
                        title = stringResource(R.string.servers_settings_screen_advanced_server_paths_and_ports),
                        expanded = showAdvanced,
                        onToggle = { showAdvanced = !showAdvanced },
                        compact = true
                    )
                    DsExpandableContent(expanded = showAdvanced) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                            Hint("服务器上的路径（~ 表示 SSH 用户主目录）。请自行上传对应架构的 agy_ide_bridge 并赋予可执行权限。")
                            DsTextField(remoteBridgeBin, { remoteBridgeBin = it; saveFeedback = null }, label = stringResource(R.string.servers_settings_screen_bridge_binary_on_the_server), placeholder = RemoteServerManager.defaultBridgeBin(remoteInstallDir), modifier = Modifier.fillMaxWidth())
                            DsTextField(remoteAgyBin, { remoteAgyBin = it; saveFeedback = null }, label = stringResource(R.string.servers_settings_screen_agy_binary_on_the_server), placeholder = RemoteServerManager.DEFAULT_AGY_BIN, modifier = Modifier.fillMaxWidth())
                            DsTextField(remoteClaudeBin, { remoteClaudeBin = it; saveFeedback = null }, label = stringResource(R.string.servers_settings_screen_claude_binary_on_the_server), placeholder = RemoteServerManager.DEFAULT_CLAUDE_BIN, modifier = Modifier.fillMaxWidth())
                            DsTextField(remoteOpenCodeBin, { remoteOpenCodeBin = it; saveFeedback = null }, label = stringResource(R.string.servers_settings_screen_opencode_binary_on_the_server), placeholder = RemoteServerManager.DEFAULT_OPENCODE_BIN, modifier = Modifier.fillMaxWidth())
                            DsTextField(remoteCodexBin, { remoteCodexBin = it; saveFeedback = null }, label = stringResource(R.string.servers_settings_screen_codex_binary_on_the_server), placeholder = RemoteServerManager.DEFAULT_CODEX_BIN, modifier = Modifier.fillMaxWidth())
                            DsTextField(
                                value = remoteInstallDir,
                                onValueChange = {
                                    if (remoteBridgeBin == RemoteServerManager.defaultBridgeBin(remoteInstallDir)) remoteBridgeBin = RemoteServerManager.defaultBridgeBin(it)
                                    remoteInstallDir = it; saveFeedback = null
                                },
                                label = stringResource(R.string.servers_settings_screen_bridge_folder_in_the_server_home),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }

            val reservedPorts = buildSet {
                if (tunnel) {
                    AuthPreferences.normalizeServerUrl(bridgeText, ai.antigem.data.preferences.AppBuildConfig.bridgePort)?.let { runCatching { java.net.URI(it).port }.getOrNull() }?.takeIf { it > 0 }?.let(::add)
                    AuthPreferences.normalizeServerUrl(hubText, ai.antigem.data.preferences.AppBuildConfig.hubPort)?.let { runCatching { java.net.URI(it).port }.getOrNull() }?.takeIf { it > 0 }?.let(::add)
                }
                add(ai.antigem.ui.browser.BrowserExtensionManager.instance.hostPort())
                add(ai.antigem.data.remote.AndroidLocalBridgeServer.instance.boundPort)
            }
            PortForwardsCard(cardBg, subtle, reservedPorts)

            if (AuthPreferences.currentRemoteMode) RemoteServerCard(cardBg, subtle, onShowLog = {
                RemoteServerManager.refreshLog(context)
                showServerLog = true
            })
        } else if (phoneChroot) {
            DsGroupedCard(containerColor = cardBg) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Terminal, null, tint = AppColors.primary, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Ubuntu chroot 中的智能体路径", fontSize = 14.5.sp, fontWeight = FontWeight.Bold)
                            Text("仅供高级使用：留空则使用默认值", fontSize = 11.5.sp, color = subtle)
                        }
                    }
                    DsTextField(chrootBridgeBin, { chrootBridgeBin = it; saveFeedback = null }, label = "IDE 桥接", placeholder = ai.antigem.data.local.chroot.ChrootManager.BRIDGE_IN_CHROOT, modifier = Modifier.fillMaxWidth())
                    DsTextField(chrootAgyBin, { chrootAgyBin = it; saveFeedback = null }, label = "AGY Hub（agy）", placeholder = RemoteServerManager.DEFAULT_AGY_BIN, modifier = Modifier.fillMaxWidth())
                    DsTextField(chrootClaudeBin, { chrootClaudeBin = it; saveFeedback = null }, label = "Claude Code", placeholder = RemoteServerManager.DEFAULT_CLAUDE_BIN, modifier = Modifier.fillMaxWidth())
                    DsTextField(chrootOpenCodeBin, { chrootOpenCodeBin = it; saveFeedback = null }, label = "OpenCode", placeholder = RemoteServerManager.DEFAULT_OPENCODE_BIN, modifier = Modifier.fillMaxWidth())
                    DsTextField(chrootCodexBin, { chrootCodexBin = it; saveFeedback = null }, label = "Codex", placeholder = RemoteServerManager.DEFAULT_CODEX_BIN, modifier = Modifier.fillMaxWidth())
                    DsButton(
                        text = "重置为默认值",
                        kind = DsButtonKind.OUTLINE,
                        leadingIcon = Icons.Outlined.RestartAlt,
                        modifier = Modifier.fillMaxWidth(),
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = {
                            chrootBridgeBin = ""; chrootAgyBin = ""; chrootClaudeBin = ""; chrootOpenCodeBin = ""; chrootCodexBin = ""
                            saveFeedback = "智能体路径已重置为默认值（点击保存以应用）。"
                            saveIsError = false
                        }
                    )
                }
            }
        } else {
            DsGroupedCard(containerColor = cardBg) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Terminal, null, tint = AppColors.primary, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Agclio 中的智能体路径", fontSize = 14.5.sp, fontWeight = FontWeight.Bold)
                            Text("仅供高级使用：留空则使用默认值", fontSize = 11.5.sp, color = subtle)
                        }
                    }
                    DsTextField(bridgeBinPath, { bridgeBinPath = it; saveFeedback = null }, label = stringResource(R.string.servers_settings_screen_ide_bridge_binary_path), placeholder = authPrefs.getDefaultBridgeBinaryPath(), modifier = Modifier.fillMaxWidth())
                    DsTextField(agyBinPath, { agyBinPath = it; saveFeedback = null }, label = stringResource(R.string.servers_settings_screen_agy_hub_binary_path), placeholder = authPrefs.getDefaultAgyBinaryPath(), modifier = Modifier.fillMaxWidth())
                    DsTextField(claudeBinPath, { claudeBinPath = it; saveFeedback = null }, label = stringResource(R.string.servers_settings_screen_claude_code_binary_path), placeholder = authPrefs.getDefaultClaudeBinaryPath(), modifier = Modifier.fillMaxWidth())
                    DsTextField(openCodeBinPath, { openCodeBinPath = it; saveFeedback = null }, label = stringResource(R.string.servers_settings_screen_opencode_binary_path), placeholder = authPrefs.getDefaultOpenCodeBinaryPath(), modifier = Modifier.fillMaxWidth())
                    DsTextField(codexBinPath, { codexBinPath = it; saveFeedback = null }, label = stringResource(R.string.servers_settings_screen_codex_binary_path), placeholder = authPrefs.getDefaultCodexBinaryPath(), modifier = Modifier.fillMaxWidth())
                    DsButton(
                        text = stringResource(R.string.servers_settings_screen_reset_all_to_defaults),
                        kind = DsButtonKind.OUTLINE,
                        leadingIcon = Icons.Outlined.RestartAlt,
                        modifier = Modifier.fillMaxWidth(),
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = {
                            hubText = AuthPreferences.defaultLocalHubUrl(phoneChroot)
                            bridgeText = AuthPreferences.defaultLocalBridgeUrl(phoneChroot)
                            bridgeBinPath = ""; agyBinPath = ""; claudeBinPath = ""; openCodeBinPath = ""; codexBinPath = ""
                            saveFeedback = "设置已重置为默认值（点击保存以应用）。"
                            saveIsError = false
                        }
                    )
                }
            }
        }

        // ----- Security token -----
        DsGroupedCard(containerColor = cardBg) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Security, null, tint = AppColors.primary, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.servers_settings_screen_security_token_header_obfuscation), fontSize = 14.5.sp, fontWeight = FontWeight.Bold)
                        Text(
                            if (remote && tunnel) stringResource(R.string.servers_settings_screen_the_secret_that_protects_the_bridge_the)
                            else if (remote) stringResource(R.string.servers_settings_screen_the_secret_that_protects_the_bridge_the_2)
                            else stringResource(R.string.servers_settings_screen_12_char_token_framing_localhost_requests_to),
                            fontSize = 11.5.sp, color = subtle
                        )
                    }
                }
                DsTextField(
                    value = securityToken,
                    onValueChange = {
                        securityToken = it.take(AuthPreferences.TOKEN_LENGTH).filter { c -> c.isLetterOrDigit() }
                        saveFeedback = null
                    },
                    label = stringResource(R.string.servers_settings_screen_12_character_secret_token),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    trailingIcon = {
                        Text(
                            "${securityToken.length}/12", fontSize = 11.sp,
                            color = if (securityToken.length == AuthPreferences.TOKEN_LENGTH) QuotaGreen else subtle,
                            modifier = Modifier.padding(end = 12.dp)
                        )
                    }
                )
                val framedHeader = AuthPreferences.buildFramedHeader(securityToken)
                Text(stringResource(R.string.servers_settings_screen_http_framed_header, framedHeader), fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = subtle)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DsButton(
                        text = stringResource(R.string.servers_settings_screen_randomize),
                        kind = DsButtonKind.OUTLINE,
                        leadingIcon = Icons.Outlined.Shuffle,
                        modifier = Modifier.weight(1f),
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = { securityToken = AuthPreferences.generateRandomToken(); saveFeedback = null }
                    )
                    DsButton(
                        text = stringResource(R.string.servers_settings_screen_copy_header),
                        kind = DsButtonKind.OUTLINE,
                        leadingIcon = Icons.Outlined.ContentCopy,
                        modifier = Modifier.weight(1f),
                        minHeight = AntiGemDesign.sizes.touchTarget,
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Framed Security Header", framedHeader))
                            Toast.makeText(context, context.getString(R.string.settings_copied_header, framedHeader), Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            }
        }

        saveFeedback?.let {
            DsHintBanner(
                text = it,
                icon = if (saveIsError) Icons.Outlined.ErrorOutline else Icons.Outlined.CheckCircle,
                tone = if (saveIsError) DsStatusTone.DANGER else DsStatusTone.SUCCESS
            )
        }

        DsButton(
            text = stringResource(R.string.servers_settings_screen_save_server_security_settings),
            leadingIcon = Icons.Default.Save,
            modifier = Modifier.fillMaxWidth(),
            minHeight = 48.dp,
            onClick = {
                val hub = AuthPreferences.normalizeServerUrl(hubText, ai.antigem.data.preferences.AppBuildConfig.hubPort)
                val bridge = AuthPreferences.normalizeServerUrl(bridgeText, ai.antigem.data.preferences.AppBuildConfig.bridgePort)
                val problem = when {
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
                onSaveServerUrls(hub, bridge)
                val tokenToSave = if (securityToken.length == AuthPreferences.TOKEN_LENGTH) securityToken else AuthPreferences.generateRandomToken()
                securityToken = tokenToSave
                coroutineScope.launch {
                    authPrefs.saveSecurityToken(tokenToSave)
                    val wasChroot = authPrefs.isChrootModeSync()
                    authPrefs.saveRemoteModeSync(remote)
                    authPrefs.saveRemoteTunnelSync(remote && tunnel)
                    if (!remote) {
                        if (phoneChroot) ai.antigem.data.local.chroot.ChrootManager.activeInstall(context)?.let {
                            ai.antigem.data.local.chroot.ChrootManager.activate(context, it)
                        } else ai.antigem.data.local.chroot.ChrootManager.useTermux(context)
                    }
                    if (wasChroot && (remote || !phoneChroot)) ai.antigem.data.local.chroot.ChrootManager.stopBridge(context)
                    if (remote) {
                        authPrefs.saveSshSettings(sshHost.trim(), sshPort.toIntOrNull() ?: 22, sshUser.trim(), sshPass)
                        authPrefs.saveSshKeySync(sshKey, sshPassphrase)
                        authPrefs.saveRemoteBinariesSync(remoteBridgeBin, remoteAgyBin, remoteClaudeBin, remoteOpenCodeBin, remoteCodexBin)
                        authPrefs.saveRemoteInstallDirSync(remoteInstallDir)
                        authPrefs.saveRemoteListenSync(listenBridge, listenHub, listenBind)
                        authPrefs.saveEdgeHeaderSync(edgeName, edgeValue)
                    } else {
                        authPrefs.saveAgyBridgeBinaryPath(bridgeBinPath.trim().ifBlank { authPrefs.getDefaultBridgeBinaryPath() })
                        authPrefs.saveAgyBinaryPath(agyBinPath.trim().ifBlank { authPrefs.getDefaultAgyBinaryPath() })
                        authPrefs.saveClaudeBinaryPath(claudeBinPath.trim().ifBlank { authPrefs.getDefaultClaudeBinaryPath() })
                        authPrefs.saveOpenCodeBinaryPath(openCodeBinPath.trim().ifBlank { authPrefs.getDefaultOpenCodeBinaryPath() })
                        authPrefs.saveCodexBinaryPath(codexBinPath.trim().ifBlank { authPrefs.getDefaultCodexBinaryPath() })
                        authPrefs.saveChrootBinariesSync(chrootBridgeBin, chrootAgyBin, chrootClaudeBin, chrootOpenCodeBin, chrootCodexBin)
                    }
                }
                savedSnapshot = snapshot()
                saveFeedback = "✓ 服务器、连接和安全设置已保存！"
                saveIsError = false
                showRestartDialog = true
            }
        )

        DsSectionHeader(stringResource(R.string.agclio_ui_other_settings))
        DsSettingsGroup(if (canFactoryReset) 2 else 1, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow(stringResource(R.string.agclio_ui_runtime_guide),
                    showChevron = true, onClick = { showGuide = true })
                1 -> DsSettingsRow(stringResource(R.string.agclio_ui_factory_reset),
                    destructive = true, showChevron = true, onClick = { showFactoryReset = true })
            }
        }
    }

    if (showGuide) {
        FeatureGuideDialog(title = "运行环境与远程服务器指南", onDismiss = { showGuide = false }) {
            DsGroupedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("四种运行模式", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Hint("• Agclio 内置环境：无需 root，在应用自带的 Termux 兼容环境中运行桥接与智能体。")
                    Hint("• Ubuntu chroot：需 root（Magisk / KernelSU / APatch），运行完整 glibc Ubuntu 环境。")
                    Hint("• 远程服务器：通过 https:// 反向代理或开放端口直接连接远程 VPS 上的桥接与 Hub。")
                    Hint("• SSH 隧道：服务端仅监听 127.0.0.1，由本机通过 SSH 端口转发加密访问，无需暴露公网端口。")
                }
            }
            DsGroupedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("反向代理与端口转发", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Hint("• 若使用 nginx 反向代理，请开启 underscores_in_headers on; 以免带下划线的安全认证头被丢弃导致 401。")
                    Hint("• 代理访问头（第二层校验）仅在 https:// 反向代理场景生效，可点击「复制 nginx 规则」快速配置。")
                    Hint("• SSH 端口转发将远程服务器 127.0.0.1 / 0.0.0.0 端口映射到本机 127.0.0.1（1024-65535），修改后即时生效。")
                }
            }
        }
    }
}

@Composable
private fun PortForwardsCard(cardBg: Color, subtle: Color, reservedPorts: Set<Int>) {
    val context = LocalContext.current
    val prefs = remember(context) { AuthPreferences.getInstance(context) }
    var list by remember { mutableStateOf(prefs.getPortForwardsSync()) }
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

    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Dns, null, tint = AppColors.primary, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.servers_settings_screen_port_forwards_server_this_phone), fontSize = 14.5.sp, fontWeight = FontWeight.Bold)
                    Text("通过 SSH 将远程服务端口转发到本机 127.0.0.1，修改立即生效。", fontSize = 11.5.sp, color = subtle)
                }
            }

            list.forEachIndexed { index, f ->
                val active = live && tunnels.any { it.startsWith("phone 127.0.0.1:${f.localPort} ") }
                val failed = live && tunnels.any { it.contains("phone port ${f.localPort} not forwarded") }
                val dot = when {
                    !f.enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
                    active -> QuotaGreen
                    failed -> AppColors.danger
                    else -> AppColors.warning
                }
                val state = when {
                    !f.enabled -> "已关闭"
                    active -> "已启用"
                    failed -> "手机端口打开失败"
                    !live -> "保存服务器模式后启动"
                    !ssh.connected -> "等待 SSH 连接"
                    else -> "正在打开…"
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(Modifier.size(8.dp), shape = CircleShape, color = dot) {}
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(f.name.ifBlank { stringResource(R.string.servers_settings_port_label, f.serverPort) }, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Text(stringResource(R.string.servers_settings_screen_server_http_127_0_0_1, f.serverPort.toString(), f.localPort.toString(), state), fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = subtle)
                    }
                    DsIconButton(
                        icon = Icons.Outlined.ContentCopy,
                        label = stringResource(R.string.servers_settings_screen_copy_address),
                        iconSize = 17.dp,
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                            cm?.setPrimaryClip(android.content.ClipData.newPlainText("Forwarded address", "http://127.0.0.1:${f.localPort}"))
                            Toast.makeText(context, context.getString(R.string.settings_copied_forwarding_address, f.localPort), Toast.LENGTH_SHORT).show()
                        }
                    )
                    DsSwitch(
                        checked = f.enabled,
                        onCheckedChange = { on -> persist(list.toMutableList().also { it[index] = f.copy(enabled = on) }) }
                    )
                    DsIconButton(
                        icon = Icons.Outlined.DeleteOutline,
                        label = stringResource(R.string.browser_screen_remove),
                        tint = MaterialTheme.colorScheme.error,
                        iconSize = 19.dp,
                        onClick = { persist(list.filterIndexed { i, _ -> i != index }) }
                    )
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DsTextField(
                    value = serverPort,
                    onValueChange = { serverPort = it.filter(Char::isDigit).take(5); error = null },
                    label = stringResource(R.string.servers_settings_screen_server_port),
                    placeholder = "5173",
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
                DsTextField(
                    value = localPort,
                    onValueChange = { localPort = it.filter(Char::isDigit).take(5); error = null },
                    label = stringResource(R.string.servers_settings_screen_phone_port),
                    placeholder = serverPort.ifBlank { stringResource(R.string.servers_settings_port_same) },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DsTextField(
                    value = name,
                    onValueChange = { name = it.take(40); error = null },
                    label = stringResource(R.string.servers_settings_screen_name_optional),
                    placeholder = stringResource(R.string.servers_settings_screen_vite_dev_server),
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
                DsButton(
                    text = stringResource(R.string.browser_screen_add),
                    minHeight = 48.dp,
                    onClick = {
                        val sp = serverPort.toIntOrNull()
                        val lp = localPort.toIntOrNull() ?: sp
                        error = when {
                            sp == null || sp !in 1..65535 -> "请输入服务器端口（1-65535）。"
                            lp == null || lp !in 1024..65535 -> "手机端口需在 1024-65535 之间（更低的端口需要 root）。"
                            lp in reservedPorts -> "手机端口 $lp 已被应用占用（桥接、hub 或工具）。请换一个手机端口。"
                            list.any { it.localPort == lp } -> "手机端口 $lp 已在列表中。"
                            else -> null
                        }
                        if (error == null && sp != null && lp != null) {
                            persist(list + AuthPreferences.PortForward(sp, lp, name.trim(), true))
                            serverPort = ""; localPort = ""; name = ""
                        }
                    }
                )
            }
            error?.let { DsHintBanner(text = it, icon = Icons.Outlined.ErrorOutline, tone = DsStatusTone.DANGER) }
        }
    }
}

@Composable
private fun StatusLine(online: Boolean, label: String, address: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(Modifier.size(8.dp), shape = CircleShape, color = if (online) QuotaGreen else AppColors.danger) {}
        Spacer(Modifier.width(6.dp))
        Text("$label: " + if (online) "已连接" else if (address == "地址无效") address else "未连接", style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun RemoteServerCard(cardBg: Color, subtle: Color, onShowLog: () -> Unit) {
    val context = LocalContext.current
    val status by LocalServerManager.status.collectAsState()
    val ssh by RemoteServerManager.sshState.collectAsState()
    val detail by RemoteServerManager.detail.collectAsState()
    val tunnels by RemoteServerManager.tunnels.collectAsState()

    val (label, color) = when (val s = status) {
        is LocalServerStatus.Running -> "桥接正在服务器上运行" to QuotaGreen
        is LocalServerStatus.Starting -> "启动中…" to AppColors.warning
        is LocalServerStatus.Stopping -> "停止中…" to AppColors.warning
        is LocalServerStatus.Stopped -> "桥接已停止" to AppColors.textSecondary
        is LocalServerStatus.Error -> s.message to AppColors.danger
        is LocalServerStatus.Idle -> "未启动" to AppColors.textSecondary
    }

    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.servers_settings_screen_server_control), fontSize = 14.5.sp, fontWeight = FontWeight.Bold)
            Row(verticalAlignment = Alignment.Top) {
                Surface(Modifier.padding(top = 4.dp).size(8.dp), shape = CircleShape, color = color) {}
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(label, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = color)
                    if (detail.isNotBlank()) Text(detail, fontSize = 11.5.sp, color = subtle)
                }
            }
            Text("SSH: " + ssh.message, fontSize = 11.5.sp, color = if (ssh.connected) QuotaGreen else subtle)
            if (tunnels.isNotEmpty()) {
                Text(stringResource(R.string.servers_settings_screen_ssh_tunnels), fontSize = 11.sp, color = subtle)
                tunnels.forEach { Text("• $it", fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, color = subtle) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DsButton(text = stringResource(R.string.servers_settings_screen_start), kind = DsButtonKind.OUTLINE, modifier = Modifier.weight(1f), minHeight = AntiGemDesign.sizes.touchTarget, onClick = { LocalServerManager.startServer(context, forceRestart = false) })
                DsButton(text = stringResource(R.string.codex_settings_screen_restart), kind = DsButtonKind.OUTLINE, modifier = Modifier.weight(1f), minHeight = AntiGemDesign.sizes.touchTarget, onClick = { LocalServerManager.restartServer(context) })
                DsButton(text = stringResource(R.string.chat_input_bar_stop), kind = DsButtonKind.OUTLINE, modifier = Modifier.weight(1f), minHeight = AntiGemDesign.sizes.touchTarget, onClick = { LocalServerManager.stopServer() })
            }
            DsButton(text = stringResource(R.string.servers_settings_screen_server_log), kind = DsButtonKind.SECONDARY, modifier = Modifier.fillMaxWidth(), minHeight = AntiGemDesign.sizes.touchTarget, onClick = onShowLog)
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
        Column(Modifier.height(340.dp).verticalScroll(rememberScrollState(), reverseScrolling = true)) {
            Text(
                log.ifBlank { "（空：桥接还没有输出，或 SSH 未连接）" },
                fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, lineHeight = 14.sp
            )
        }
    }
}
