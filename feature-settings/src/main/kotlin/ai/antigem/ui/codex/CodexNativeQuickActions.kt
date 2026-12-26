package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.navigation.AppRoute
import ai.antigem.navigation.LocalAppNavigator
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.settings.SettingsSection
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun CodexNativeQuickActions(runtime: RuntimeEnvironment, enabled: Boolean) {
    val navigator = LocalAppNavigator.current
    val context = LocalContext.current
    val project by IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    fun resolve(path: String?): String? = path?.removePrefix("file://")?.takeIf { it.isNotBlank() }?.let {
        RuntimeEnvironments.projectPathForRuntime(context, runtime, it)
    }?.takeIf { it.startsWith("/") && it != "/" && it.none { ch -> ch.isISOControl() } }
    val target = resolve(project?.path)
    var confirm by remember(runtime.id, target, enabled) { mutableStateOf(false) }
    SettingsSection(title = stringResource(R.string.codex_native_extras_cli_quick_actions)) {
        DsSettingsGroup(2, dividerStartIndent = 54.dp) { index ->
            if (index == 0) {
                DsSettingsRow(
                    title = stringResource(R.string.codex_native_extras_run_review_title),
                    subtitle = target ?: stringResource(R.string.codex_native_extras_run_review_subtitle),
                    icon = DsRoundedIcons.Terminal,
                    showChevron = true,
                    enabled = enabled && target != null,
                    onClick = { confirm = true },
                )
            } else {
                DsSettingsRow(
                    title = stringResource(R.string.codex_native_extras_open_web_console),
                    subtitle = stringResource(R.string.codex_native_extras_open_web_console_subtitle),
                    icon = DsRoundedIcons.External,
                    showChevron = true,
                    onClick = { openAgentSignInBrowser(context, "https://chatgpt.com/codex") },
                )
            }
        }
    }
    if (confirm && target != null && enabled) DsConfirmDialog(
        title = stringResource(R.string.codex_native_extras_run_review_title),
        message = stringResource(R.string.codex_native_extras_review_confirm, target),
        confirmLabel = stringResource(R.string.codex_native_extras_review_session_title),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onDismiss = { confirm = false },
        onConfirm = {
            confirm = false
            if (!AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(context).id == runtime.id &&
                resolve(IdeDaemonManager.activeProject.value?.path) == target) {
                LocalTerminalManager.createNewSession(
                    context = context.applicationContext,
                    workingDir = target,
                    initialCommand = "codex review --uncommitted",
                    sessionTitle = context.getString(R.string.codex_native_extras_review_session_title),
                )
                navigator.navigateTo(AppRoute.Terminal)
            }
        },
    )
}
