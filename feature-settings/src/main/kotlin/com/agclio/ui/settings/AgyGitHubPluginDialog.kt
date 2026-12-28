package com.agclio.ui.settings
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.ui.designsystem.dsPopupMenuTrigger
import com.agclio.ui.designsystem.DsSwitch
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import com.agclio.data.local.LocalSkillImportStage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.Icon
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsAnchoredPopup
import androidx.compose.foundation.layout.Box
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsActionSearchField
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsSheetActionRow
import com.agclio.ui.designsystem.DsSheetDivider
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.data.skills.AgentSkillDto
import com.agclio.data.agent.agy.AgyNativePluginManager
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RuntimeEnvironmentType
import com.agclio.data.preferences.AuthPreferences
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import com.agclio.data.skills.AgentSkillsClient
import com.agclio.data.skills.RepoSkillsInspectResponse
import com.agclio.domain.model.AgentKind
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.dsStatusContentColor
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsCheckbox
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsSearchField
import com.agclio.ui.designsystem.DsTextField
import kotlinx.coroutines.launch

/**
 * Install through the documented AGY CLI repository interface for local root URLs.
 * Local branch/subfolder installs stage the exact selection for the same native CLI.
 */
@Composable
fun AgyGitHubPluginDialog(accent: Color, onInstalled: () -> Unit, onDismiss: () -> Unit) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext
    val manager = remember(context) { AgyNativePluginManager(context) }
    var source by remember { mutableStateOf("") }
    var installing by remember { mutableStateOf(false) }
    var output by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    fun install() {
        if (source.isBlank() || installing) return
        installing = true
        output = null
        val input = source.trim()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = if (AuthPreferences.isRemoteEndpoint()) {
                // Remote Go backend remains compatible.
                // Never retry a native request through another backend after dispatch.
                AgentSkillsClient.installAgyPlugin(input)
            } else {
                runCatching { manager.installRepository(input) }.onSuccess {
                    AgentSkillsClient.notifyChanged(AgentKind.AGY)
                }
            }
            result.onFailure { if (it is CancellationException) throw it }
                .onSuccess {
                    failed = false
                    output = it.ifBlank { resources.getString(R.string.agclio_agy_plugins_github_installed_result) }
                    toast(resources.getString(R.string.agclio_agy_plugins_github_installed_feedback))
                    onInstalled()
                }
                .onFailure {
                    failed = true
                    output = it.message ?: resources.getString(R.string.agclio_agy_plugins_github_install_failed)
                }
            installing = false
        }
    }
    val finished = output != null && !failed
    DsConfirmDialog(
        title = stringResource(R.string.agent_skills_panel_install_a_plugin_from_github),
        confirmLabel = if (finished) stringResource(R.string.browser_screen_done) else stringResource(R.string.claude_settings_screen_install),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = { if (finished) onDismiss() else install() },
        onDismiss = { if (!installing) onDismiss() },
        confirmEnabled = finished || (source.isNotBlank() && !installing)
    ) {
        Column {
            Hint(stringResource(R.string.agclio_agy_plugins_github_repository_help))
            Spacer(Modifier.height(AgclioDesign.spacing.md))
            DsTextField(
                value = source,
                onValueChange = { source = it },
                singleLine = true,
                enabled = !installing,
                placeholder = stringResource(R.string.agent_skills_panel_owner_repo_or_github_com_link),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { install() }),
                modifier = Modifier.fillMaxWidth()
            )
            if (installing) DsLoadingRow(label = stringResource(R.string.agclio_skills_installing))
            output?.let {
                Spacer(Modifier.height(AgclioDesign.spacing.md))
                DsGroupedCard {
                    Text(it, style = AgclioDesign.typography.codeBlock,
                        color = if (failed) dsStatusContentColor(DsStatusTone.DANGER) else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(AgclioDesign.spacing.sm).fillMaxWidth())
                }
            }
        }
    }
}
