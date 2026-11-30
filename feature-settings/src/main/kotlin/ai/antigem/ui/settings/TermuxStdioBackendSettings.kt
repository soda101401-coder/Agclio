package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsRadioButton

import ai.antigem.ui.designsystem.DsLoadingRow


import ai.antigem.core.resources.R
import ai.antigem.data.local.TermuxStdioBackends
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun TermuxStdioBackendSettings(prefs: AuthPreferences, cardBg: Color, enabled: Boolean,
    onBackendChanged: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val packaged = remember(context) { TermuxStdioBackends.rustPackaged(context) }
    var rustSelected by remember(prefs) { mutableStateOf(prefs.useRustStdioSync()) }
    var checking by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }

    DsSectionHeader(stringResource(R.string.termux_execution_backend))
    Column(Modifier.selectableGroup()) {
        DsSettingsGroup(2, containerColor = cardBg) { index ->
            val rust = index == 1
            val selected = rust == rustSelected
            val canSelect = enabled && !checking && (!rust || packaged)
            val title = if (rust) "Rust" else "Go"
            val subtitle = stringResource(when {
                !rust -> R.string.termux_backend_default
                checking -> R.string.termux_backend_checking
                !packaged -> R.string.termux_backend_unavailable
                else -> R.string.termux_backend_new_processes
            })
            DsSettingsRow(
                title = title,
                subtitle = subtitle,
                enabled = canSelect,
                modifier = Modifier.selectable(selected, canSelect, Role.RadioButton) {
                    if (!selected) {
                        failure = null
                        checking = true
                        scope.launch {
                            try {
                                if (rust) withContext(Dispatchers.IO) { TermuxStdioBackends.checkRust(context) }
                                // Backend selection changes the owner of native OpenCode.
                                // Reuse the existing stop-before-commit/reopen transaction.
                                LocalServerManager.applyLocalRuntimeSelection { prefs.setUseRustStdio(rust) }
                                rustSelected = prefs.useRustStdioSync()
                                onBackendChanged()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                failure = error.message?.take(512).orEmpty()
                                rustSelected = prefs.useRustStdioSync()
                            } finally {
                                checking = false
                            }
                        }
                    }
                },
                trailing = { DsRadioButton(selected = selected, onClick = null, enabled = canSelect) }
            )
        }
        if (checking) DsLoadingRow(stringResource(R.string.termux_backend_checking))
        failure?.let { error ->
            DsHintBanner(
                text = error.ifBlank { stringResource(R.string.termux_backend_check_failed) },
                icon = DsRoundedIcons.Warning,
                tone = DsStatusTone.WARNING
            )
        }
    }
}
