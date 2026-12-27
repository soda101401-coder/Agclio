package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.data.ssh.SshSessionFactory
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPasswordFormFieldRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsSegmentOption

@Composable
internal fun ServersSshPage(
    coroutineScope: CoroutineScope,
    cardBg: Color,
    subtle: Color,
    sshHost: String,
    onSshHostChange: (String) -> Unit,
    sshPort: String,
    onSshPortChange: (String) -> Unit,
    sshUser: String,
    onSshUserChange: (String) -> Unit,
    sshPass: String,
    onSshPassChange: (String) -> Unit,
    sshKey: String,
    onSshKeyChange: (String) -> Unit,
    sshPassphrase: String,
    onSshPassphraseChange: (String) -> Unit,
    sshTestStatus: Pair<Boolean?, String>?,
    onSshTestStatusChange: (Pair<Boolean?, String>?) -> Unit,
    isTestingSsh: Boolean,
    onIsTestingSshChange: (Boolean) -> Unit,
    onPickKeyFile: () -> Unit,
    onClearSaveFeedback: () -> Unit
) {
    val context = LocalContext.current
    // ----- SSH -----
    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.padding(AgclioDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(DsRoundedIcons.Terminal, null, tint = subtle, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.servers_settings_screen_ssh_access), style = AgclioDesign.typography.rowTitle)
                }
            }
            Column(modifier = Modifier.fillMaxWidth()) {
                DsFormFieldRow(
                    label = stringResource(R.string.servers_settings_screen_ssh_host),
                    value = sshHost,
                    onValueChange = { onSshHostChange(it); onSshTestStatusChange(null); onClearSaveFeedback() },
                    placeholder = stringResource(R.string.servers_settings_screen_server_host_or_ip),
                    isUrl = true,
                    imeAction = ImeAction.Next,
                    required = true
                )
                DsFormFieldRow(
                    label = stringResource(R.string.cloud_preview_port),
                    value = sshPort,
                    onValueChange = { onSshPortChange(it); onSshTestStatusChange(null); onClearSaveFeedback() },
                    placeholder = "22",
                    digitsOnly = true,
                    maxLength = 5,
                    imeAction = ImeAction.Next
                )
                DsFormFieldRow(
                    label = stringResource(R.string.servers_settings_screen_user),
                    value = sshUser,
                    onValueChange = { onSshUserChange(it); onSshTestStatusChange(null); onClearSaveFeedback() },
                    placeholder = stringResource(R.string.servers_settings_screen_not_root_if_you_can_avoid_it),
                    imeAction = ImeAction.Done,
                    required = true,
                    showDivider = false
                )
            }
            var authTab by remember(sshKey.isNotBlank()) { mutableStateOf(if (sshKey.isNotBlank()) "key" else "password") }
            Text(stringResource(R.string.agclio_server_subpage_auth_credentials), style = AgclioDesign.typography.rowTitle)
            DsAdaptiveSlidingSelector(
                options = listOf(
                    DsSegmentOption("password", stringResource(R.string.agclio_server_subpage_password)),
                    DsSegmentOption("key", stringResource(R.string.agclio_server_subpage_private_key))
                ),
                selected = authTab,
                onSelect = { authTab = it }
            )
            DsSegmentedContent(
                selected = authTab,
                indexOf = { if (it == "password") 0 else 1 },
                modifier = Modifier.fillMaxWidth(),
                label = "servers_ssh_auth_tab"
            ) { selectedAuthTab ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (selectedAuthTab == "password") {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            DsPasswordFormFieldRow(
                                label = stringResource(R.string.servers_settings_screen_password_optional_when_a_key_is_set),
                                value = sshPass,
                                onValueChange = { onSshPassChange(it); onSshTestStatusChange(null); onClearSaveFeedback() },
                                showDescription = stringResource(R.string.agclio_server_subpage_show_password),
                                hideDescription = stringResource(R.string.agclio_server_subpage_hide_password),
                                imeAction = ImeAction.Done,
                                showDivider = false
                            )
                        }
                        if (sshKey.isNotBlank()) {
                            var confirmRemoveKey by remember { mutableStateOf(false) }
                            Hint(stringResource(R.string.agclio_server_subpage_saved_key))
                            DsDangerRow(
                                label = stringResource(R.string.agclio_server_subpage_remove_key),
                                icon = DsRoundedIcons.Delete,
                                standalone = false,
                                onClick = { confirmRemoveKey = true }
                            )
                            if (confirmRemoveKey) {
                                DsConfirmDialog(
                                    title = stringResource(R.string.agclio_server_subpage_remove_saved_key),
                                    message = stringResource(R.string.agclio_server_subpage_remove_saved_key_warning),
                                    confirmLabel = stringResource(R.string.agclio_server_subpage_remove),
                                    dismissLabel = stringResource(R.string.accounts_ui_cancel),
                                    destructive = true,
                                    onDismiss = { confirmRemoveKey = false },
                                    onConfirm = {
                                        confirmRemoveKey = false
                                        onSshKeyChange(""); onSshPassphraseChange(""); onSshTestStatusChange(null); onClearSaveFeedback()
                                    }
                                )
                            }
                        }
                    } else {
                        DsTextField(
                            value = sshKey,
                            onValueChange = { onSshKeyChange(it); onSshTestStatusChange(null); onClearSaveFeedback() },
                            label = stringResource(R.string.servers_settings_screen_private_key_recommended),
                            placeholder = "-----BEGIN OPENSSH PRIVATE KEY-----",
                            singleLine = false,
                            minLines = 3,
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsJoinedActionPair(
                            first = DsAction(
                                label = stringResource(R.string.servers_settings_screen_choose_key_file),
                                leadingIcon = DsRoundedIcons.Folder,
                                onClick = onPickKeyFile
                            ),
                            second = DsAction(
                                label = stringResource(R.string.servers_settings_screen_paste_key),
                                leadingIcon = DsRoundedIcons.Paste,
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                    val text = cm?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                                    if (SshSessionFactory.looksLikePrivateKey(text)) { onSshKeyChange(text.trim()); onClearSaveFeedback() }
                                    else AppToastHelper.showToast(context.getString(R.string.settings_no_private_key), ChatToastType.ERROR)
                                }
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (sshKey.isNotBlank()) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                DsPasswordFormFieldRow(
                                    label = stringResource(R.string.servers_settings_screen_key_passphrase_if_it_has_one),
                                    value = sshPassphrase,
                                    onValueChange = { onSshPassphraseChange(it); onClearSaveFeedback() },
                                    showDescription = stringResource(R.string.agclio_server_subpage_show_passphrase),
                                    hideDescription = stringResource(R.string.agclio_server_subpage_hide_passphrase),
                                    imeAction = ImeAction.Done,
                                    showDivider = false
                                )
                            }
                        }
                    }
                }
            }
        }
        DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
        DsSettingsRow(
            title = stringResource(R.string.servers_settings_screen_test_ssh),
            subtitle = if (isTestingSsh) stringResource(R.string.settings_dialog_testing) else null,
            icon = DsRoundedIcons.Gauge,
            showChevron = true,
            enabled = !isTestingSsh,
            onClick = {
                val host = sshHost.trim()
                if (host.isBlank() || sshUser.isBlank()) {
                    onSshTestStatusChange(false to context.getString(R.string.ssh_test_missing_host_user))
                    return@DsSettingsRow
                }
                onIsTestingSshChange(true)
                onSshTestStatusChange(null to context.getString(R.string.ssh_test_connecting, host))
                val prevKey = AuthPreferences.currentSshPrivateKey
                val prevPass = AuthPreferences.currentSshKeyPassphrase
                AuthPreferences.currentSshPrivateKey = sshKey.trim()
                AuthPreferences.currentSshKeyPassphrase = sshPassphrase
                coroutineScope.launch {
                    val res = RemoteServerManager.testSsh(host, sshPort.toIntOrNull() ?: 22, sshUser.trim(), sshPass)
                    AuthPreferences.currentSshPrivateKey = prevKey
                    AuthPreferences.currentSshKeyPassphrase = prevPass
                    onIsTestingSshChange(false)
                    onSshTestStatusChange(res.fold(
                        { true to context.getString(R.string.ssh_test_success, it.replace('\n', ' ')) },
                        { false to (it.message ?: context.getString(R.string.ssh_test_failure)) }
                    ))
                }
            },
        )
        DsInsetDivider()
        var confirmForgetHostKey by remember { mutableStateOf(false) }
        DsDangerRow(
            label = stringResource(R.string.servers_settings_screen_forget_host_key),
            icon = DsRoundedIcons.Delete,
            standalone = false,
            onClick = { confirmForgetHostKey = true },
        )
        if (confirmForgetHostKey) {
            DsConfirmDialog(
                title = stringResource(R.string.servers_settings_screen_forget_host_key),
                message = stringResource(R.string.agclio_server_subpage_forget_warning),
                confirmLabel = stringResource(R.string.agclio_server_subpage_forget),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                destructive = true,
                onDismiss = { confirmForgetHostKey = false },
                onConfirm = {
                    confirmForgetHostKey = false
                    SshSessionFactory.forgetHostKey(sshHost.trim(), sshPort.toIntOrNull() ?: 22)
                    AppToastHelper.showToast(context.getString(R.string.settings_host_key_forgotten), ChatToastType.SUCCESS, longDuration = true)
                }
            )
        }
    }
    sshTestStatus?.let {
        if (it.first == null) DsLoadingRow(label = it.second)
        else DsHintBanner(text = it.second, tone = if (it.first == true) DsStatusTone.SUCCESS else DsStatusTone.DANGER)
    }
}

