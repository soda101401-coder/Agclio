package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AppBuildConfig
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsRow
import android.content.ClipData
import android.content.ClipboardManager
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
                context.getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText(label, report))
                    ?: return@launch
                AppToastHelper.showToast(context.getString(R.string.agclio_build_diagnostics_copied), ChatToastType.SUCCESS)
            }
        }
    )
}
