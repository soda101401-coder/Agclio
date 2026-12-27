package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.ui.platform.LocalResources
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
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsInputDialog
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPasswordFormFieldRow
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
import androidx.compose.ui.text.input.ImeAction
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
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsSegmentOption

private fun describeNetworkError(resources: Resources, e: Throwable): String = when (e) {
    is java.net.UnknownHostException -> resources.getString(R.string.agclio_server_subpage_network_hostname)
    is java.net.SocketTimeoutException -> resources.getString(R.string.agclio_server_subpage_network_timeout)
    is java.net.ConnectException -> resources.getString(R.string.agclio_server_subpage_network_refused)
    is javax.net.ssl.SSLException -> resources.getString(R.string.agclio_server_subpage_tls_error, e.message?.take(80).orEmpty())
    is java.net.SocketException, is java.io.EOFException ->
        resources.getString(R.string.agclio_server_subpage_network_closed)
    else -> {
        val m = e.message.orEmpty()
        if (m.contains("unexpected end of stream", true) || m.contains("connection reset", true))
            resources.getString(R.string.agclio_server_subpage_network_no_reply)
        else m.take(100).ifBlank { e.javaClass.simpleName }
    }
}

private suspend fun probeHub(resources: Resources, url: String, edge: Pair<String, String>? = null): Pair<Boolean, String> = withContext(Dispatchers.IO) {
    try {
        val conn = URL(url).openConnection() as HttpURLConnection
        edge?.let { conn.setRequestProperty(it.first, it.second) }
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        val code = try { conn.responseCode } finally { conn.disconnect() }
        when {
            code in 502..504 -> false to resources.getString(R.string.agclio_server_subpage_hub_proxy_failed, code)
            code in 200..499 -> true to "HTTP $code"
            else -> false to resources.getString(R.string.agclio_server_subpage_http_return, code)
        }
    } catch (e: Exception) {
        false to describeNetworkError(resources, e)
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

private suspend fun probeBridge(resources: Resources, base: String, token: String, edge: Pair<String, String>? = null): Pair<Boolean, String> = withContext(Dispatchers.IO) {
    val client = probeBridgeClient
    try {
        val health = client.newCall(Request.Builder().url("${base.trimEnd('/')}/api/health").apply { edge?.let { header(it.first, it.second) } }.build()).execute()
        health.use {
            if (!it.isSuccessful) return@withContext false to resources.getString(R.string.agclio_server_subpage_health_return, it.code)
        }
        val header = AuthPreferences.buildFramedHeader(token)
        val status = client.newCall(
            Request.Builder().url("${base.trimEnd('/')}/api/status").header(header, "true").apply { edge?.let { header(it.first, it.second) } }.build()
        ).execute()
        status.use {
            when (it.code) {
                200 -> {
                    val json = runCatching { JSONObject(it.body?.string().orEmpty()) }.getOrNull()
                    if (json?.optString("status") == "ok" && json.optString("backend") == "rust") {
                        val version = json.optString("version").trim()
                        val caps = json.optJSONArray("capabilities")?.length() ?: 0
                        val detail = buildString {
                            append("Rust Bridge")
                            if (version.isNotBlank()) append(" ").append(version)
                            if (caps > 0) append(" · ").append(caps).append(" 项能力")
                        }
                        return@withContext true to detail
                    }
                }
                401 -> return@withContext false to resources.getString(R.string.agclio_server_subpage_token_rejected)
                429 -> return@withContext false to resources.getString(R.string.agclio_server_subpage_token_rate_limited)
            }
        }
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
                    true to "$os/$arch" + if (home.isNotBlank()) resources.getString(R.string.agclio_server_subpage_remote_home, home) else ""
                }
                401 -> false to resources.getString(R.string.agclio_server_subpage_token_rejected)
                404 -> true to resources.getString(R.string.agclio_server_subpage_bridge_limited)
                429 -> false to resources.getString(R.string.agclio_server_subpage_token_rate_limited)
                else -> false to resources.getString(R.string.agclio_server_subpage_info_return, it.code)
            }
        }
    } catch (e: Exception) {
        false to describeNetworkError(resources, e)
    }
}

