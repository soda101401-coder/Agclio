package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsStatusTone

import ai.antigem.ui.designsystem.DsHintBanner

import ai.antigem.theme.AntiGemDesign

import ai.antigem.core.resources.R
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxExecPolicy
import ai.antigem.data.local.LinuxInstallPhase
import ai.antigem.data.local.LinuxMaintenanceOperation
import ai.antigem.ui.designsystem.DsConfirmDialog
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.CancellationException
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeToolCompatibility
import ai.antigem.data.local.RuntimeToolReport
import ai.antigem.data.local.ToolProbeState
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

@Composable
internal fun IndependentLinuxSettings(cardBg: Color, onOpenTerminal: () -> Unit) {
    val context = LocalContext.current
    val states by LinuxEnvironmentManager.states.collectAsState()
    // Keep Crest as default; use the explicit PRoot policy only when it is the sole packaged executor.
    val openPolicy = LinuxExecPolicy.entries.firstOrNull { LinuxEnvironmentManager.canExecute(context, it) }
    val supported = openPolicy != null
    val canInstall = LinuxEnvironmentManager.canInstall()
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf(LinuxTerminalRuntime.UBUNTU) }
    var report by remember { mutableStateOf<Pair<LinuxTerminalRuntime, LinuxEnvironmentManager.EnvironmentReport>?>(null) }
    var diagnosticError by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableStateOf(0) }
    var backupBusy by remember { mutableStateOf(false) }
    var confirmation by remember { mutableStateOf<Triple<LinuxTerminalRuntime, LinuxMaintenanceOperation, String?>?>(null) }
    val selectedStatus = states[selected]
    LaunchedEffect(selected, selectedStatus, refresh) {
        report = null
        diagnosticError = null
        if (selectedStatus?.phase?.busy != true) {
            try { report = selected to LinuxEnvironmentManager.inspectEnvironment(context, selected) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { diagnosticError = error.message ?: "Environment inspection failed" }
        }
    }
    var running by remember { mutableStateOf<Pair<LinuxTerminalRuntime, LinuxExecPolicy>?>(null) }
    var last by remember { mutableStateOf<Pair<Pair<LinuxTerminalRuntime, LinuxExecPolicy>, RuntimeToolReport>?>(null) }
    val targets = LinuxTerminalRuntime.entries.filter { LinuxEnvironmentManager.installed(context, it) &&
        states[it]?.phase?.busy != true }.flatMap { distro ->
        LinuxExecPolicy.entries.filter { LinuxEnvironmentManager.canExecute(context, it) }.map { distro to it }
    }
    Column(verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        Text(stringResource(R.string.linux_independent_detail),
            style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!supported) DsHintBanner(text = stringResource(R.string.linux_independent_unavailable), tone = DsStatusTone.WARNING)
        DsSettingsGroup(LinuxTerminalRuntime.entries.size, containerColor = cardBg) { index ->
            val distro = LinuxTerminalRuntime.entries[index]
            val state = states[distro]
            val installed = LinuxEnvironmentManager.installed(context, distro)
            val busy = state?.phase?.busy == true
            val subtitle = when {
                state?.phase == LinuxInstallPhase.DOWNLOADING -> stringResource(R.string.linux_independent_downloading, state.percent)
                state?.phase == LinuxInstallPhase.EXTRACTING -> stringResource(R.string.linux_independent_extracting)
                state?.phase == LinuxInstallPhase.VERIFYING -> stringResource(R.string.linux_maintenance_verifying)
                state?.phase == LinuxInstallPhase.MAINTAINING -> stringResource(R.string.linux_maintenance_working)
                state?.phase == LinuxInstallPhase.FAILED -> stringResource(R.string.linux_independent_failed, state.error.orEmpty())
                state?.phase == LinuxInstallPhase.CANCELLED -> stringResource(R.string.linux_independent_cancelled)
                installed -> stringResource(if (supported) R.string.linux_independent_open else R.string.linux_independent_unavailable)
                else -> stringResource(R.string.linux_maintenance_inspect)
            }
            DsSettingsRow(title = distro.title, subtitle = subtitle,
                icon = when { installed -> DsRoundedIcons.Terminal; busy -> DsRoundedIcons.Stop; else -> DsRoundedIcons.Download },
                enabled = !backupBusy, showChevron = true,
                onClick = { selected = distro; refresh++ })
        }
        DsSectionHeader(selected.title)
        val inspected = report?.takeIf { it.first == selected }?.second
        diagnosticError?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
        inspected?.let { info ->
            val status = when (info.state) {
                "NOT_INSTALLED" -> stringResource(R.string.linux_maintenance_absent)
                "INSTALLED" -> stringResource(R.string.linux_maintenance_installed)
                "OLD_IMAGE" -> stringResource(R.string.linux_maintenance_old)
                "DAMAGED" -> stringResource(R.string.linux_maintenance_damaged)
                "EXECUTOR_UNAVAILABLE" -> stringResource(R.string.linux_independent_unavailable)
                "IN_USE" -> stringResource(R.string.linux_maintenance_in_use)
                "MAINTENANCE" -> stringResource(R.string.linux_maintenance_working)
                "IN_USE_OR_MAINTENANCE" -> stringResource(R.string.linux_maintenance_occupied)
                "UNCONFIRMED" -> stringResource(R.string.linux_maintenance_unconfirmed)
                "INTERRUPTED" -> stringResource(R.string.linux_maintenance_interrupted)
                else -> info.state
            }
            Text(status, style = AntiGemDesign.typography.rowSubtitle)
            Text(stringResource(R.string.linux_maintenance_image, info.installedImage ?: "—", info.catalogImage),
                style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            info.detail?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
            info.tickets.forEach { Text(it, style = AntiGemDesign.typography.rowSubtitle) }
        }
        val busy = selectedStatus?.phase?.busy == true || backupBusy
        val idle = inspected?.admission == "IDLE" && !busy
        val installed = inspected?.installedImage != null
        val interrupted = inspected?.state == "INTERRUPTED"
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        run {
            actions.add(stringResource(R.string.runtime_host_refresh) to { refresh++ })
            if (busy) {
                if (selectedStatus?.phase?.cancellable == true)
                    actions.add(stringResource(R.string.linux_maintenance_cancel) to { LinuxEnvironmentManager.cancel(selected) })
            } else if (idle && interrupted || !busy && inspected?.admission == "UNCONFIRMED") {
                actions.add(stringResource(R.string.linux_maintenance_recover) to { confirmation = Triple(selected, LinuxMaintenanceOperation.RECOVER, null) })
            } else if (idle && inspected?.state == "NOT_INSTALLED" && canInstall) {
                actions.add(stringResource(R.string.linux_independent_install) to { LinuxEnvironmentManager.start(context, selected) })
            } else if (inspected != null && !interrupted) {
                if (installed && supported && inspected.tickets.isEmpty() &&
                    inspected.state in setOf("INSTALLED", "OLD_IMAGE", "IN_USE")) {
                    actions.add(stringResource(R.string.linux_independent_open) to {
                        LocalTerminalManager.openStandaloneLinuxTerminal(context, selected, checkNotNull(openPolicy))
                        onOpenTerminal()
                    })
                }
                if (idle && inspected.state != "NOT_INSTALLED" && inspected.identity != null) {
                    actions.add(stringResource(R.string.linux_maintenance_repair) to { confirmation = Triple(selected, LinuxMaintenanceOperation.REPAIR, inspected?.identity) })
                    if (canInstall) actions.add(stringResource(R.string.linux_maintenance_reset) to { confirmation = Triple(selected, LinuxMaintenanceOperation.RESET, inspected?.identity) })
                    actions.add(stringResource(R.string.linux_maintenance_delete) to { confirmation = Triple(selected, LinuxMaintenanceOperation.DELETE, inspected?.identity) })
                }
            }
        }
        DsSettingsGroup(actions.size, containerColor = cardBg) { index ->
            val action = actions[index]
            DsSettingsRow(title = action.first, icon = DsRoundedIcons.Terminal, showChevron = false, onClick = action.second)
        }
        confirmation?.let { (distro, operation, identity) ->
            val title = when (operation) {
                LinuxMaintenanceOperation.RESET -> stringResource(R.string.linux_maintenance_reset)
                LinuxMaintenanceOperation.DELETE -> stringResource(R.string.linux_maintenance_delete)
                LinuxMaintenanceOperation.REPAIR -> stringResource(R.string.linux_maintenance_repair)
                LinuxMaintenanceOperation.RECOVER -> stringResource(R.string.linux_maintenance_recover)
                else -> stringResource(R.string.linux_independent_install)
            }
            val destructive = operation == LinuxMaintenanceOperation.RESET || operation == LinuxMaintenanceOperation.DELETE
            val message = stringResource(
                if (destructive) R.string.linux_maintenance_confirm_destructive
                else R.string.linux_maintenance_confirm_safe, distro.title)
            DsConfirmDialog(title = title, message = message, confirmLabel = title,
                dismissLabel = stringResource(R.string.accounts_ui_cancel), destructive = destructive,
                onConfirm = {
                    confirmation = null
                    LinuxEnvironmentManager.maintain(context, distro, operation, expectedIdentity = identity)
                }, onDismiss = { confirmation = null })
        }
        LinuxSystemManagementSettings(cardBg, selected, openPolicy,
            enabled = installed && !busy && !interrupted, onOpenTerminal = onOpenTerminal)
        LinuxEnvironmentBackupSettings(cardBg, selected, inspected,
            maintenanceBusy = selectedStatus?.phase?.busy == true,
            onBusyChanged = { active ->
                backupBusy = active
                if (!active) refresh++
            })
        IndependentLinuxNetworkSettings(cardBg, LinuxTerminalRuntime.entries.filter {
            LinuxEnvironmentManager.installed(context, it)
        })
        RuntimeHostSettings(cardBg)
        if (targets.isNotEmpty()) {
            Text(stringResource(R.string.linux_tool_probe_title),
                style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            DsSettingsGroup(targets.size, containerColor = cardBg) { index ->
                val target = targets[index]
                val (distro, policy) = target
                val backend = if (policy == LinuxExecPolicy.KERNEL_EXEC) "PRoot" else "Crest"
                DsSettingsRow(title = "${distro.title} · $backend",
                    subtitle = stringResource(if (running == target) R.string.linux_tool_probe_running else R.string.linux_tool_probe_start),
                    icon = DsRoundedIcons.Terminal, enabled = running == null, showChevron = false,
                    onClick = {
                        if (running == null) {
                            running = target
                            last = null
                            scope.launch {
                                try {
                                    val runtime = RuntimeEnvironments.independentLinux(context, distro, policy)
                                    last = target to RuntimeToolCompatibility.inspect(runtime)
                                } finally { running = null }
                            }
                        }
                    })
            }
            last?.let { (target, report) ->
                val backend = if (target.second == LinuxExecPolicy.KERNEL_EXEC) "PRoot" else "Crest"
                Text("${target.first.title} · $backend",
                    style = AntiGemDesign.typography.rowSubtitle)
                Text(stringResource(if (report.complete) R.string.linux_tool_probe_complete else R.string.linux_tool_probe_incomplete),
                    style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                report.checks.forEach { (name, result) ->
                    val label = stringResource(when (result) {
                        ToolProbeState.PASSED -> R.string.linux_tool_probe_passed
                        ToolProbeState.FAILED -> R.string.linux_tool_probe_failed
                        ToolProbeState.MISSING -> R.string.linux_tool_probe_missing
                        ToolProbeState.PRESENT -> R.string.linux_tool_probe_present
                        ToolProbeState.SKIPPED -> R.string.linux_tool_probe_skipped
                        ToolProbeState.UNKNOWN -> R.string.linux_tool_probe_unknown
                    })
                    Text("$name · $label", style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DsHintBanner(text = stringResource(R.string.linux_tool_probe_boundary), tone = DsStatusTone.WARNING)
            }
        }
    }
}
