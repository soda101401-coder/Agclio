package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.local.FixedTermuxArchive
import com.agclio.data.local.LocalEnvironmentManager
import com.agclio.data.local.LocalTerminalManager
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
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
    var failureMessage by remember { mutableStateOf<Int?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !importing && !installed && supported) {
            importing = true
            failureMessage = null
            scope.launch {
                try {
                    FixedTermuxArchive.install(context, uri)
                    installed = LocalEnvironmentManager.isTermuxInstalled(context)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: FixedTermuxArchive.StartupCheckFailed) {
                    failureMessage = if (failure.cleanupUnconfirmed) R.string.fixed_termux_cleanup_unconfirmed
                    else R.string.fixed_termux_startup_failed
                } catch (_: Exception) {
                    failureMessage = R.string.fixed_termux_failed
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
                else -> failureMessage ?: R.string.fixed_termux_description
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
