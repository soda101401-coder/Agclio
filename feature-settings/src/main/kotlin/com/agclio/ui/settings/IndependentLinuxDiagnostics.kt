package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.local.LinuxEnvironmentManager
import com.agclio.data.local.LinuxExecPolicy
import com.agclio.data.local.LinuxTerminalRuntime
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RuntimeToolCompatibility
import com.agclio.data.local.RuntimeToolReport
import com.agclio.data.local.ToolProbeState
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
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
    var showDiagnostics by remember(selected) { mutableStateOf(false) }
    var running by remember(selected) { mutableStateOf<LinuxExecPolicy?>(null) }
    var result by remember(selected) { mutableStateOf<Pair<LinuxExecPolicy, RuntimeToolReport>?>(null) }
    val title = stringResource(R.string.linux_settings_diagnostics)

    DsSettingsGroup(1, containerColor = cardBg) {
        DsSettingsRow(
            title = title,
            showChevron = true,
            onClick = { showDiagnostics = true }
        )
    }
    if (showDiagnostics) {
        SettingsSheet(title = title, onDismiss = { showDiagnostics = false }) {
            report?.let { info ->
                DsSectionFooter(
                    stringResource(R.string.linux_maintenance_image, info.installedImage ?: "—", info.catalogImage)
                )
                (ticketDiagnostics ?: info.tickets).forEach { DsSectionFooter(it) }
            }
            val policies by androidx.compose.runtime.produceState<List<LinuxExecPolicy>>(
                initialValue = emptyList(),
                key1 = context,
                key2 = selected,
                key3 = busy,
            ) {
                value = if (busy) {
                    emptyList()
                } else {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        if (LinuxEnvironmentManager.installed(context, selected)) {
                            LinuxExecPolicy.selectable.filter { LinuxEnvironmentManager.canExecute(context, it) }
                        } else emptyList()
                    }
                }
            }
            if (policies.isNotEmpty()) {
                DsSectionHeader(title = stringResource(R.string.linux_tool_probe_title))
                policies.forEachIndexed { index, policy ->
                    if (index > 0) com.agclio.ui.designsystem.DsInsetDivider(startIndent = 54.dp)
                    DsSettingsRow(
                        title = probeBackendLabel(policy),
                        subtitle = stringResource(
                            if (running == policy) R.string.linux_tool_probe_running else R.string.linux_tool_probe_start
                        ),
                        icon = DsRoundedIcons.Terminal,
                        enabled = running == null,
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
                    DsSectionHeader(title = "${selected.title} · ${probeBackendLabel(policy)}")
                    val entries = inspection.checks.entries.toList()
                    entries.forEachIndexed { index, (name, state) ->
                        if (index > 0) com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                        val label = stringResource(when (state) {
                            ToolProbeState.PASSED -> R.string.linux_tool_probe_passed
                            ToolProbeState.FAILED -> R.string.linux_tool_probe_failed
                            ToolProbeState.MISSING -> R.string.linux_tool_probe_missing
                            ToolProbeState.PRESENT -> R.string.linux_tool_probe_present
                            ToolProbeState.SKIPPED -> R.string.linux_tool_probe_skipped
                            ToolProbeState.UNKNOWN -> R.string.linux_tool_probe_unknown
                        })
                        DsSettingsRow(
                            title = if (name == "native-runner-guest-contract") {
                                stringResource(R.string.linux_native_runner_preview_title)
                            } else name,
                            trailingText = label
                        )
                    }
                    DsSectionFooter(stringResource(R.string.linux_native_runner_preview_scope))
                    DsSectionFooter(
                        stringResource(if (inspection.complete) R.string.linux_tool_probe_complete else R.string.linux_tool_probe_incomplete)
                    )
                }
            }
        }
    }
}

@Composable
private fun probeBackendLabel(policy: LinuxExecPolicy): String = when (policy) {
    LinuxExecPolicy.AGCLIO_RT -> "Agclio-RT"
    LinuxExecPolicy.BURROW -> stringResource(R.string.linux_executor_burrow_experimental)
    LinuxExecPolicy.ROOT -> stringResource(R.string.linux_executor_root_title)
    LinuxExecPolicy.DEFAULT -> "Crest"
}
