package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTextLogPanel
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

@Composable
internal fun ServersUnsavedDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    DsConfirmDialog(
        title = stringResource(R.string.servers_settings_screen_unsaved_server_settings),
        message = stringResource(R.string.servers_settings_screen_you_have_unsaved_changes_in_the_server),
        confirmLabel = stringResource(R.string.git_source_control_view_discard_changes),
        dismissLabel = stringResource(R.string.servers_settings_screen_keep_editing),
        destructive = true,
        onConfirm = onConfirm,
        onDismiss = onDismiss
    )
}

@Composable
internal fun ServersRestartDialog(
    remote: Boolean,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    DsConfirmDialog(
        title = stringResource(R.string.servers_settings_screen_reopen_agclio),
        message = if (remote) stringResource(R.string.servers_settings_screen_settings_saved_reopening_the_app_connects_over)
        else stringResource(R.string.servers_settings_screen_settings_saved_reopening_the_app_restarts_the),
        confirmLabel = stringResource(R.string.servers_settings_screen_reopen_now),
        dismissLabel = stringResource(R.string.bridge_ui_later),
        onConfirm = {
            onDismiss()
            val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            if (intent != null) {
                context.startActivity(Intent.makeRestartActivityTask(intent.component))
                Runtime.getRuntime().exit(0)
            }
        },
        onDismiss = onDismiss
    )
}

@Composable
internal fun ServersProfileMenuSubPage(
    authPrefs: AuthPreferences,
    profileTick: Int,
    remote: Boolean,
    cardBg: Color,
    onBack: () -> Unit,
    onUpdateProfile: (JSONObject) -> Unit,
    onDeleteProfile: (Pair<Boolean, String>) -> Unit,
    onSelectProfile: (Boolean, JSONObject) -> Unit
) {
    val list = remember(profileTick) { authPrefs.listProfiles(true) + authPrefs.listProfiles(false) }
    SettingsSubPage(
        title = stringResource(R.string.agclio_ui_saved_profiles),
        onBack = onBack
    ) {
        if (list.isEmpty()) {
            DsEmptyState(icon = DsRoundedIcons.Folder, title = stringResource(R.string.runtime_profiles_empty))
        } else {
            DsSettingsGroup(list.size, containerColor = cardBg) { index ->
                val o = list[index]
                val r = o.optBoolean("remote")
                val type = if (r && o.optBoolean("tunnel")) stringResource(R.string.agclio_server_form_profile_ssh_tunnel) else if (r) stringResource(R.string.agclio_server_form_profile_remote) else stringResource(R.string.agclio_server_form_profile_local)
                DsSettingsRow(
                    title = o.optString("name"),
                    subtitle = type,
                    icon = if (r) DsRoundedIcons.Server else DsRoundedIcons.Terminal,
                    trailing = {
                        DsIconButton(
                            icon = DsRoundedIcons.Edit,
                            label = stringResource(R.string.agclio_server_form_profile_update),
                            enabled = r == remote,
                            onClick = { onUpdateProfile(o) }
                        )
                        DsIconButton(
                            icon = DsRoundedIcons.Delete,
                            label = stringResource(R.string.agclio_server_form_profile_delete),
                            tint = MaterialTheme.colorScheme.error,
                            onClick = { onDeleteProfile(r to o.optString("name")) }
                        )
                    },
                    onClick = { onSelectProfile(r, o) }
                )
            }
        }
    }
}

