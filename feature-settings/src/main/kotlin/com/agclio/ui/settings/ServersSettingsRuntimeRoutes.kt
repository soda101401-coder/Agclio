package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.ssh.SshSessionFactory
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsTopBarIconButton
import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource

internal fun validateServersEndpoint(
    resources: Resources,
    remote: Boolean,
    tunnel: Boolean,
    localEnvironmentInstalled: Boolean,
    hub: String?,
    bridge: String?,
    sshHost: String,
    sshUser: String,
    sshPass: String,
    sshKey: String,
    edgeName: String,
    edgeValue: String,
): String? = when {
    !remote && !localEnvironmentInstalled ->
        resources.getString(R.string.agclio_server_form_missing_environment)
    bridge == null -> resources.getString(R.string.agclio_server_form_invalid_bridge)
    hub == null -> resources.getString(R.string.agclio_server_form_invalid_hub)
    remote && tunnel && (!AuthPreferences.isLoopbackHost(AuthPreferences.hostOf(bridge)) || !AuthPreferences.isLoopbackHost(AuthPreferences.hostOf(hub))) ->
        resources.getString(R.string.agclio_server_form_ssh_loopback, com.agclio.data.preferences.AppBuildConfig.bridgePort)
    remote && tunnel && (bridge.startsWith("https://") || hub.startsWith("https://")) ->
        resources.getString(R.string.agclio_server_form_ssh_scheme)
    remote && tunnel && runCatching { java.net.URI(bridge).port == java.net.URI(hub).port }.getOrDefault(false) ->
        resources.getString(R.string.agclio_server_form_distinct_ports)
    remote && AuthPreferences.isLoopbackHost(AuthPreferences.hostOf(bridge)) && sshHost.isBlank() ->
        resources.getString(R.string.agclio_server_form_remote_address)
    remote && sshHost.isBlank() -> resources.getString(R.string.agclio_server_form_ssh_host)
    remote && sshUser.isBlank() -> resources.getString(R.string.agclio_server_form_ssh_username)
    remote && sshPass.isBlank() && !SshSessionFactory.looksLikePrivateKey(sshKey) -> resources.getString(R.string.agclio_server_form_ssh_credentials)
    remote && sshKey.isNotBlank() && !SshSessionFactory.looksLikePrivateKey(sshKey) -> resources.getString(R.string.agclio_server_form_invalid_private_key)
    remote && !tunnel && edgeValue.isNotBlank() && !AuthPreferences.isValidEdgeName(edgeName.trim()) ->
        resources.getString(R.string.agclio_server_form_invalid_proxy_header_name)
    remote && !tunnel && edgeValue.isNotBlank() && !AuthPreferences.isValidEdgeValue(edgeValue.trim()) ->
        resources.getString(R.string.agclio_server_form_invalid_proxy_header_value)
    else -> null
}

@Composable
internal fun ServersRuntimePageHost(
    page: RuntimePage,
    remote: Boolean,
    tunnel: Boolean,
    bridgeText: String,
    hubText: String,
    cardBg: Color,
    subtle: Color,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (page == RuntimePage.HOST_TASKS) {
        SettingsSubPage(title = stringResource(R.string.linux_settings_host_tasks), onBack = onBack) {
            RuntimeHostSettings(cardBg)
        }
    } else if (page == RuntimePage.CONNECTION && !remote) {
        SettingsSubPage(title = stringResource(R.string.rust_host_title), onBack = onBack) {
            RustHostControls()
        }
    } else if (page == RuntimePage.PASEO_HOSTS) {
        var showAddPaseoHost by remember { mutableStateOf(false) }
        SettingsSubPage(
            title = stringResource(R.string.paseo_hosts_title),
            onBack = onBack,
            actions = {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Add,
                    onClick = { showAddPaseoHost = true },
                    contentDescription = stringResource(R.string.paseo_hosts_add),
                )
            },
        ) {
            PaseoDesktopHostsPage(
                cardBg = cardBg,
                showAddSheet = showAddPaseoHost,
                onDismissAddSheet = { showAddPaseoHost = false },
                onRequestAddSheet = { showAddPaseoHost = true },
            )
        }
    } else if (page == RuntimePage.FORWARDS) {
        var editingForwardIndex by remember { mutableStateOf<Int?>(null) }
        val reservedPorts = buildSet {
            if (tunnel) {
                AuthPreferences.normalizeServerUrl(bridgeText, com.agclio.data.preferences.AppBuildConfig.bridgePort)?.let { runCatching { java.net.URI(it).port }.getOrNull() }?.takeIf { it > 0 }?.let(::add)
                AuthPreferences.normalizeServerUrl(hubText, com.agclio.data.preferences.AppBuildConfig.hubPort)?.let { runCatching { java.net.URI(it).port }.getOrNull() }?.takeIf { it > 0 }?.let(::add)
            }
            add(com.agclio.data.remote.AndroidLocalBridgeServer.instance.boundPort)
        }
        SettingsSubPage(
            title = stringResource(R.string.forward_title),
            onBack = onBack,
            actions = {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Add,
                    onClick = { editingForwardIndex = -1 },
                    contentDescription = stringResource(R.string.forward_add)
                )
            }
        ) {
            PortForwardsCard(
                cardBg = cardBg,
                subtle = subtle,
                reservedPorts = reservedPorts,
                editingIndex = editingForwardIndex,
                onEditingIndexChange = { editingForwardIndex = it }
            )
        }
    } else SettingsSubPage(
        title = stringResource(page.titleRes),
        onBack = onBack
    ) {
        content()
    }
}
