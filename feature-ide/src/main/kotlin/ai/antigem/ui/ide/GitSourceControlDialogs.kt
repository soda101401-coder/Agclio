package ai.antigem.ui.ide

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.GitStatusResponse
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsInsetBlock
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import java.io.File
import ai.antigem.ui.designsystem.DsSpacedColumn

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
    var pullRebaseMenuOpen by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current

    DsConfirmDialog(
        title = if (configPromptReason != null) stringResource(R.string.git_source_control_view_git_author_setup) else stringResource(R.string.git_source_control_view_git_configuration),
        confirmLabel = if (configPromptReason != null) stringResource(R.string.git_source_control_view_save_continue) else stringResource(R.string.claude_providers_page_save),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss
    ) {
        Column(
            // DsConfirmDialog already scrolls its content vertically.
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (configPromptReason != null) {
                DsHintBanner(
                    text = configPromptReason,
                    icon = DsRoundedIcons.About,
                    tone = DsStatusTone.WARNING
                )
            }

            // user.name
            DsTextField(
                value = configUserName,
                onValueChange = onConfigUserNameChange,
                label = stringResource(R.string.git_source_control_view_author_name_user_name),
                placeholder = stringResource(R.string.git_source_control_view_e_g_john_doe),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }),
                modifier = Modifier.fillMaxWidth()
            )

            // user.email
            DsTextField(
                value = configUserEmail,
                onValueChange = onConfigUserEmailChange,
                label = stringResource(R.string.git_source_control_view_author_email_user_email),
                placeholder = stringResource(R.string.git_source_control_view_e_g_john_example_com),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }),
                modifier = Modifier.fillMaxWidth()
            )

            // pull.rebase strategy
            Column {
                Text(
                    stringResource(R.string.git_source_control_view_pull_rebase_strategy_pull_rebase),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(3.dp))
                Box {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(AgclioDesign.radii.md))
                            .background(dsGroupedCardColor())
                            .border(
                                AgclioDesign.borders.hairline,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                RoundedCornerShape(AgclioDesign.radii.md)
                            )
                            .clickable { pullRebaseMenuOpen = true }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val label = when (configPullRebase) {
                                "true" -> stringResource(R.string.git_source_control_view_rebase_true)
                                "merges" -> stringResource(R.string.git_source_control_view_preserve_merges_merges)
                                else -> if (configPullRebase == "false" || configPullRebase.isBlank()) {
                                    stringResource(R.string.git_source_control_view_merge_default_false)
                                } else {
                                    configPullRebase
                                }
                            }
                            Text(label, modifier = Modifier.weight(1f), fontSize = 13.sp)
                            Icon(DsRoundedIcons.Down, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                    }

                    DsAnchoredPopup(
                        expanded = pullRebaseMenuOpen,
                        onDismissRequest = { pullRebaseMenuOpen = false }
                    ) {
                        DsActionItem(
                            text = { Text(stringResource(R.string.git_source_control_view_merge_default_false)) },
                            selected = configPullRebase == "false" || configPullRebase.isBlank(),
                            onClick = {
                                onConfigPullRebaseChange("false")
                                pullRebaseMenuOpen = false
                            }
                        )
                        DsActionItem(
                            text = { Text(stringResource(R.string.git_source_control_view_rebase_true)) },
                            selected = configPullRebase == "true",
                            onClick = {
                                onConfigPullRebaseChange("true")
                                pullRebaseMenuOpen = false
                            }
                        )
                        DsActionItem(
                            text = { Text(stringResource(R.string.git_source_control_view_preserve_merges_merges)) },
                            selected = configPullRebase == "merges",
                            onClick = {
                                onConfigPullRebaseChange("merges")
                                pullRebaseMenuOpen = false
                            }
                        )
                    }
                }
            }

            // Remote Origin URL
            DsTextField(
                value = configRemoteUrl,
                onValueChange = onConfigRemoteUrlChange,
                label = stringResource(R.string.git_source_control_view_remote_origin_url),
                placeholder = "https://github.com/user/repo.git",
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus(); onConfirm() }),
                modifier = Modifier.fillMaxWidth()
            )

            // Global Checkbox
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onConfigIsGlobalChange(!configIsGlobal) }
                    .padding(vertical = 4.dp)
            ) {
                DsCheckbox(
                    checked = configIsGlobal,
                    onCheckedChange = onConfigIsGlobalChange
                )
                Spacer(modifier = Modifier.width(4.dp))
                Column {
                    Text(
                        stringResource(R.string.git_source_control_view_save_as_global_config_global),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        stringResource(R.string.git_source_control_view_applies_across_all_repositories_in_termux),
                        fontSize = 10.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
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
    val clipboardManager = LocalClipboardManager.current
    val running = remoteJob != null
    val outputScroll = rememberScrollState()
    var outputExpanded by remember(executionError?.second) { mutableStateOf(false) }
    LaunchedEffect(remoteLog, running) {
        if (running) outputScroll.scrollTo(outputScroll.maxValue)
    }
    DsBottomSheet(
        onDismiss = { if (!running) onDismissError() },
        skipPartiallyExpanded = true
    ) {
        DsSpacedColumn(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalSpacing = 12.dp
        ) {
            DsMorphingContent(
                targetState = running,
                modifier = Modifier.fillMaxWidth(),
                label = "git_execution_output"
            ) { isRunning ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (isRunning) {
                            DsActivityIndicator(modifier = Modifier.size(20.dp))
                        } else {
                            Icon(DsRoundedIcons.Error, contentDescription = null, tint = ai.antigem.theme.AppColors.current.danger)
                        }
                        Text(
                            if (isRunning) remoteTitle else executionError?.first.orEmpty(),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    if (isRunning) {
                        DsInsetBlock(
                            radius = AgclioDesign.radii.sm,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                        ) {
                            Text(
                                text = remoteLog.ifBlank { stringResource(R.string.ide_git_waiting_output) },
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(10.dp)
                                    .verticalScroll(outputScroll)
                            )
                        }
                    } else {
                        val rawOutput = executionError?.second.orEmpty()
                        DsHintBanner(
                            text = stringResource(classifyGitExecutionErrorRes(rawOutput)),
                            tone = DsStatusTone.WARNING,
                        )
                        if (rawOutput.isNotBlank()) {
                            DsDisclosureHeader(
                                title = stringResource(R.string.workspace_guidance_git_output_view_full),
                                expanded = outputExpanded,
                                onToggle = { outputExpanded = !outputExpanded },
                                compact = true,
                            )
                            DsExpandableContent(expanded = outputExpanded) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    DsInsetBlock(
                                        radius = AgclioDesign.radii.sm,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(max = 260.dp)
                                    ) {
                                        Text(
                                            text = rawOutput,
                                            fontSize = 11.5.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(10.dp)
                                                .verticalScroll(outputScroll)
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        DsButton(
                                            text = stringResource(R.string.workspace_guidance_git_output_copy),
                                            kind = DsButtonKind.SECONDARY,
                                            leadingIcon = DsRoundedIcons.Copy,
                                            onClick = {
                                                clipboardManager.setText(AnnotatedString(rawOutput))
                                                AppToastHelper.showToast(
                                                    context.getString(R.string.workspace_guidance_git_output_copied),
                                                    ChatToastType.SUCCESS
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            DsExpandableContent(expanded = running, modifier = Modifier.fillMaxWidth()) {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    DsButton(
                        text = stringResource(R.string.accounts_ui_cancel),
                        onClick = onCancelRemote,
                        kind = DsButtonKind.SECONDARY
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
    DsConfirmDialog(
        title = stringResource(R.string.git_source_control_view_create_checkout_branch),
        confirmLabel = stringResource(R.string.workspace_folder_browser_dialog_create),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        confirmEnabled = newBranchName.trim().isNotBlank(),
        onConfirm = onConfirm,
        onDismiss = onDismiss
    ) {
        DsTextField(
            value = newBranchName,
            onValueChange = onNewBranchNameChange,
            placeholder = stringResource(R.string.git_source_control_view_branch_name_e_g_feature_login),
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (newBranchName.trim().isNotBlank()) onConfirm() }),
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
internal fun GitStashDialog(
    stashMessage: String,
    onStashMessageChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    DsConfirmDialog(
        title = stringResource(R.string.git_source_control_view_stash_changes_2),
        confirmLabel = stringResource(R.string.git_source_control_view_stash),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss
    ) {
        DsTextField(
            value = stashMessage,
            onValueChange = onStashMessageChange,
            placeholder = stringResource(R.string.git_source_control_view_stash_message_optional),
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onConfirm() }),
            modifier = Modifier.fillMaxWidth()
        )
    }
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