@Composable
internal fun ServersSaveProfileDialog(
    authPrefs: AuthPreferences,
    remote: Boolean,
    profileName: String,
    onProfileNameChange: (String) -> Unit,
    profileWithSecrets: Boolean,
    onProfileWithSecretsChange: (Boolean) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    SettingsSheet(
        title = if (remote) stringResource(R.string.servers_settings_screen_save_server_profile) else stringResource(R.string.servers_settings_screen_save_local_profile),
        onDismiss = onDismiss,
        footer = {
            DsActionPair(
                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                primaryLabel = stringResource(R.string.claude_providers_page_save),
                primaryEnabled = profileName.isNotBlank(),
                onSecondary = onDismiss,
                onPrimary = onConfirm
            )
        }
    ) {
        DsTextField(
            value = profileName,
            onValueChange = onProfileNameChange,
            label = stringResource(R.string.servers_settings_screen_profile_name),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            placeholder = stringResource(R.string.agclio_server_form_profile_name_hint),
            colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
        )
        if (remote) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clickable { onProfileWithSecretsChange(!profileWithSecrets) }
            ) {
                DsCheckbox(checked = profileWithSecrets, onCheckedChange = onProfileWithSecretsChange)
                Column {
                    Text(stringResource(R.string.servers_settings_screen_include_ssh_password_and_key), style = AgclioDesign.typography.rowSubtitle)
                    Text(stringResource(R.string.servers_settings_screen_off_by_default_anyone_using_this_phone), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (profileWithSecrets) {
                Text(
                    text = stringResource(R.string.agclio_server_form_profile_secret_warning),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (authPrefs.listProfiles(remote).any { it.optString("name") == profileName.trim() } && profileName.isNotBlank()) {
            Text(
                text = stringResource(R.string.servers_settings_screen_a_profile_with_this_name_will_be),
                style = AgclioDesign.typography.rowSubtitle,
                color = AppColors.warning
            )
        }
    }
}

@Composable
internal fun ServersUpdateProfileDialog(
    profile: JSONObject,
    onConfirm: (Boolean, String, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val uRemote = profile.optBoolean("remote")
    val uName = profile.optString("name")
    val hadSecrets = profile.has("sshPass")
    DsConfirmDialog(
        title = stringResource(R.string.servers_settings_screen_update_profile),
        message = stringResource(when {
            !uRemote -> R.string.agclio_server_form_profile_replace_local
            hadSecrets -> R.string.agclio_server_form_profile_replace_with_secrets
            else -> R.string.agclio_server_form_profile_replace_without_secrets
        }, uName),
        confirmLabel = stringResource(R.string.claude_settings_screen_update),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { onConfirm(uRemote, uName, hadSecrets) },
        onDismiss = onDismiss
    )
}

@Composable
internal fun ServersDeleteProfileDialog(
    delRemote: Boolean,
    name: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    DsConfirmDialog(
        title = stringResource(R.string.servers_settings_screen_delete_profile),
        message = stringResource(R.string.servers_settings_screen_will_be_removed_from_this_phone, name, if (delRemote) stringResource(R.string.agclio_server_form_profile_server_scope) else stringResource(R.string.agclio_server_form_profile_local_scope)),
        confirmLabel = stringResource(R.string.browser_screen_delete),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        destructive = true,
        onConfirm = onConfirm,
        onDismiss = onDismiss
    )
}

@Composable
internal fun ServerLogDialog(context: Context, onDismiss: () -> Unit) {
    val log by RemoteServerManager.log.collectAsStateWithLifecycle()
    val ssh by RemoteServerManager.sshState.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, ssh.connected) {
        if (!ssh.connected) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                RemoteServerManager.refreshLog(context)
                kotlinx.coroutines.delay(2500L)
            }
        }
    }
    SettingsSheet(
        title = stringResource(R.string.servers_settings_screen_server_log),
        subtitle = if (!ssh.connected) stringResource(R.string.servers_settings_screen_server_log_cached) else null,
        onDismiss = onDismiss,
    ) {
        if (log.isBlank()) {
            Text(
                stringResource(R.string.servers_settings_screen_server_log_empty),
                style = AgclioDesign.typography.rowSubtitle
            )
        } else {
            DsTextLogPanel(text = log, maxHeight = 340.dp)
        }
    }
}

@Composable
internal fun ServersRuntimeGuideDialog(onDismiss: () -> Unit) {
    FeatureGuideDialog(title = stringResource(R.string.agclio_ui_runtime_guide), onDismiss = onDismiss) {
        FeatureGuideSection(
            stringResource(R.string.linux_guide_mode_title),
            stringResource(R.string.linux_guide_independent),
            stringResource(R.string.linux_guide_remote),
            stringResource(R.string.linux_guide_tunnel)
        )
        FeatureGuideSection(
            stringResource(R.string.linux_guide_get_started),
            stringResource(R.string.linux_guide_install),
            stringResource(R.string.linux_guide_select),
            stringResource(R.string.linux_guide_components),
            stringResource(R.string.linux_guide_guest_cli)
        )
        FeatureGuideSection(
            stringResource(R.string.linux_settings_host_tasks),
            stringResource(R.string.runtime_host_boundary),
            stringResource(R.string.linux_guide_services)
        )
        FeatureGuideSection(
            stringResource(R.string.linux_guide_proxy_title),
            stringResource(R.string.linux_guide_proxy),
            stringResource(R.string.linux_guide_headers),
            stringResource(R.string.linux_guide_forward)
        )
    }
}
