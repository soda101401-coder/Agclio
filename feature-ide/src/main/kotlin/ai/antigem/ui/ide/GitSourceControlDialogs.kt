package ai.antigem.ui.ide

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.GitStatusResponse
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsInputDialog
import ai.antigem.ui.designsystem.DsInsetBlock
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsSheetHeightCap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlinx.coroutines.Job

@Composable
internal fun GitConfigDialog(
    configPromptReason: String?,
    configUserName: String,
    onConfigUserNameChange: (String) -> Unit,
    configUserEmail: String,
    onConfigUserEmailChange: (String) -> Unit,
    configPullRebase: String,
    onConfigPullRebaseChange: (String) -> Unit,
    configRemoteUrl: String,
    onConfigRemoteUrlChange: (String) -> Unit,
    configIsGlobal: Boolean,
    onConfigIsGlobalChange: (Boolean) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val focusManager = LocalFocusManager.current

    val title = if (configPromptReason != null) {
        stringResource(R.string.git_source_control_view_git_author_setup)
    } else {
        stringResource(R.string.git_source_control_view_git_configuration)
    }
    val saveLabel = if (configPromptReason != null) {
        stringResource(R.string.git_source_control_view_save_continue)
    } else {
        stringResource(R.string.claude_providers_page_save)
    }

    val saveConfig: () -> Unit = {
        focusManager.clearFocus()
        onConfirm()
    }
    DsBottomSheet(onDismiss = onDismiss, imePadding = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dsSheetHeightCap(0.85f)
                .padding(horizontal = AgclioDesign.spacing.lg),
        ) {
            DsSheetHeader(title = title) {
                DsIconButton(
                    icon = DsRoundedIcons.Close,
                    label = stringResource(R.string.accounts_ui_cancel),
                    onClick = onDismiss,
                )
                DsIconButton(icon = DsRoundedIcons.Check, label = saveLabel, onClick = saveConfig)
            }
            DsSheetScrollColumn(
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                if (configPromptReason != null) {
                    DsHintBanner(
                        text = configPromptReason,
                        icon = DsRoundedIcons.About,
                        tone = DsStatusTone.WARNING,
                    )
                }
                DsFormFieldRow(
                    label = stringResource(R.string.git_source_control_view_author_name_user_name),
                    value = configUserName,
                    onValueChange = onConfigUserNameChange,
                    placeholder = stringResource(R.string.git_source_control_view_e_g_john_doe),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }),
                )
                DsFormFieldRow(
                    label = stringResource(R.string.git_source_control_view_author_email_user_email),
                    value = configUserEmail,
                    onValueChange = onConfigUserEmailChange,
                    placeholder = stringResource(R.string.git_source_control_view_e_g_john_example_com),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }),
                )
                DsFormFieldRow(
                    label = stringResource(R.string.git_source_control_view_remote_origin_url),
                    value = configRemoteUrl,
                    onValueChange = onConfigRemoteUrlChange,
                    placeholder = "https://github.com/user/repo.git",
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { saveConfig() }),
                )
                DsOptionRow(
                    title = stringResource(R.string.git_source_control_view_pull_rebase_strategy_pull_rebase),
                    options = listOf(
                        DsSegmentOption("false", stringResource(R.string.git_source_control_view_merge_default_false)),
                        DsSegmentOption("true", stringResource(R.string.git_source_control_view_rebase_true)),
                        DsSegmentOption("merges", stringResource(R.string.git_source_control_view_preserve_merges_merges)),
                    ),
                    selected = when (configPullRebase) {
                        "true" -> "true"
                        "merges" -> "merges"
                        else -> "false"
                    },
                    onSelect = onConfigPullRebaseChange,
                )
                DsSettingsRow(
                    title = stringResource(R.string.git_source_control_view_save_as_global_config_global),
                    subtitle = stringResource(R.string.git_source_control_view_applies_across_all_repositories_in_termux),
                    trailing = {
                        DsSwitch(
                            checked = configIsGlobal,
                            onCheckedChange = onConfigIsGlobalChange,
                        )
                    },
                )
            }
        }
    }
}

