package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxInstallPhase
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsActionSheet
import ai.antigem.ui.designsystem.DsActionItem
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun IndependentLinuxSettings(cardBg: Color, onOpenTerminal: () -> Unit) {
    val context = LocalContext.current
    val states by LinuxEnvironmentManager.states.collectAsState()
    val supported = LinuxEnvironmentManager.supported(context)
    val canInstall = LinuxEnvironmentManager.canInstall()
    var selected by remember { mutableStateOf<LinuxTerminalRuntime?>(null) }
    val installed = LinuxTerminalRuntime.entries.filter { LinuxEnvironmentManager.installed(context, it) }
    selected?.let { distro ->
        val state = states[distro]
        val busy = state?.phase == LinuxInstallPhase.DOWNLOADING || state?.phase == LinuxInstallPhase.EXTRACTING
        val present = distro in installed
        DsActionSheet(onDismiss = { selected = null }) { launch ->
            DsSectionHeader(distro.title)
            DsActionItem(text = { Text(stringResource(R.string.linux_independent_open_action)) },
                enabled = present && supported && !busy, onClick = launch {
                    LocalTerminalManager.openStandaloneLinuxTerminal(context, distro)
                    onOpenTerminal()
                })
            if (!present) {
                DsActionItem(text = { Text(stringResource(if (busy) R.string.linux_independent_cancel_action else R.string.linux_independent_install)) },
                    enabled = busy || canInstall, onClick = launch {
                        if (busy) LinuxEnvironmentManager.cancel(distro) else LinuxEnvironmentManager.start(context, distro)
                    })
            }
            state?.error?.let { error ->
                Text(error, modifier = Modifier.padding(SettingsDesign.PageGutter),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    Column(Modifier.padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        Text(stringResource(R.string.linux_independent_detail),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        DsSettingsGroup(2, containerColor = cardBg) { index ->
            when (index) {
                0 -> DsSettingsRow(title = stringResource(R.string.runtime_linux_executor),
                    trailingText = stringResource(if (supported) R.string.runtime_executor_packaged else R.string.runtime_executor_missing))
                1 -> DsSettingsRow(title = stringResource(R.string.runtime_agent_section),
                    trailingText = stringResource(R.string.runtime_linux_not_agent))
            }
        }
        val groups = listOf(
            R.string.runtime_linux_installed to installed,
            R.string.runtime_linux_available to LinuxTerminalRuntime.entries.filterNot { it in installed }
        )
        groups.forEach { (label, distros) ->
            if (distros.isNotEmpty()) {
                DsSectionHeader(stringResource(label))
                DsSettingsGroup(distros.size, containerColor = cardBg) { index ->
                    val distro = distros[index]
                    val state = states[distro]
                    val present = distro in installed
                    val status = when {
                        present -> stringResource(R.string.runtime_linux_installed)
                        state?.phase == LinuxInstallPhase.DOWNLOADING -> stringResource(R.string.runtime_linux_progress, state.percent)
                        state?.phase == LinuxInstallPhase.EXTRACTING -> stringResource(R.string.runtime_linux_extracting)
                        state?.phase == LinuxInstallPhase.FAILED -> stringResource(R.string.runtime_linux_failed)
                        state?.phase == LinuxInstallPhase.CANCELLED -> stringResource(R.string.runtime_linux_cancelled)
                        else -> stringResource(R.string.linux_independent_install)
                    }
                    DsSettingsRow(title = distro.title, subtitle = status,
                        icon = if (present) DsRoundedIcons.Terminal else DsRoundedIcons.Download,
                        showChevron = true, onClick = { selected = distro })
                }
            }
        }
    }
}