internal enum class RuntimePage(@StringRes val titleRes: Int, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    CONNECTION(R.string.agclio_server_subpage_page_connection, DsRoundedIcons.Runtime),
    HOST_TASKS(R.string.agclio_server_subpage_page_host_tasks, DsRoundedIcons.Server),
    STRATEGY(R.string.settings_app_runtime_strategy, DsRoundedIcons.Runtime),
    PATHS(R.string.agclio_server_subpage_page_paths, DsRoundedIcons.Terminal),
    SSH(R.string.agclio_server_subpage_page_ssh, DsRoundedIcons.Lock),
    PROXY(R.string.agclio_server_subpage_page_proxy, DsRoundedIcons.Security),
    FORWARDS(R.string.forward_title, DsRoundedIcons.Ethernet)
}

@Composable
internal fun RuntimeFormCard(content: @Composable () -> Unit) {
    DsGroupedCard {
        Column(
            Modifier.padding(SettingsDesign.PageGutter),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) { content() }
    }
}

@Composable
private fun RuntimePathField(title: String, value: String, default: String, onChange: (String) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    DsSettingsRow(
        title = title,
        icon = DsRoundedIcons.Terminal,
        trailingText = if (value.isBlank() || value == default) stringResource(R.string.agclio_server_subpage_default) else stringResource(R.string.agclio_server_subpage_custom),
        showChevron = true,
        onClick = { editing = true }
    )
    if (editing) DsInputDialog(
        title = title,
        initialValue = value,
        confirmLabel = stringResource(R.string.agclio_server_subpage_ok),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        label = stringResource(R.string.agclio_server_subpage_binary_path),
        placeholder = default,
        onConfirm = { onChange(it.trim()); editing = false },
        onDismiss = { editing = false },
    )
}