private fun classifyGitExecutionErrorRes(rawOutput: String): Int {
    val lower = rawOutput.lowercase()
    return when {
        lower.contains("not installed") ||
            lower.contains("linux environment is missing") ||
            lower.contains("unavailable") -> R.string.workspace_guidance_git_error_missing_runtime
        lower.contains("executable not found") ||
            lower.contains("git: not found") ||
            lower.contains("command not found") -> R.string.workspace_guidance_git_error_missing_git
        lower.contains("authentication failed") ||
            lower.contains("could not read username") ||
            lower.contains("permission denied") ||
            lower.contains("401") ||
            lower.contains("403") -> R.string.workspace_guidance_git_error_auth
        lower.contains("could not resolve host") ||
            lower.contains("timed out") ||
            lower.contains("connection refused") ||
            lower.contains("network is unreachable") -> R.string.workspace_guidance_git_error_network
        lower.contains("conflict") ||
            lower.contains("merge failed") ||
            lower.contains("would be overwritten") -> R.string.workspace_guidance_git_error_conflict
        else -> R.string.workspace_guidance_git_error_generic
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GitExecutionOutputDialog(
    remoteJob: Job?,
    remoteTitle: String,
    remoteLog: String,
    executionError: Pair<String, String>?,
    onCancelRemote: () -> Unit,
    onDismissError: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val running = remoteJob != null
    val rawOutput = executionError?.second.orEmpty()
    val output = if (running) remoteLog else rawOutput
    val title = if (running) remoteTitle else executionError?.first.orEmpty()
    val outputScroll = rememberScrollState()
    val dismiss: () -> Unit = { if (!running) onDismissError() }
    LaunchedEffect(output, running) {
        if (running) outputScroll.scrollTo(outputScroll.maxValue)
    }

    DsFullScreenDialog(onDismissRequest = dismiss) {
        DsPageFrame(
            overlayHeader = true,
            containerColor = dsGroupedCanvasColor(),
            header = {
                DsTopBar(
                    title = title,
                    navigationIcon = if (running) DsRoundedIcons.Close else DsRoundedIcons.Back,
                    navigationDescription = stringResource(
                        if (running) R.string.accounts_ui_cancel else R.string.agent_approval_panel_back,
                    ),
                    onNavigateBack = if (running) onCancelRemote else onDismissError,
                ) {
                    if (running) {
                        DsActivityIndicator(modifier = Modifier.size(AgclioDesign.iconSizes.md))
                    } else if (rawOutput.isNotBlank()) {
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Copy,
                            contentDescription = stringResource(R.string.workspace_guidance_git_output_copy),
                            onClick = {
                                clipboard.setText(AnnotatedString(rawOutput))
                                AppToastHelper.showToast(
                                    context.getString(R.string.workspace_guidance_git_output_copied),
                                    ChatToastType.SUCCESS,
                                )
                            },
                        )
                    }
                }
            },
        ) {
            DsSettingsSubPage(
                scrollState = outputScroll,
                sectionSpacing = AgclioDesign.spacing.md,
            ) {
                if (!running) {
                    DsHintBanner(
                        text = stringResource(classifyGitExecutionErrorRes(rawOutput)),
                        tone = DsStatusTone.WARNING,
                    )
                }
                if (output.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            text = output,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else if (running) {
                    Text(
                        text = stringResource(R.string.ide_git_waiting_output),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun GitNewBranchDialog(
    newBranchName: String,
    onNewBranchNameChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    DsInputDialog(
        title = stringResource(R.string.git_source_control_view_create_checkout_branch),
        initialValue = newBranchName,
        confirmLabel = stringResource(R.string.workspace_folder_browser_dialog_create),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        placeholder = stringResource(R.string.git_source_control_view_branch_name_e_g_feature_login),
        validator = { if (it.trim().isBlank()) "" else null },
        onConfirm = { value ->
            onNewBranchNameChange(value)
            onConfirm()
        },
        onDismiss = onDismiss
    )
}

@Composable
internal fun GitStashDialog(
    stashMessage: String,
    onStashMessageChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    DsInputDialog(
        title = stringResource(R.string.git_source_control_view_stash_changes_2),
        initialValue = stashMessage,
        confirmLabel = stringResource(R.string.git_source_control_view_stash),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        placeholder = stringResource(R.string.git_source_control_view_stash_message_optional),
        onConfirm = { value ->
            onStashMessageChange(value)
            onConfirm()
        },
        onDismiss = onDismiss
    )
}

@Composable
internal fun GitDiscardConfirmDialogs(
    pendingDiscardFile: String?,
    onConfirmDiscardFile: (String) -> Unit,
    onDismissDiscardFile: () -> Unit,
    showDiscardAllDialog: Boolean,
    onConfirmDiscardAll: () -> Unit,
    onDismissDiscardAll: () -> Unit,
    showDiscardAllUntrackedDialog: Boolean,
    onConfirmDiscardAllUntracked: () -> Unit,
    onDismissDiscardAllUntracked: () -> Unit,
    showUnstageAllDialog: Boolean,
    onConfirmUnstageAll: () -> Unit,
    onDismissUnstageAll: () -> Unit
) {
    // 5. Discard Single File Confirmation Dialog
    if (pendingDiscardFile != null) {
        val fileName = File(pendingDiscardFile).name
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_discard_changes),
            message = stringResource(R.string.git_source_control_view_are_you_sure_you_want_to_discard, fileName.toString()),
            confirmLabel = stringResource(R.string.git_source_control_view_discard),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = { onConfirmDiscardFile(pendingDiscardFile) },
            onDismiss = onDismissDiscardFile
        )
    }

    // 6. Discard All Unstaged Changes Confirmation Dialog
    if (showDiscardAllDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_discard_all_changes),
            message = stringResource(R.string.git_source_control_view_are_you_sure_you_want_to_discard_2),
            confirmLabel = stringResource(R.string.git_source_control_view_discard_all),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = onConfirmDiscardAll,
            onDismiss = onDismissDiscardAll
        )
    }

    // Discard All Untracked Files Confirmation Dialog
    if (showDiscardAllUntrackedDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_discard_untracked_files),
            message = stringResource(R.string.git_source_control_view_are_you_sure_you_want_to_delete),
            confirmLabel = stringResource(R.string.git_source_control_view_discard_untracked),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = onConfirmDiscardAllUntracked,
            onDismiss = onDismissDiscardAllUntracked
        )
    }

    // Unstage All Confirmation Dialog
    if (showUnstageAllDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_unstage_all_changes),
            message = stringResource(R.string.git_source_control_view_are_you_sure_you_want_to_unstage),
            confirmLabel = stringResource(R.string.git_source_control_view_unstage_all),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = onConfirmUnstageAll,
            onDismiss = onDismissUnstageAll
        )
    }
}