@Composable
internal fun ServersProxyPage(
    cardBg: Color,
    subtle: Color,
    edgeName: String,
    onEdgeNameChange: (String) -> Unit,
    edgeValue: String,
    onEdgeValueChange: (String) -> Unit,
    onClearSaveFeedback: () -> Unit
) {
    val context = LocalContext.current
    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.padding(AgclioDesign.spacing.lg), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(DsRoundedIcons.Security, null, tint = subtle, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.servers_settings_screen_proxy_access_header_second_layer), style = AgclioDesign.typography.rowTitle)
                }
            }
            Column(modifier = Modifier.fillMaxWidth()) {
                DsFormFieldRow(
                    label = stringResource(R.string.servers_settings_screen_header_name),
                    value = edgeName,
                    onValueChange = { onEdgeNameChange(it.trim()); onClearSaveFeedback() },
                    placeholder = stringResource(R.string.agclio_server_subpage_header_hint),
                    imeAction = ImeAction.Next
                )
                DsPasswordFormFieldRow(
                    label = stringResource(R.string.servers_settings_screen_header_value_secret),
                    value = edgeValue,
                    onValueChange = { onEdgeValueChange(it.trim()); onClearSaveFeedback() },
                    showDescription = stringResource(R.string.agclio_server_subpage_show_key),
                    hideDescription = stringResource(R.string.agclio_server_subpage_hide_key),
                    supportingText = stringResource(R.string.servers_settings_screen_empty_off),
                    imeAction = ImeAction.Done,
                    showDivider = false
                )
            }
        }
        DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
        DsSettingsRow(
            title = stringResource(R.string.servers_settings_screen_generate),
            icon = DsRoundedIcons.RouteSwitch,
            showChevron = true,
            onClick = { onEdgeValueChange(AuthPreferences.generateEdgeHeaderValue()); onClearSaveFeedback() },
        )
        DsInsetDivider()
        DsSettingsRow(
            title = stringResource(R.string.servers_settings_screen_copy_nginx_rule),
            icon = DsRoundedIcons.Copy,
            showChevron = true,
            enabled = edgeValue.isNotBlank(),
            onClick = {
                val nginxVar = "http_" + edgeName.trim().lowercase().replace('-', '_')
                val snippet = "map \$$nginxVar \$antigem_key_ok { default 0; \"${edgeValue.trim()}\" 1; }\n\n" +
                    "# put this in every server { } block of the bridge and of the hub:\nif (\$antigem_key_ok = 0) { return 444; }"
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("nginx rule", snippet))
                AppToastHelper.showToast(context.getString(R.string.settings_nginx_rule_copied), ChatToastType.SUCCESS)
            },
        )
    }
}
