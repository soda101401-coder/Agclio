package com.agclio.ui.settings

import com.agclio.ui.components.copyPlainTextToClipboard

import com.agclio.core.resources.R
import com.agclio.data.local.LinuxEnvironmentManager
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AppBuildConfig
import com.agclio.data.preferences.AuthPreferences
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Only build provenance and typed local Linux status, evaluated on this explicit copy action. */
@Composable
internal fun CopyBuildDiagnosticsRow() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val label = stringResource(R.string.agclio_copy_build_diagnostics)
    DsSettingsRow(
        title = label,
        subtitle = stringResource(R.string.agclio_copy_build_diagnostics_hint),
        icon = DsRoundedIcons.Copy,
        onClick = {
            scope.launch {
                val report = withContext(Dispatchers.IO) {
                    val selected = AuthPreferences.getInstance(context).getEnvironmentTypeSync()
                    val distro = RuntimeEnvironments.independentDistro(selected)
                    formatBuildDiagnostic(
                        versionName = AppBuildConfig.versionName,
                        versionCode = AppBuildConfig.versionCode,
                        sourceCommit = AppBuildConfig.sourceCommit,
                        executor = distro?.let { LinuxEnvironmentManager.executorPreference(context, it) },
                        phase = distro?.let { LinuxEnvironmentManager.states.value[it]?.phase },
                    )
                }
                copyPlainTextToClipboard(context, label, report, context.getString(R.string.agclio_build_diagnostics_copied))
            }
        }
    )
}
