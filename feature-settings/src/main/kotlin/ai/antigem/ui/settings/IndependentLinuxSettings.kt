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
    }
}