@Composable
internal fun GitRemoteAndCommitConfirmDialogs(
    status: GitStatusResponse?,
    commitMessage: String,
    showPullDialog: Boolean,
    onConfirmPull: () -> Unit,
    onDismissPull: () -> Unit,
    showPushDialog: Boolean,
    onConfirmPush: () -> Unit,
    onDismissPush: () -> Unit,
    showCommitDialog: Boolean,
    onConfirmCommit: () -> Unit,
    onDismissCommit: () -> Unit
) {
    // 7. Git Pull Confirmation Dialog
    if (showPullDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_git_pull),
            message = stringResource(R.string.git_source_control_view_pull_latest_changes_from_the_remote_repository),
            confirmLabel = stringResource(R.string.git_source_control_view_pull),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = onConfirmPull,
            onDismiss = onDismissPull
        )
    }

    // 8. Git Push Confirmation Dialog
    if (showPushDialog) {
        val unpushedCount = status?.unpushedCount ?: status?.ahead ?: 0
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_git_push),
            message = if (unpushedCount > 0) {
                stringResource(
                    R.string.git_source_control_view_push_unpushed_commit_on_branch_to_the,
                    unpushedCount.toString(),
                    (if (unpushedCount > 1) "s" else "").toString(),
                    (status?.branch ?: "HEAD").toString()
                )
            } else {
                stringResource(
                    R.string.git_source_control_view_push_committed_changes_on_branch_to_the,
                    (status?.branch ?: "HEAD").toString()
                )
            },
            confirmLabel = if (unpushedCount > 0) stringResource(R.string.git_source_control_view_push_2, unpushedCount.toString()) else stringResource(R.string.git_source_control_view_push),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = onConfirmPush,
            onDismiss = onDismissPush
        )
    }

    // 9. Commit Confirmation Dialog
    if (showCommitDialog) {
        DsConfirmDialog(
            title = stringResource(R.string.git_source_control_view_confirm_commit),
            message = stringResource(R.string.git_source_control_view_are_you_sure_you_want_to_commit),
            confirmLabel = stringResource(R.string.git_source_control_view_commit),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = onConfirmCommit,
            onDismiss = onDismissCommit
        ) {
            DsInsetBlock(
                radius = AgclioDesign.radii.sm,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = commitMessage.trim(),
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(8.dp)
                )
            }
        }
    }
}
