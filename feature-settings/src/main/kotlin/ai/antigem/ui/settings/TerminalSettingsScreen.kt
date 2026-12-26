package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.launch

/**
 * Settings → Terminal: self-contained vertical slice backed directly by [AuthPreferences].
 * Keeps only practical session connection settings (Local vs SSH and SSH connection test).
 */
@Composable
internal fun TerminalSettingsScreen(
    authPrefs: AuthPreferences,
    onOpenSshConfig: () -> Unit = {}
) {
    val context = LocalContext.current
    val remoteMode = AuthPreferences.currentRemoteMode
    val coroutineScope = rememberCoroutineScope()

    val sshSettings = authPrefs.sshSettings.collectAsStateWithLifecycle(initialValue = null).value
    val useSshTerminal = sshSettings?.useSshTerminal == true

    var isTestingSsh by remember(sshSettings) { mutableStateOf(false) }
    var sshTestFeedback by remember(sshSettings) { mutableStateOf<Pair<DsStatusTone, String>?>(null) }

    DsSettingsSubPage {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.agclio_terminal_session_section))
            DsGroupedCard {
                Column {
                    if (remoteMode) {
                        DsSettingsRow(
                            title = stringResource(R.string.agclio_terminal_connection_mode),
                            icon = DsRoundedIcons.Terminal,
                            trailingText = "SSH",
                        )
                    } else {
                        DsOptionRow(
                            title = stringResource(R.string.agclio_terminal_connection_mode),
                            icon = DsRoundedIcons.Terminal,
                            options = listOf(
                                false to stringResource(R.string.agclio_terminal_local),
                                true to "SSH"
                            ).map { (v, l) -> DsSegmentOption(v, l) },
                            selected = useSshTerminal,
                            onSelect = { enabled ->
                                if (enabled != useSshTerminal) settingsWriteScope.launch {
                                    authPrefs.setUseSshTerminal(enabled)
                                }
                            }
                        )
                    }
                    DsExpandableContent(expanded = useSshTerminal && !remoteMode) {
                        val config = sshSettings ?: return@DsExpandableContent
                        val target = "${config.host.trim()}:${config.port}"
                        Column {
                            DsInsetDivider()
                            DsSettingsRow(
                                title = stringResource(R.string.agclio_terminal_ssh_configuration),
                                trailingText = "${config.user}@${config.host}:${config.port}",
                                icon = DsRoundedIcons.Server,
                                showChevron = true,
                                onClick = onOpenSshConfig,
                            )
                            DsInsetDivider()
                            DsSettingsRow(
                                title = stringResource(R.string.settings_dialog_test_ssh_connection),
                                icon = DsRoundedIcons.Network,
                                subtitle = if (isTestingSsh) stringResource(R.string.ssh_test_connecting, target) else null,
                                enabled = !isTestingSsh,
                                trailing = if (isTestingSsh) ({ DsActivityIndicator(visible = isTestingSsh) }) else null,
                                onClick = {
                                    isTestingSsh = true
                                    sshTestFeedback = null
                                    coroutineScope.launch {
                                        val res = ai.antigem.data.ssh.SshSessionFactory.testConnection(
                                            host = config.host.trim(),
                                            port = config.port,
                                            user = config.user.trim(),
                                            pass = config.password
                                        )
                                        isTestingSsh = false
                                        val tone = if (res.isSuccess) DsStatusTone.SUCCESS else DsStatusTone.DANGER
                                        val detail = res.exceptionOrNull()?.localizedMessage?.takeIf { it.isNotBlank() }
                                        val message = when {
                                            res.isSuccess -> context.getString(R.string.ssh_test_success, target)
                                            detail != null -> context.getString(R.string.agclio_terminal_ssh_failure_detail, detail)
                                            else -> context.getString(R.string.ssh_test_failure)
                                        }
                                        sshTestFeedback = tone to message
                                    }
                                },
                            )
                        }
                    }
                }
            }
            if (remoteMode) {
                DsSectionFooter(stringResource(R.string.agclio_terminal_remote_inherited))
            } else if (useSshTerminal) {
                sshTestFeedback?.let { (tone, message) ->
                    DsHintBanner(text = message, tone = tone)
                }
            }
        }
    }
}
