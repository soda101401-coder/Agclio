package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.local.FixedTermuxArchive
import ai.antigem.data.local.LocalEnvironmentManager
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun FixedTermuxTerminalSettings(cardBg: Color, onOpenTerminal: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val supported = FixedTermuxArchive.supported(context)
    var installed by remember { mutableStateOf(LocalEnvironmentManager.isTermuxInstalled(context)) }
    var importing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !importing && !installed && supported) {
            importing = true
            failed = false
            scope.launch {
                try {
                    FixedTermuxArchive.install(context, uri)
                    installed = LocalEnvironmentManager.isTermuxInstalled(context)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failed = true
                } finally {
                    importing = false
                }
            }
        }
    }
    DsSectionHeader(stringResource(R.string.fixed_termux_title))
    DsSettingsGroup(1, containerColor = cardBg) {
        DsSettingsRow(
            title = stringResource(if (installed) R.string.fixed_termux_open else R.string.fixed_termux_import),
            subtitle = stringResource(when {
                !supported -> R.string.fixed_termux_unsupported
                importing -> R.string.fixed_termux_importing
                failed -> R.string.fixed_termux_failed
                else -> R.string.fixed_termux_description
            }),
            icon = DsRoundedIcons.Download,
            enabled = supported && !importing,
            onClick = {
                if (installed) {
                    LocalTerminalManager.openTermuxTerminal(context)
                    onOpenTerminal()
                } else picker.launch(arrayOf("application/zip", "application/octet-stream"))
            },
        )
    }
}
