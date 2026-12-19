package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxExecPolicy
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeToolCompatibility
import ai.antigem.data.local.RuntimeToolReport
import ai.antigem.data.local.ToolProbeState
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.launch

@Composable
internal fun IndependentLinuxDiagnostics(
    cardBg: Color,
    selected: LinuxTerminalRuntime,
    busy: Boolean,
    report: LinuxEnvironmentManager.EnvironmentReport?,
    ticketDiagnostics: List<String>?
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var expanded by remember(selected) { mutableStateOf(false) }
    var running by remember(selected) { mutableStateOf<LinuxExecPolicy?>(null) }
    var result by remember(selected) { mutableStateOf<Pair<LinuxExecPolicy, RuntimeToolReport>?>(null) }
    DsDisclosureHeader(
        title = stringResource(R.string.linux_settings_diagnostics),
        expanded = expanded,
        onToggle = { expanded = !expanded }
    )
    DsExpandableContent(expanded = expanded) {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            val style = AgclioDesign.typography.rowSubtitle
            val secondary = MaterialTheme.colorScheme.onSurfaceVariant
            report?.let { info ->
                Text(
                    stringResource(R.string.linux_maintenance_image, info.installedImage ?: "—", info.catalogImage),
                    style = style
                )
                (ticketDiagnostics ?: info.tickets).forEach { Text(it, style = style) }
            }
            val policies = if (!busy && LinuxEnvironmentManager.installed(context, selected)) {
                LinuxExecPolicy.entries.filter { LinuxEnvironmentManager.canExecute(context, it) }
            } else emptyList()
            if (policies.isNotEmpty()) {
                Text(stringResource(R.string.linux_tool_probe_title), style = style, color = secondary)
                DsSettingsGroup(policies.size, containerColor = cardBg) { index ->
                    val policy = policies[index]
                    DsSettingsRow(
                        title = probeBackendLabel(policy),
                        subtitle = stringResource(
                            if (running == policy) R.string.linux_tool_probe_running else R.string.linux_tool_probe_start
                        ),
                        icon = DsRoundedIcons.Terminal,
                        enabled = running == null,
                        showChevron = false,
                        onClick = {
                            if (running == null) {
                                running = policy
                                result = null
                                scope.launch {
                                    try {
                                        val runtime = RuntimeEnvironments.independentLinux(context, selected, policy)
                                        result = policy to RuntimeToolCompatibility.inspect(runtime)
                                    } finally {
                                        running = null
                                    }
                                }
                            }
                        }
                    )
                }
                result?.let { (policy, inspection) ->
                    Text("${selected.title} · ${probeBackendLabel(policy)}", style = style)
                    Text(
                        stringResource(if (inspection.complete) R.string.linux_tool_probe_complete else R.string.linux_tool_probe_incomplete),
                        style = style,
                        color = secondary
                    )
                    inspection.checks.forEach { (name, state) ->
                        val label = stringResource(when (state) {
                            ToolProbeState.PASSED -> R.string.linux_tool_probe_passed
                            ToolProbeState.FAILED -> R.string.linux_tool_probe_failed
                            ToolProbeState.MISSING -> R.string.linux_tool_probe_missing
                            ToolProbeState.PRESENT -> R.string.linux_tool_probe_present
                            ToolProbeState.SKIPPED -> R.string.linux_tool_probe_skipped
                            ToolProbeState.UNKNOWN -> R.string.linux_tool_probe_unknown
                        })
                        Text("$name · $label", style = style, color = secondary)
                    }
                }
            }
        }
    }
}

@Composable
private fun probeBackendLabel(policy: LinuxExecPolicy): String = when (policy) {
    LinuxExecPolicy.KERNEL_EXEC -> "PRoot"
    LinuxExecPolicy.BURROW -> stringResource(R.string.linux_executor_burrow_experimental)
    LinuxExecPolicy.ROOT -> stringResource(R.string.linux_executor_root_title)
    LinuxExecPolicy.DEFAULT -> "Crest"
}
