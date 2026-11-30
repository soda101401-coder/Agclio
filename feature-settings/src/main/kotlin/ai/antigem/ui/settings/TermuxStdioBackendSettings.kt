package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.local.TermuxStdioBackends
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

/** Show the actual execution policy, not a selectable legacy Bridge backend. */
@Composable
internal fun TermuxStdioBackendSettings(cardBg: Color) {
    val context = LocalContext.current.applicationContext
    val rust = remember(context) { TermuxStdioBackends.rustSelected(context) }
    val packaged = remember(context) { TermuxStdioBackends.rustPackaged(context) }
    DsSectionHeader(stringResource(R.string.termux_execution_backend))
    DsSettingsGroup(1, containerColor = cardBg) {
        DsSettingsRow(
            title = if (rust) "Rust" else "Android",
            subtitle = stringResource(when {
                !rust -> R.string.termux_backend_default
                !packaged -> R.string.termux_backend_unavailable
                else -> R.string.termux_backend_new_processes
            })
        )
    }
}