@Composable
private fun StatusLine(online: Boolean, label: String, valid: Boolean, applied: Boolean) {
    val status = when {
        !valid -> R.string.servers_settings_screen_address_invalid
        !applied -> R.string.servers_settings_screen_address_not_applied
        online -> R.string.servers_settings_screen_connection_online
        else -> R.string.workspace_runtime_not_connected
    }
    val description = stringResource(R.string.servers_settings_screen_connection_status, label, stringResource(status))
    if (!valid || !applied) {
        DsHintBanner(text = description, tone = DsStatusTone.WARNING)
    } else {
        DsStatusPill(
            label = description,
            tone = if (online) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL,
            lifecycleDot = true,
        )
    }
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
    val resources = LocalResources.current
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

        DsFormGroup {
            DsFormFieldRow(
                label = stringResource(R.string.servers_settings_screen_ide_bridge_address),
                value = bridgeText,
                onValueChange = { onBridgeTextChange(it); onClearSaveFeedback(); onBridgeTestStatusChange(null) },
                placeholder = if (remote && !tunnel) "https://bridge.example.com" else AuthPreferences.DEFAULT_BRIDGE_HTTP_URL,
                isUrl = true,
                imeAction = ImeAction.Done,
                showDivider = false
            )
        }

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
                        val (ok, msg) = probeBridge(resources, url, testedToken, testedEdge)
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
        AgyRemoteControlStatus()
        hubTestStatus?.let {
            if (it.first == null) DsLoadingRow(label = it.second)
            else DsHintBanner(text = it.second, tone = if (it.first == true) DsStatusTone.NEUTRAL else DsStatusTone.DANGER)
        }
        DsFormGroup {
            DsFormFieldRow(
                label = stringResource(R.string.servers_settings_screen_agy_hub_address),
                value = hubText,
                onValueChange = { onHubTextChange(it); onClearSaveFeedback(); onHubTestStatusChange(null) },
                placeholder = if (remote && !tunnel) "https://hub.example.com" else AuthPreferences.DEFAULT_HUB_URL,
                isUrl = true,
                imeAction = ImeAction.Done,
                showDivider = false
            )
        }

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
                        val (ok, msg) = probeHub(resources, url, testedEdge)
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
        DsFormGroup {
            DsFormFieldRow(
                label = stringResource(R.string.servers_settings_screen_bridge_listens_on),
                value = listenBridge,
                onValueChange = { onListenBridgeChange(it); onClearSaveFeedback() },
                placeholder = ai.antigem.data.preferences.AppBuildConfig.bridgePort.toString(),
                digitsOnly = true,
                maxLength = 5,
                imeAction = ImeAction.Next
            )
            DsFormFieldRow(
                label = stringResource(R.string.servers_settings_screen_hub_listens_on),
                value = listenHub,
                onValueChange = { onListenHubChange(it); onClearSaveFeedback() },
                placeholder = ai.antigem.data.preferences.AppBuildConfig.hubPort.toString(),
                digitsOnly = true,
                maxLength = 5,
                imeAction = ImeAction.Next
            )
            DsFormFieldRow(
                label = stringResource(R.string.servers_settings_screen_bridge_bind_address),
                value = listenBind,
                onValueChange = { onListenBindChange(it); onClearSaveFeedback() },
                placeholder = stringResource(R.string.servers_settings_bind_placeholder),
                imeAction = ImeAction.Done,
                showDivider = false
            )
        }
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
        DsSettingsRow(title = stringResource(R.string.agclio_server_subpage_reset_paths), icon = DsRoundedIcons.Refresh, onClick = onResetDefaults)
    }
    if (remote) RuntimeFormCard {
        DsFormGroup {
            DsFormFieldRow(
                label = stringResource(R.string.servers_settings_screen_bridge_folder_in_the_server_home),
                value = remoteInstallDir,
                onValueChange = {
                    if (remoteBridgeBin == RemoteServerManager.defaultBridgeBin(remoteInstallDir)) {
                        onRemoteBridgeBinChange(RemoteServerManager.defaultBridgeBin(it))
                    }
                    onRemoteInstallDirChange(it)
                    onClearSaveFeedback()
                },
                placeholder = stringResource(R.string.agclio_server_subpage_install_dir_example),
                imeAction = ImeAction.Done,
                showDivider = false
            )
        }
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
            Column(modifier = Modifier.fillMaxWidth()) {
                DsFormFieldRow(
                    label = stringResource(R.string.servers_settings_screen_ssh_host),
                    value = sshHost,
                    onValueChange = { onSshHostChange(it); onSshTestStatusChange(null); onClearSaveFeedback() },
                    placeholder = stringResource(R.string.servers_settings_screen_server_host_or_ip),
                    isUrl = true,
                    imeAction = ImeAction.Next,
                    required = true
                )
                DsFormFieldRow(
                    label = stringResource(R.string.cloud_preview_port),
                    value = sshPort,
                    onValueChange = { onSshPortChange(it); onSshTestStatusChange(null); onClearSaveFeedback() },
                    placeholder = "22",
                    digitsOnly = true,
                    maxLength = 5,
                    imeAction = ImeAction.Next
                )
                DsFormFieldRow(
                    label = stringResource(R.string.servers_settings_screen_user),
                    value = sshUser,
                    onValueChange = { onSshUserChange(it); onSshTestStatusChange(null); onClearSaveFeedback() },
                    placeholder = stringResource(R.string.servers_settings_screen_not_root_if_you_can_avoid_it),
                    imeAction = ImeAction.Done,
                    required = true,
                    showDivider = false
                )
            }
            var authTab by remember(sshKey.isNotBlank()) { mutableStateOf(if (sshKey.isNotBlank()) "key" else "password") }
            Text(stringResource(R.string.agclio_server_subpage_auth_credentials), style = AgclioDesign.typography.rowTitle)
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption("password", stringResource(R.string.agclio_server_subpage_password)),
                    DsSegmentOption("key", stringResource(R.string.agclio_server_subpage_private_key))
                ),
                selected = authTab,
                onSelect = { authTab = it }
            )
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
                        Column(modifier = Modifier.fillMaxWidth()) {
                            DsPasswordFormFieldRow(
                                label = stringResource(R.string.servers_settings_screen_password_optional_when_a_key_is_set),
                                value = sshPass,
                                onValueChange = { onSshPassChange(it); onSshTestStatusChange(null); onClearSaveFeedback() },
                                showDescription = stringResource(R.string.agclio_server_subpage_show_password),
                                hideDescription = stringResource(R.string.agclio_server_subpage_hide_password),
                                imeAction = ImeAction.Done,
                                showDivider = false
                            )
                        }
                        if (sshKey.isNotBlank()) {
                            var confirmRemoveKey by remember { mutableStateOf(false) }
                            Hint(stringResource(R.string.agclio_server_subpage_saved_key))
                            DsDangerRow(
                                label = stringResource(R.string.agclio_server_subpage_remove_key),
                                icon = DsRoundedIcons.Delete,
                                standalone = false,
                                onClick = { confirmRemoveKey = true }
                            )
                            if (confirmRemoveKey) {
                                DsConfirmDialog(
                                    title = stringResource(R.string.agclio_server_subpage_remove_saved_key),
                                    message = stringResource(R.string.agclio_server_subpage_remove_saved_key_warning),
                                    confirmLabel = stringResource(R.string.agclio_server_subpage_remove),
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
                            Column(modifier = Modifier.fillMaxWidth()) {
                                DsPasswordFormFieldRow(
                                    label = stringResource(R.string.servers_settings_screen_key_passphrase_if_it_has_one),
                                    value = sshPassphrase,
                                    onValueChange = { onSshPassphraseChange(it); onClearSaveFeedback() },
                                    showDescription = stringResource(R.string.agclio_server_subpage_show_passphrase),
                                    hideDescription = stringResource(R.string.agclio_server_subpage_hide_passphrase),
                                    imeAction = ImeAction.Done,
                                    showDivider = false
                                )
                            }
                        }
                    }
                }
            }
        }
        DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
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
            icon = DsRoundedIcons.Delete,
            standalone = false,
            onClick = { confirmForgetHostKey = true },
        )
        if (confirmForgetHostKey) {
            DsConfirmDialog(
                title = stringResource(R.string.servers_settings_screen_forget_host_key),
                message = stringResource(R.string.agclio_server_subpage_forget_warning),
                confirmLabel = stringResource(R.string.agclio_server_subpage_forget),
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
    sshTestStatus?.let {
        if (it.first == null) DsLoadingRow(label = it.second)
        else DsHintBanner(text = it.second, tone = if (it.first == true) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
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
            Column(modifier = Modifier.fillMaxWidth()) {
                DsFormFieldRow(
                    label = stringResource(R.string.servers_settings_screen_header_name),
                    value = edgeName,
                    onValueChange = { onEdgeNameChange(it.trim()); onClearSaveFeedback() },
                    placeholder = stringResource(R.string.agclio_server_subpage_header_hint),
                    imeAction = ImeAction.Next
                )
                DsPasswordFormFieldRow(
                    label = stringResource(R.string.servers_settings_screen_header_value_secret),
                    value = edgeValue,
                    onValueChange = { onEdgeValueChange(it.trim()); onClearSaveFeedback() },
                    showDescription = stringResource(R.string.agclio_server_subpage_show_key),
                    hideDescription = stringResource(R.string.agclio_server_subpage_hide_key),
                    supportingText = stringResource(R.string.servers_settings_screen_empty_off),
                    imeAction = ImeAction.Done,
                    showDivider = false
                )
            }
        }
        DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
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
