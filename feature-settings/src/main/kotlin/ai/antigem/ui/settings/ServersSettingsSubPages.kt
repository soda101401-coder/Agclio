package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyBridgeService
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.data.ssh.SshSessionFactory
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import ai.antigem.ui.designsystem.DsSegmentedContent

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
            code in 200..499 -> true to "HTTP $code"
            else -> false to "返回 HTTP $code"
        }
    } catch (e: Exception) {
        false to describeNetworkError(e)
    }
}

private val probeBridgeClient: OkHttpClient by lazy {
    AgyBridgeService.instance.client.newBuilder()
        .apply {
            interceptors().clear()
            networkInterceptors().clear()
        }
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()
}

private suspend fun probeBridge(base: String, token: String, edge: Pair<String, String>? = null): Pair<Boolean, String> = withContext(Dispatchers.IO) {
    val client = probeBridgeClient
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

internal enum class RuntimePage(val title: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    CONNECTION("服务连接", DsRoundedIcons.Runtime),
    HOST_TASKS("后台任务与服务", DsRoundedIcons.Server),
    PATHS("智能体路径", DsRoundedIcons.Terminal),
    SSH("SSH 配置", DsRoundedIcons.Lock),
    PROXY("代理访问头", DsRoundedIcons.Security),
    FORWARDS("Port forwarding", DsRoundedIcons.Ethernet),
    LINUX("Linux", DsRoundedIcons.Runtime)
}

@Composable
internal fun RuntimeFormCard(content: @Composable () -> Unit) {
    SettingsGroupCard {
        Column(
            Modifier.padding(SettingsDesign.PageGutter),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) { content() }
    }
}

@Composable
private fun RuntimePathField(title: String, value: String, default: String, onChange: (String) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    DsSettingsRow(
        title = title,
        icon = DsRoundedIcons.Terminal,
        trailingText = if (value.isBlank() || value == default) "默认" else "自定义",
        showChevron = true,
        onClick = { draft = value; editing = true }
    )
    if (editing) DsConfirmDialog(
        title = title,
        confirmLabel = "确定",
        dismissLabel = "取消",
        onConfirm = { onChange(draft.trim()); editing = false },
        onDismiss = { editing = false }
    ) {
        DsTextField(
            value = draft,
            onValueChange = { draft = it },
            label = "二进制文件路径",
            placeholder = default,
            modifier = Modifier.fillMaxWidth(),
            supportingText = "留空使用默认路径"
        )
    }
}

@Composable
private fun StatusLine(online: Boolean, label: String, valid: Boolean, applied: Boolean) {
    val status = when {
        !valid -> R.string.servers_settings_screen_address_invalid
        !applied -> R.string.servers_settings_screen_address_not_applied
        online -> R.string.servers_settings_screen_connection_online
        else -> R.string.workspace_runtime_not_connected
    }
    DsStatusPill(
        label = stringResource(R.string.servers_settings_screen_connection_status, label, stringResource(status)),
        tone = if (valid && applied && online) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL,
        lifecycleDot = true
    )
}

@Composable
internal fun ServersRemoteConnectionPage(
    coroutineScope: CoroutineScope,
    remote: Boolean,
    tunnel: Boolean,
    cardBg: Color,
    subtle: Color,
    bridgePort: Int,
    hubPort: Int,
    bridgeAddress: String?,
    hubAddress: String?,
    bridgeAddressApplied: Boolean,
    hubAddressApplied: Boolean,
    liveBridge: Boolean,
    liveHub: Boolean,
    bridgeText: String,
    onBridgeTextChange: (String) -> Unit,
    hubText: String,
    onHubTextChange: (String) -> Unit,
    securityToken: String,
    edgeOrNull: () -> Pair<String, String>?,
    currentRemote: () -> Boolean,
    currentTunnel: () -> Boolean,
    currentBridgeText: () -> String,
    currentHubText: () -> String,
    currentSecurityToken: () -> String,
    bridgeTestStatus: Pair<Boolean?, String>?,
    onBridgeTestStatusChange: (Pair<Boolean?, String>?) -> Unit,
    isTestingBridge: Boolean,
    onIsTestingBridgeChange: (Boolean) -> Unit,
    hubTestStatus: Pair<Boolean?, String>?,
    onHubTestStatusChange: (Pair<Boolean?, String>?) -> Unit,
    isTestingHub: Boolean,
    onIsTestingHubChange: (Boolean) -> Unit,
    listenBridge: String,
    onListenBridgeChange: (String) -> Unit,
    listenHub: String,
    onListenHubChange: (String) -> Unit,
    listenBind: String,
    onListenBindChange: (String) -> Unit,
    onClearSaveFeedback: () -> Unit,
    onShowServerLog: () -> Unit
) {
    val context = LocalContext.current
    if (tunnel) Hint(stringResource(R.string.servers_settings_screen_ssh_tunnel_address_hint))
    RuntimeFormCard {
        Text("IDE Bridge", style = AgclioDesign.typography.rowTitle)
        StatusLine(liveBridge, "Bridge", bridgeAddress != null, bridgeAddressApplied)
        bridgeTestStatus?.let {
            if (it.first == null) DsLoadingRow(label = it.second)
            else DsHintBanner(text = it.second, tone = if (it.first == true) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
        }
        ai.antigem.ui.agents.BridgeVersionLine()

        DsTextField(
            value = bridgeText,
            onValueChange = { onBridgeTextChange(it); onClearSaveFeedback(); onBridgeTestStatusChange(null) },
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
            minHeight = AgclioDesign.sizes.touchTarget,
            onClick = {
                val url = bridgeAddress
                if (url == null) {
                    onBridgeTestStatusChange(false to context.getString(R.string.servers_settings_screen_address_invalid))
                    return@DsButton
                }
                if (isTestingBridge) return@DsButton
                val testedToken = securityToken
                val testedEdge = edgeOrNull()
                val testedTunnel = tunnel
                onIsTestingBridgeChange(true)
                onBridgeTestStatusChange(null to context.getString(R.string.servers_settings_screen_probe_testing))
                coroutineScope.launch {
                    try {
                        val (ok, msg) = probeBridge(url, testedToken, testedEdge)
                        if (currentRemote() && currentTunnel() == testedTunnel &&
                            url == AuthPreferences.normalizeServerUrl(currentBridgeText(), bridgePort) &&
                            testedToken == currentSecurityToken() && testedEdge == edgeOrNull()
                        ) {
                            onBridgeTestStatusChange(ok to context.getString(
                                if (ok) R.string.servers_settings_screen_bridge_probe_responded
                                else R.string.servers_settings_screen_probe_failed, msg))
                        } else onBridgeTestStatusChange(null)
                    } finally {
                        onIsTestingBridgeChange(false)
                    }
                }
            }
        )
    }
    RuntimeFormCard {
        Text("AGY Hub", style = AgclioDesign.typography.rowTitle)
        StatusLine(liveHub, "Hub", hubAddress != null, hubAddressApplied)
        AgyRemoteControlStatus(online = liveHub)
        hubTestStatus?.let {
            if (it.first == null) DsLoadingRow(label = it.second)
            else DsHintBanner(text = it.second, tone = if (it.first == true) DsStatusTone.NEUTRAL else DsStatusTone.DANGER)
        }
        DsTextField(
            value = hubText,
            onValueChange = { onHubTextChange(it); onClearSaveFeedback(); onHubTestStatusChange(null) },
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
            minHeight = AgclioDesign.sizes.touchTarget,
            onClick = {
                val url = hubAddress
                if (url == null) {
                    onHubTestStatusChange(false to context.getString(R.string.servers_settings_screen_address_invalid))
                    return@DsButton
                }
                if (isTestingHub) return@DsButton
                val testedEdge = edgeOrNull()
                val testedTunnel = tunnel
                onIsTestingHubChange(true)
                onHubTestStatusChange(null to context.getString(R.string.servers_settings_screen_probe_testing))
                coroutineScope.launch {
                    try {
                        val (ok, msg) = probeHub(url, testedEdge)
                        if (currentRemote() && currentTunnel() == testedTunnel &&
                            url == AuthPreferences.normalizeServerUrl(currentHubText(), hubPort) && testedEdge == edgeOrNull()
                        ) {
                            onHubTestStatusChange(ok to context.getString(
                                if (ok) R.string.servers_settings_screen_hub_probe_responded
                                else R.string.servers_settings_screen_probe_failed, msg))
                        } else onHubTestStatusChange(null)
                    } finally {
                        onIsTestingHubChange(false)
                    }
                }
            }
        )
    }
    if (remote && !tunnel) RuntimeFormCard {
        Text(stringResource(R.string.servers_settings_screen_ports_on_the_server), style = AgclioDesign.typography.rowTitle)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsTextField(
                value = listenBridge,
                onValueChange = { onListenBridgeChange(it.filter(Char::isDigit)); onClearSaveFeedback() },
                label = stringResource(R.string.servers_settings_screen_bridge_listens_on),
                placeholder = ai.antigem.data.preferences.AppBuildConfig.bridgePort.toString(),
                modifier = Modifier.weight(1f),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )
            DsTextField(
                value = listenHub,
                onValueChange = { onListenHubChange(it.filter(Char::isDigit)); onClearSaveFeedback() },
                label = stringResource(R.string.servers_settings_screen_hub_listens_on),
                placeholder = ai.antigem.data.preferences.AppBuildConfig.hubPort.toString(),
                modifier = Modifier.weight(1f),
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )
        }
        DsTextField(
            value = listenBind,
            onValueChange = { onListenBindChange(it); onClearSaveFeedback() },
            label = stringResource(R.string.servers_settings_screen_bridge_bind_address),
            placeholder = stringResource(R.string.servers_settings_bind_placeholder),
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
    }
    if (remote && AuthPreferences.currentRemoteMode) {
        RemoteServerCard(cardBg, subtle, onShowLog = onShowServerLog)
    }
}

@Composable
internal fun ServersPathsPage(
    remote: Boolean,
    cardBg: Color,
    authPrefs: AuthPreferences,
    remoteBridgeBin: String,
    onRemoteBridgeBinChange: (String) -> Unit,
    remoteAgyBin: String,
    onRemoteAgyBinChange: (String) -> Unit,
    remoteClaudeBin: String,
    onRemoteClaudeBinChange: (String) -> Unit,
    remoteOpenCodeBin: String,
    onRemoteOpenCodeBinChange: (String) -> Unit,
    remoteCodexBin: String,
    onRemoteCodexBinChange: (String) -> Unit,
    remoteInstallDir: String,
    onRemoteInstallDirChange: (String) -> Unit,
    agyBinPath: String,
    onAgyBinPathChange: (String) -> Unit,
    claudeBinPath: String,
    onClaudeBinPathChange: (String) -> Unit,
    openCodeBinPath: String,
    onOpenCodeBinPathChange: (String) -> Unit,
    codexBinPath: String,
    onCodexBinPathChange: (String) -> Unit,
    onResetDefaults: () -> Unit,
    onClearSaveFeedback: () -> Unit
) {
    // Local Bridge is the authenticated APK-owned Rust host, not a user-selected executable.
    DsSettingsGroup(if (remote) 5 else 4, containerColor = cardBg) { index ->
        when (if (remote) index else index + 1) {
            0 -> RuntimePathField("IDE Bridge", remoteBridgeBin, RemoteServerManager.defaultBridgeBin(remoteInstallDir)) { value ->
                onRemoteBridgeBinChange(value)
                onClearSaveFeedback()
            }
            1 -> RuntimePathField(
                "Antigravity",
                if (remote) remoteAgyBin else agyBinPath,
                if (remote) RemoteServerManager.DEFAULT_AGY_BIN else authPrefs.getDefaultAgyBinaryPath()
            ) { value ->
                if (remote) onRemoteAgyBinChange(value) else onAgyBinPathChange(value)
                onClearSaveFeedback()
            }
            2 -> RuntimePathField(
                "Claude Code",
                if (remote) remoteClaudeBin else claudeBinPath,
                if (remote) RemoteServerManager.DEFAULT_CLAUDE_BIN else authPrefs.getDefaultClaudeBinaryPath()
            ) { value ->
                if (remote) onRemoteClaudeBinChange(value) else onClaudeBinPathChange(value)
                onClearSaveFeedback()
            }
            3 -> RuntimePathField(
                "OpenCode",
                if (remote) remoteOpenCodeBin else openCodeBinPath,
                if (remote) RemoteServerManager.DEFAULT_OPENCODE_BIN else authPrefs.getDefaultOpenCodeBinaryPath()
            ) { value ->
                if (remote) onRemoteOpenCodeBinChange(value) else onOpenCodeBinPathChange(value)
                onClearSaveFeedback()
            }
            4 -> RuntimePathField(
                "Codex",
                if (remote) remoteCodexBin else codexBinPath,
                if (remote) RemoteServerManager.DEFAULT_CODEX_BIN else authPrefs.getDefaultCodexBinaryPath()
            ) { value ->
                if (remote) onRemoteCodexBinChange(value) else onCodexBinPathChange(value)
                onClearSaveFeedback()
            }
        }
    }
    DsSettingsGroup(1, containerColor = cardBg) {
        DsSettingsRow(title = "恢复默认路径", icon = DsRoundedIcons.Refresh, onClick = onResetDefaults)
    }
    if (remote) RuntimeFormCard {
        DsTextField(
            value = remoteInstallDir,
            onValueChange = {
                if (remoteBridgeBin == RemoteServerManager.defaultBridgeBin(remoteInstallDir)) {
                    onRemoteBridgeBinChange(RemoteServerManager.defaultBridgeBin(it))
                }
                onRemoteInstallDirChange(it)
                onClearSaveFeedback()
            },
            label = stringResource(R.string.servers_settings_screen_bridge_folder_in_the_server_home),
            modifier = Modifier.fillMaxWidth(),
            placeholder = "例如 ~/.local/share/agclio"
        )
    }
}

@Composable
internal fun ServersSshPage(
    coroutineScope: CoroutineScope,
    cardBg: Color,
    subtle: Color,
    sshHost: String,
    onSshHostChange: (String) -> Unit,
    sshPort: String,
    onSshPortChange: (String) -> Unit,
    sshUser: String,
    onSshUserChange: (String) -> Unit,
    sshPass: String,
    onSshPassChange: (String) -> Unit,
    sshKey: String,
    onSshKeyChange: (String) -> Unit,
    sshPassphrase: String,
    onSshPassphraseChange: (String) -> Unit,
    sshTestStatus: Pair<Boolean?, String>?,
    onSshTestStatusChange: (Pair<Boolean?, String>?) -> Unit,
    isTestingSsh: Boolean,
    onIsTestingSshChange: (Boolean) -> Unit,
    onPickKeyFile: () -> Unit,
    onClearSaveFeedback: () -> Unit
) {
    val context = LocalContext.current
    // ----- SSH -----
    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.padding(AgclioDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(DsRoundedIcons.Terminal, null, tint = subtle, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.servers_settings_screen_ssh_access), style = AgclioDesign.typography.rowTitle)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsTextField(
                    value = sshHost,
                    onValueChange = { onSshHostChange(it); onSshTestStatusChange(null); onClearSaveFeedback() },
                    label = stringResource(R.string.servers_settings_screen_ssh_host),
                    placeholder = stringResource(R.string.servers_settings_screen_server_host_or_ip),
                    modifier = Modifier.weight(2f),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                )
                DsTextField(
                    value = sshPort,
                    onValueChange = { onSshPortChange(it.filter(Char::isDigit)); onSshTestStatusChange(null); onClearSaveFeedback() },
                    label = stringResource(R.string.cloud_preview_port),
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    placeholder = "22"
                )
            }
            DsTextField(
                value = sshUser,
                onValueChange = { onSshUserChange(it); onSshTestStatusChange(null); onClearSaveFeedback() },
                label = stringResource(R.string.servers_settings_screen_user),
                placeholder = stringResource(R.string.servers_settings_screen_not_root_if_you_can_avoid_it),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )
            var authTab by remember(sshKey.isNotBlank()) { mutableStateOf(if (sshKey.isNotBlank()) "key" else "password") }
            Text("认证凭据", style = AgclioDesign.typography.rowTitle)
            SettingsSegments(listOf("password" to "密码", "key" to "私钥"), authTab, { authTab = it })
            DsSegmentedContent(
                selected = authTab,
                indexOf = { if (it == "password") 0 else 1 },
                modifier = Modifier.fillMaxWidth(),
                label = "servers_ssh_auth_tab"
            ) { selectedAuthTab ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (selectedAuthTab == "password") {
                        if (sshKey.isNotBlank()) {
                            var confirmRemoveKey by remember { mutableStateOf(false) }
                            Hint("已配置私钥，连接时仍可使用私钥。")
                            DsDangerRow(
                                label = "移除私钥",
                                detail = "需确认",
                                icon = DsRoundedIcons.Delete,
                                standalone = false,
                                onClick = { confirmRemoveKey = true }
                            )
                            if (confirmRemoveKey) {
                                DsConfirmDialog(
                                    title = "移除已保存私钥？",
                                    message = "将清空当前表单中的 SSH 私钥与口令。",
                                    confirmLabel = "移除",
                                    dismissLabel = stringResource(R.string.accounts_ui_cancel),
                                    destructive = true,
                                    onDismiss = { confirmRemoveKey = false },
                                    onConfirm = {
                                        confirmRemoveKey = false
                                        onSshKeyChange(""); onSshPassphraseChange(""); onSshTestStatusChange(null); onClearSaveFeedback()
                                    }
                                )
                            }
                        }
                    } else {
                        DsTextField(
                            value = sshKey,
                            onValueChange = { onSshKeyChange(it); onSshTestStatusChange(null); onClearSaveFeedback() },
                            label = stringResource(R.string.servers_settings_screen_private_key_recommended),
                            placeholder = "-----BEGIN OPENSSH PRIVATE KEY-----",
                            singleLine = false,
                            minLines = 3,
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsJoinedActionPair(
                            first = DsAction(
                                label = stringResource(R.string.servers_settings_screen_choose_key_file),
                                leadingIcon = DsRoundedIcons.Folder,
                                onClick = onPickKeyFile
                            ),
                            second = DsAction(
                                label = stringResource(R.string.servers_settings_screen_paste_key),
                                leadingIcon = DsRoundedIcons.Paste,
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                    val text = cm?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                                    if (SshSessionFactory.looksLikePrivateKey(text)) { onSshKeyChange(text.trim()); onClearSaveFeedback() }
                                    else AppToastHelper.showToast(context.getString(R.string.settings_no_private_key), ChatToastType.ERROR)
                                }
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (sshKey.isNotBlank()) {
                            DsPasswordField(
                                value = sshPassphrase,
                                onValueChange = { onSshPassphraseChange(it); onClearSaveFeedback() },
                                label = stringResource(R.string.servers_settings_screen_key_passphrase_if_it_has_one),
                                showDescription = "显示口令",
                                hideDescription = "隐藏口令",
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        DsPasswordField(
                            value = sshPass,
                            onValueChange = { onSshPassChange(it); onSshTestStatusChange(null); onClearSaveFeedback() },
                            label = stringResource(R.string.servers_settings_screen_password_optional_when_a_key_is_set),
                            showDescription = "显示密码",
                            hideDescription = "隐藏密码",
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
            sshTestStatus?.let {
                if (it.first == null) DsLoadingRow(label = it.second)
                else DsHintBanner(text = it.second, tone = if (it.first == true) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
            }
        }
        DsHairlineDivider()
        DsSettingsRow(
            title = stringResource(R.string.servers_settings_screen_test_ssh),
            subtitle = if (isTestingSsh) stringResource(R.string.settings_dialog_testing) else null,
            icon = DsRoundedIcons.Gauge,
            showChevron = true,
            enabled = !isTestingSsh,
            onClick = {
                val host = sshHost.trim()
                if (host.isBlank() || sshUser.isBlank()) {
                    onSshTestStatusChange(false to context.getString(R.string.ssh_test_missing_host_user))
                    return@DsSettingsRow
                }
                onIsTestingSshChange(true)
                onSshTestStatusChange(null to context.getString(R.string.ssh_test_connecting, host))
                val prevKey = AuthPreferences.currentSshPrivateKey
                val prevPass = AuthPreferences.currentSshKeyPassphrase
                AuthPreferences.currentSshPrivateKey = sshKey.trim()
                AuthPreferences.currentSshKeyPassphrase = sshPassphrase
                coroutineScope.launch {
                    val res = RemoteServerManager.testSsh(host, sshPort.toIntOrNull() ?: 22, sshUser.trim(), sshPass)
                    AuthPreferences.currentSshPrivateKey = prevKey
                    AuthPreferences.currentSshKeyPassphrase = prevPass
                    onIsTestingSshChange(false)
                    onSshTestStatusChange(res.fold(
                        { true to context.getString(R.string.ssh_test_success, it.replace('\n', ' ')) },
                        { false to (it.message ?: context.getString(R.string.ssh_test_failure)) }
                    ))
                }
            },
        )
        DsInsetDivider()
        var confirmForgetHostKey by remember { mutableStateOf(false) }
        DsDangerRow(
            label = stringResource(R.string.servers_settings_screen_forget_host_key),
            detail = "需确认",
            icon = DsRoundedIcons.Delete,
            standalone = false,
            onClick = { confirmForgetHostKey = true },
        )
        if (confirmForgetHostKey) {
            DsConfirmDialog(
                title = stringResource(R.string.servers_settings_screen_forget_host_key),
                message = "下次连接 SSH 时需要重新验证服务器主机指纹。",
                confirmLabel = "忘记",
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                destructive = true,
                onDismiss = { confirmForgetHostKey = false },
                onConfirm = {
                    confirmForgetHostKey = false
                    SshSessionFactory.forgetHostKey(sshHost.trim(), sshPort.toIntOrNull() ?: 22)
                    AppToastHelper.showToast(context.getString(R.string.settings_host_key_forgotten), ChatToastType.SUCCESS, longDuration = true)
                }
            )
        }
    }
}

@Composable
internal fun ServersProxyPage(
    cardBg: Color,
    subtle: Color,
    edgeName: String,
    onEdgeNameChange: (String) -> Unit,
    edgeValue: String,
    onEdgeValueChange: (String) -> Unit,
    onClearSaveFeedback: () -> Unit
) {
    val context = LocalContext.current
    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.padding(AgclioDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(DsRoundedIcons.Security, null, tint = subtle, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.servers_settings_screen_proxy_access_header_second_layer), style = AgclioDesign.typography.rowTitle)
                }
            }
            DsTextField(
                value = edgeName,
                onValueChange = { onEdgeNameChange(it.trim()); onClearSaveFeedback() },
                label = stringResource(R.string.servers_settings_screen_header_name),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                placeholder = "例如 X-Access-Token"
            )
            DsPasswordField(
                value = edgeValue,
                onValueChange = { onEdgeValueChange(it.trim()); onClearSaveFeedback() },
                label = stringResource(R.string.servers_settings_screen_header_value_secret),
                showDescription = "显示密钥",
                hideDescription = "隐藏密钥",
                supportingText = stringResource(R.string.servers_settings_screen_empty_off),
                modifier = Modifier.fillMaxWidth()
            )
        }
        DsHairlineDivider()
        DsSettingsRow(
            title = stringResource(R.string.servers_settings_screen_generate),
            icon = DsRoundedIcons.RouteSwitch,
            showChevron = true,
            onClick = { onEdgeValueChange(AuthPreferences.generateEdgeHeaderValue()); onClearSaveFeedback() },
        )
        DsInsetDivider()
        DsSettingsRow(
            title = stringResource(R.string.servers_settings_screen_copy_nginx_rule),
            icon = DsRoundedIcons.Copy,
            showChevron = true,
            enabled = edgeValue.isNotBlank(),
            onClick = {
                val nginxVar = "http_" + edgeName.trim().lowercase().replace('-', '_')
                val snippet = "map \$$nginxVar \$antigem_key_ok { default 0; \"${edgeValue.trim()}\" 1; }\n\n" +
                    "# put this in every server { } block of the bridge and of the hub:\nif (\$antigem_key_ok = 0) { return 444; }"
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("nginx rule", snippet))
                AppToastHelper.showToast(context.getString(R.string.settings_nginx_rule_copied), ChatToastType.SUCCESS)
            },
        )
    }
}
