package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.automation.LocalAutomationPermissions
import ai.antigem.data.remote.ExternalMcpGateway
import ai.antigem.data.remote.ExternalMcpGateway.Check
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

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
        val clip = ClipData.newPlainText("Agclio MCP", value)
        if (sensitive) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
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
