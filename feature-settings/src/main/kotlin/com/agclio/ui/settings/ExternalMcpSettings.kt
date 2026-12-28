package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.automation.LocalAutomationPermissions
import com.agclio.data.remote.ExternalMcpGateway
import com.agclio.data.remote.ExternalMcpGateway.Check
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSwitch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.agclio.ui.components.copyPlainTextToClipboard

@Composable
internal fun ExternalMcpSettings(cardBg: Color) {
    val app = LocalContext.current.applicationContext
    val gateway = ExternalMcpGateway
    LaunchedEffect(Unit) {
        gateway.configure(context = app)
    }
    val state by gateway.state.collectAsStateWithLifecycle()
    val url = state.url
    fun copy(value: String, sensitive: Boolean = false) {
        copyPlainTextToClipboard(app, "Agclio MCP", value, sensitive = sensitive)
    }
    fun enable(on: Boolean) {
        if (on) gateway.start(checkPermission = { check ->
            val status = LocalAutomationPermissions.check(app)
            when (check) {
                Check.ALARM -> status.canScheduleExactAlarms
                Check.NOTIFICATIONS -> status.notificationsEnabled
                Check.BATTERY -> status.ignoringBatteryOptimizations
            }
        }) else gateway.stop()
    }

    DsSectionHeader(
        title = stringResource(R.string.external_mcp_title),
        subtitle = stringResource(R.string.external_mcp_check_hint)
    )
    DsSettingsGroup(count = if (url == null) 1 else 6 + Check.entries.size, containerColor = cardBg) { index ->
        when (index) {
            0 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_pair),
                subtitle = when {
                    state.failed -> stringResource(R.string.external_mcp_failed)
                    state.starting -> stringResource(R.string.external_mcp_starting)
                    state.connected -> stringResource(R.string.external_mcp_handshake)
                    url != null -> stringResource(R.string.external_mcp_listening)
                    else -> stringResource(R.string.external_mcp_off)
                },
                trailing = { DsSwitch(checked = url != null || state.starting, onCheckedChange = ::enable) },
                onClick = { enable(url == null && !state.starting) }
            )
            1 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_url),
                subtitle = url,
                onClick = { gateway.state.value.url?.let { copy(it) } }
            )
            2 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_token),
                subtitle = stringResource(R.string.external_mcp_token_hint),
                onClick = { gateway.authorizationForCopy()?.let { copy(it, sensitive = true) } }
            )
            3 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_rotate),
                subtitle = stringResource(R.string.external_mcp_rotate_hint),
                onClick = gateway::rotate
            )
            4 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_allow_read_sessions),
                subtitle = stringResource(R.string.external_mcp_allow_read_sessions_hint),
                trailing = {
                    DsSwitch(
                        checked = state.allowReadSessions,
                        onCheckedChange = { gateway.setAllowReadSessions(it) }
                    )
                },
                onClick = { gateway.setAllowReadSessions(!state.allowReadSessions) }
            )
            5 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_allow_drive_agent),
                subtitle = stringResource(R.string.external_mcp_allow_drive_agent_hint),
                trailing = {
                    DsSwitch(
                        checked = state.allowDriveAgent,
                        onCheckedChange = { gateway.setAllowDriveAgent(it) }
                    )
                },
                onClick = { gateway.setAllowDriveAgent(!state.allowDriveAgent) }
            )
            else -> {
                val check = Check.entries[index - 6]
                val checked = check in state.checks
                val title = when (check) {
                    Check.ALARM -> R.string.external_mcp_check
                    Check.NOTIFICATIONS -> R.string.external_mcp_notifications
                    Check.BATTERY -> R.string.external_mcp_battery
                }
                DsSettingsRow(
                    title = stringResource(title),
                    trailing = { DsSwitch(checked = checked, onCheckedChange = { gateway.allowCheck(check, it) }) },
                    onClick = { gateway.allowCheck(check, !checked) }
                )
            }
        }
    }
}
