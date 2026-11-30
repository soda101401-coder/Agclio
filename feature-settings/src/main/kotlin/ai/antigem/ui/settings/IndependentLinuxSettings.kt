package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsStatusTone

import ai.antigem.ui.designsystem.DsHintBanner

import ai.antigem.theme.AntiGemDesign

import ai.antigem.core.resources.R
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxExecPolicy
import ai.antigem.data.local.LinuxInstallPhase
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeToolCompatibility
import ai.antigem.data.local.RuntimeToolReport
import ai.antigem.data.local.ToolProbeState
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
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
    var running by remember { mutableStateOf<Pair<LinuxTerminalRuntime, LinuxExecPolicy>?>(null) }
    var last by remember { mutableStateOf<Pair<Pair<LinuxTerminalRuntime, LinuxExecPolicy>, RuntimeToolReport>?>(null) }
    val targets = LinuxTerminalRuntime.entries.filter { LinuxEnvironmentManager.installed(context, it) &&
        states[it]?.phase !in setOf(LinuxInstallPhase.DOWNLOADING, LinuxInstallPhase.EXTRACTING) }.flatMap { distro ->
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
            val busy = state?.phase == LinuxInstallPhase.DOWNLOADING || state?.phase == LinuxInstallPhase.EXTRACTING
            val subtitle = when {
                installed -> stringResource(if (supported) R.string.linux_independent_open else R.string.linux_independent_unavailable) +
                    (if (openPolicy == LinuxExecPolicy.KERNEL_EXEC) " · PRoot" else "")
                state?.phase == LinuxInstallPhase.DOWNLOADING -> stringResource(R.string.linux_independent_downloading, state.percent)
                state?.phase == LinuxInstallPhase.EXTRACTING -> stringResource(R.string.linux_independent_extracting)
                state?.phase == LinuxInstallPhase.FAILED -> stringResource(R.string.linux_independent_failed, state.error.orEmpty())
                state?.phase == LinuxInstallPhase.CANCELLED -> stringResource(R.string.linux_independent_cancelled)
                else -> stringResource(R.string.linux_independent_install)
            }
            DsSettingsRow(title = distro.title, subtitle = subtitle,
                icon = when { installed -> DsRoundedIcons.Terminal; busy -> DsRoundedIcons.Stop; else -> DsRoundedIcons.Download },
                enabled = if (installed) supported else busy || canInstall, showChevron = (installed && supported) || (!installed && !busy),
                onClick = {
                    when {
                        installed -> {
                            LocalTerminalManager.openStandaloneLinuxTerminal(context, distro, checkNotNull(openPolicy))
                            onOpenTerminal()
                        }
                        busy -> LinuxEnvironmentManager.cancel(distro)
                        else -> LinuxEnvironmentManager.start(context, distro)
                    }
                })
        }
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
