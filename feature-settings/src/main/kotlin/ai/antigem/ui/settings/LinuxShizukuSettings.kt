package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.adb.LinuxShizukuBridge
import ai.antigem.data.adb.ShizukuAutomation
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.unit.dp
import ai.antigem.ui.components.openExternalUrl

@Composable
internal fun LinuxShizukuSettings(cardBg: Color) {
    val context = LocalContext.current
    val enabled by LinuxShizukuBridge.enabled.collectAsStateWithLifecycle()
    val ready by LinuxShizukuBridge.ready.collectAsStateWithLifecycle()
    val status by LinuxShizukuBridge.status.collectAsStateWithLifecycle()
    val failed by LinuxShizukuBridge.unavailable.collectAsStateWithLifecycle()
    var confirming by remember { mutableStateOf(false) }
    var actionFailed by remember(status) { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        LinuxShizukuBridge.refresh()
        onPauseOrDispose { }
    }
    val authorize = status == ShizukuAutomation.Status.UNAUTHORIZED
    val needsManager = status != ShizukuAutomation.Status.READY && !authorize
    val summary = when {
        !enabled -> R.string.linux_shell_summary
        failed -> R.string.linux_shell_failed
        ready -> R.string.linux_shell_ready
        else -> when (status) {
            ShizukuAutomation.Status.STOPPED -> R.string.linux_shell_stopped
            ShizukuAutomation.Status.UNAUTHORIZED -> R.string.linux_shell_unauthorized
            ShizukuAutomation.Status.WRONG_UID -> R.string.linux_shell_wrong_uid
            ShizukuAutomation.Status.OLD -> R.string.linux_shell_old
            ShizukuAutomation.Status.READY -> R.string.linux_shell_starting
        }
    }
    DsSettingsGroup(if (enabled && (authorize || needsManager)) 2 else 1, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
        if (index == 0) {
            DsSettingsRow(
                title = stringResource(R.string.linux_shell_title),
                icon = DsRoundedIcons.Terminal,
                subtitle = stringResource(summary),
                trailing = {
                    DsSwitch(enabled, { if (it) confirming = true else {
                        actionFailed = false
                        LinuxShizukuBridge.setEnabled(false)
                    } })
                }
            )
        } else {
            DsSettingsRow(
                title = stringResource(if (authorize) R.string.linux_shell_authorize else R.string.linux_shell_manager),
                icon = DsRoundedIcons.Security,
                showChevron = true,
                onClick = {
                    actionFailed = if (authorize) ShizukuAutomation.requestPermission().isFailure
                    else runCatching {
                        val launchIntent = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                        if (launchIntent != null) {
                            context.startActivity(launchIntent)
                        } else {
                            openExternalUrl(context, "https://shizuku.rikka.app/download/").getOrThrow()
                        }
                    }.isFailure
                }
            )
        }
    }
    if (actionFailed) DsHintBanner(text = stringResource(R.string.linux_shell_action_failed), tone = DsStatusTone.WARNING)
    if (enabled) SettingsSectionFooter(stringResource(R.string.linux_shell_hint))
    if (confirming) DsConfirmDialog(
        title = stringResource(R.string.linux_shell_title),
        message = stringResource(R.string.linux_shell_consent),
        confirmLabel = stringResource(R.string.linux_shell_enable),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = {
            confirming = false
            LinuxShizukuBridge.setEnabled(true)
            if (authorize) actionFailed = ShizukuAutomation.requestPermission().isFailure
        },
        onDismiss = { confirming = false }
    )
}
