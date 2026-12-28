package com.agclio.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.core.resources.R
import com.agclio.data.automation.LocalAutomationPermissions
import com.agclio.data.remote.ExternalMcpAuditEntry
import com.agclio.data.remote.ExternalMcpDecision
import com.agclio.data.remote.ExternalMcpGateway
import com.agclio.data.remote.ExternalMcpGateway.Check
import com.agclio.ui.components.copyPlainTextToClipboard
import com.agclio.ui.designsystem.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSwitch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun ExternalMcpSettings(cardBg: Color) {
    val app = LocalContext.current.applicationContext
    val gateway = ExternalMcpGateway
    LaunchedEffect(Unit) { gateway.configure(context = app) }
    val state by gateway.state.collectAsStateWithLifecycle()
    val url = state.url
    val displayUrl = state.lanUrls.firstOrNull() ?: url
    var showAuditSheet by remember { mutableStateOf(false) }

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

    val rowCount = if (url == null) 2 else 12 + Check.entries.size
    DsSettingsGroup(count = rowCount, containerColor = cardBg) { index ->
        if (url == null) {
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.external_mcp_pair),
                    subtitle = when {
                        state.failed -> stringResource(R.string.external_mcp_failed)
                        state.starting -> stringResource(R.string.external_mcp_starting)
                        else -> stringResource(R.string.external_mcp_off)
                    },
                    trailing = { DsSwitch(checked = state.starting, onCheckedChange = ::enable) },
                    onClick = { enable(!state.starting) }
                )
                else -> DsSettingsRow(
                    title = stringResource(R.string.external_mcp_lan),
                    subtitle = stringResource(R.string.external_mcp_lan_hint),
                    trailing = { DsSwitch(checked = state.allowLanAccess, onCheckedChange = gateway::setAllowLanAccess) },
                    onClick = { gateway.setAllowLanAccess(!state.allowLanAccess) }
                )
            }
            return@DsSettingsGroup
        }

        when (index) {
            0 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_pair),
                subtitle = when {
                    state.connected -> stringResource(R.string.external_mcp_handshake)
                    state.allowLanAccess -> stringResource(R.string.external_mcp_listening_lan)
                    else -> stringResource(R.string.external_mcp_listening)
                },
                trailing = { DsSwitch(checked = true, onCheckedChange = ::enable) },
                onClick = { enable(false) }
            )
            1 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_lan),
                subtitle = stringResource(R.string.external_mcp_lan_hint),
                trailing = { DsSwitch(checked = state.allowLanAccess, onCheckedChange = gateway::setAllowLanAccess) },
                onClick = { gateway.setAllowLanAccess(!state.allowLanAccess) }
            )
            2 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_url),
                subtitle = displayUrl,
                onClick = { displayUrl?.let { copy(it) } }
            )
            3 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_token),
                subtitle = stringResource(R.string.external_mcp_token_hint),
                onClick = { gateway.authorizationForCopy()?.let { copy(it, sensitive = true) } }
            )
            4 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_config),
                subtitle = stringResource(R.string.external_mcp_config_hint),
                onClick = { gateway.configSnippetForCopy()?.let { copy(it, sensitive = true) } }
            )
            5 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_rotate),
                subtitle = stringResource(R.string.external_mcp_rotate_hint),
                onClick = gateway::rotate
            )
            6 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_allow_read_sessions),
                subtitle = stringResource(R.string.external_mcp_allow_read_sessions_hint),
                trailing = { DsSwitch(checked = state.allowReadSessions, onCheckedChange = gateway::setAllowReadSessions) },
                onClick = { gateway.setAllowReadSessions(!state.allowReadSessions) }
            )
            7 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_allow_drive_agent),
                subtitle = stringResource(R.string.external_mcp_allow_drive_agent_hint),
                trailing = { DsSwitch(checked = state.allowDriveAgent, onCheckedChange = gateway::setAllowDriveAgent) },
                onClick = { gateway.setAllowDriveAgent(!state.allowDriveAgent) }
            )
            8 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_allow_phone_read),
                subtitle = stringResource(R.string.external_mcp_allow_phone_read_hint),
                trailing = { DsSwitch(checked = state.allowPhoneRead, onCheckedChange = gateway::setAllowPhoneRead) },
                onClick = { gateway.setAllowPhoneRead(!state.allowPhoneRead) }
            )
            9 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_allow_phone_act),
                subtitle = stringResource(R.string.external_mcp_allow_phone_act_hint),
                trailing = { DsSwitch(checked = state.allowPhoneAct, onCheckedChange = gateway::setAllowPhoneAct) },
                onClick = { gateway.setAllowPhoneAct(!state.allowPhoneAct) }
            )
            10 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_allow_app_functions),
                subtitle = stringResource(R.string.external_mcp_allow_app_functions_hint),
                trailing = { DsSwitch(checked = state.allowAppFunctions, onCheckedChange = gateway::setAllowAppFunctions) },
                onClick = { gateway.setAllowAppFunctions(!state.allowAppFunctions) }
            )
            11 -> DsSettingsRow(
                title = stringResource(R.string.external_mcp_audit),
                trailingText = state.auditCount.takeIf { it > 0 }?.toString(),
                showChevron = true,
                onClick = { showAuditSheet = true }
            )
            else -> {
                val check = Check.entries[index - 12]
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

    if (showAuditSheet) {
        ExternalMcpAuditSheet(
            entries = gateway.auditEntries(),
            onClear = gateway::clearAuditLog,
            onDismiss = { showAuditSheet = false }
        )
    }
}

@Composable
private fun ExternalMcpAuditSheet(
    entries: List<ExternalMcpAuditEntry>,
    onClear: () -> Unit,
    onDismiss: () -> Unit
) {
    val formatter = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    DsSnapBottomSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.external_mcp_audit),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (entries.isNotEmpty()) {
                    DsButton(
                        text = stringResource(R.string.external_mcp_audit_clear),
                        kind = DsButtonKind.SECONDARY,
                        onClick = onClear
                    )
                }
            }
            Spacer(Modifier.height(AgclioDesign.spacing.sm))
            if (entries.isEmpty()) {
                Text(
                    text = stringResource(R.string.external_mcp_audit_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = AgclioDesign.spacing.lg)
                )
            } else {
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                    items(entries, key = { "${it.timestampMs}_${it.tool}_${it.remoteIp}" }) { entry ->
                        AuditRow(entry = entry, timeLabel = formatter.format(Date(entry.timestampMs)))
                        DsInsetDivider()
                    }
                }
            }
        }
    }
}

@Composable
private fun AuditRow(entry: ExternalMcpAuditEntry, timeLabel: String) {
    val (labelRes, tone) = when (entry.decision) {
        ExternalMcpDecision.ALLOWED -> R.string.external_mcp_decision_allowed to DsStatusTone.SUCCESS
        ExternalMcpDecision.DENIED -> R.string.external_mcp_decision_denied to DsStatusTone.DANGER
        ExternalMcpDecision.TIMEOUT -> R.string.external_mcp_decision_timeout to DsStatusTone.WARNING
        ExternalMcpDecision.RATE_LIMITED -> R.string.external_mcp_decision_limited to DsStatusTone.WARNING
        ExternalMcpDecision.ERROR -> R.string.external_mcp_decision_error to DsStatusTone.DANGER
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = AgclioDesign.spacing.sm),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = AgclioDesign.spacing.sm)) {
            Text(
                text = entry.tool,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
            Text(
                text = "$timeLabel · ${entry.remoteIp} · ${entry.durationMs}ms",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
        DsStatusPill(label = stringResource(labelRes), tone = tone)
    }
}
