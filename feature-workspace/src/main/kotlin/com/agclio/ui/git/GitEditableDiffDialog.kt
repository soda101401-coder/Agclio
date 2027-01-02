package com.agclio.ui.git

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.agclio.core.resources.R
import com.agclio.data.git.*
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.theme.AgclioDesign
import com.agclio.ui.checkpoint.FullDiffContent
import com.agclio.ui.components.copyPlainTextToClipboard
import com.agclio.ui.designsystem.*
import com.agclio.ui.designsystem.rememberDsFocusOverlayState
import kotlinx.coroutines.launch

@Composable
private fun actionLabel(action: GitEditAction): String = stringResource(when(action) {
    GitEditAction.STAGE -> R.string.git_hunk_stage
    GitEditAction.UNSTAGE -> R.string.git_hunk_unstage
    GitEditAction.DISCARD -> R.string.git_hunk_discard
    GitEditAction.OURS -> R.string.git_conflict_ours
    GitEditAction.THEIRS -> R.string.git_conflict_theirs
    GitEditAction.BOTH -> R.string.git_conflict_both
})

/** Full-screen native diff selector. Mutations always refer to its captured selection. */
@Composable
internal fun GitEditableDiffDialog(
    snapshot: GitRepoSnapshot,
    change: GitFileChange,
    runtime: RuntimeEnvironment,
    initialDiff: String,
    targetCurrent: () -> Boolean,
    onChanged: suspend () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val identity = snapshot.repositoryId to change.path
    var owner by remember(identity) { mutableStateOf<GitEditOwner?>(null) }
    var mode by remember(identity) {
        mutableStateOf(if(change.status == "U") GitEditMode.CONFLICT else if(change.staged) GitEditMode.STAGED else GitEditMode.WORKING)
    }
    var preview by remember(identity) { mutableStateOf<GitEditPreview?>(null) }
    var hunk by remember(identity) { mutableIntStateOf(0) }
    data class Pending(val preview: GitEditPreview, val action: GitEditAction, val hunk: Int)
    var pending by remember(identity) { mutableStateOf<Pending?>(null) }
    var loading by remember(identity) { mutableStateOf(true) }
    var busy by remember(identity) { mutableStateOf(false) }
    var error by remember(identity) { mutableStateOf<String?>(null) }
    val latestTarget by rememberUpdatedState(targetCurrent)
    val latestChanged by rememberUpdatedState(onChanged)
    val latestDismiss by rememberUpdatedState(onDismiss)

    suspend fun refresh(target: GitEditOwner, selected: GitEditMode) {
        loading = true
        error = null
        try {
            WorkspaceGitRepository.editPreview(context, runtime, target, selected)
                .onSuccess { loaded -> if (latestTarget() && mode == selected) {
                    preview = loaded
                    if(mode != loaded.mode) mode = loaded.mode
                    hunk = hunk.coerceIn(0, (loaded.hunks.size - 1).coerceAtLeast(0))
                }}
                .onFailure { if (latestTarget() && mode == selected) error = it.message }
        } finally { loading = false }
    }

    LaunchedEffect(identity, mode) {
        try {
            val target = owner ?: WorkspaceGitRepository.bindEditOwner(context, runtime, snapshot, change.path)
                .getOrElse { error = it.message; loading = false; return@LaunchedEffect }
            if (!latestTarget()) { latestDismiss(); return@LaunchedEffect }
            owner = target
            refresh(target, mode)
        } finally { loading = false }
    }

    val shown = preview
    val active = shown?.takeIf { it.mode == mode && error == null }
    val hunks = remember(shown?.diff) { shown?.hunks.orEmpty() }
    val displayed = hunks.getOrNull(hunk) ?: shown?.diff ?: initialDiff
    val enabled = active != null && !busy && !loading
    fun select(action: GitEditAction) {
        val captured = active ?: return
        if (!enabled || !latestTarget()) return
        if(captured.mode != GitEditMode.CONFLICT && captured.hunks.getOrNull(hunk) == null) return
        pending = Pending(captured, action, hunk)
    }

    val focusMotion = rememberDsFocusOverlayState(change.path)
    val latestDismiss by rememberUpdatedState(onDismiss)
    val dismissWithMotion = { if (!busy) focusMotion.dismiss { latestDismiss() } }

    DsFullScreenDialog(
        onDismissRequest = { if (!busy) latestDismiss() },
        dismissOnBackPress = !busy,
        focusOverlayMotion = focusMotion,
    ) {
        DsPageFrame(
            focusOverlayMotion = focusMotion,
            overlayHeader = true,
            containerColor = dsGroupedCanvasColor(),
            header = {
                DsTopBar(title = change.path, navigationIcon = DsRoundedIcons.Back,
                    navigationDescription = stringResource(R.string.agent_approval_panel_back),
                    onNavigateBack = dismissWithMotion) {
                    DsTopBarIconButton(icon = DsRoundedIcons.Copy,
                        contentDescription = stringResource(R.string.file_link_handler_copy_content),
                        onClick = { copyPlainTextToClipboard(context, change.path, shown?.diff ?: initialDiff) })
                }
            },
        ) {
            Column(Modifier.fillMaxSize().navigationBarsPadding().padding(
                top = LocalPageHeaderHeight.current + AgclioDesign.spacing.sm),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if(mode != GitEditMode.CONFLICT) {
                        DsAdaptiveSlidingSelector(
                            options = listOf(
                                DsSegmentOption(GitEditMode.WORKING, stringResource(R.string.git_hunk_working)),
                                DsSegmentOption(GitEditMode.STAGED, stringResource(R.string.git_hunk_staged))),
                            selected = mode,
                            onSelect = { if(!busy) { hunk = 0; mode = it } },
                            enabled = !busy && pending == null,
                            style = DsSlidingSelectorStyle.Soft,
                            size = DsSlidingSelectorSize.Compact,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if(error != null) DsHintBanner(text = error.orEmpty(), tone = DsStatusTone.DANGER)
                    if(loading) DsLoadingRow(label = stringResource(R.string.agclio_git_workbench_loading_diff))
                    if(mode == GitEditMode.CONFLICT) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(GitEditAction.OURS, GitEditAction.THEIRS, GitEditAction.BOTH).forEach { action ->
                                DsButton(text = actionLabel(action), kind = DsButtonKind.SECONDARY,
                                    enabled = enabled, onClick = { select(action) })
                            }
                        }
                    } else if(hunks.isNotEmpty()) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically) {
                            DsButton(text = stringResource(R.string.git_hunk_previous),
                                kind = DsButtonKind.SECONDARY, enabled = enabled && hunk > 0, onClick = { hunk-- })
                            Text(stringResource(R.string.git_hunk_number, hunk + 1, hunks.size),
                                style = MaterialTheme.typography.labelSmall)
                            DsButton(text = stringResource(R.string.git_hunk_next), kind = DsButtonKind.SECONDARY,
                                enabled = enabled && hunk < hunks.lastIndex, onClick = { hunk++ })
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val action=if(mode==GitEditMode.STAGED)GitEditAction.UNSTAGE else GitEditAction.STAGE
                            DsButton(text = actionLabel(action), enabled = enabled, onClick = { select(action) })
                            if(mode==GitEditMode.WORKING) DsButton(text = actionLabel(GitEditAction.DISCARD),
                                kind = DsButtonKind.DANGER, enabled = enabled, onClick = { select(GitEditAction.DISCARD) })
                        }
                    } else if(active != null) Text(stringResource(R.string.git_hunk_no_text), style = AgclioDesign.typography.rowSubtitle)
                }
                SelectionContainer(Modifier.weight(1f)) {
                    FullDiffContent(diff = displayed, modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = AgclioDesign.spacing.xl))
                }
            }
        }
        pending?.let { (captured, action, capturedIndex) ->
            val label = actionLabel(action)
            DsConfirmDialog(title = label,
                message = stringResource(R.string.git_hunk_confirm, label, change.path),
                confirmLabel = label, dismissLabel = stringResource(R.string.accounts_ui_cancel),
                destructive = action == GitEditAction.DISCARD || captured.mode == GitEditMode.CONFLICT,
                onDismiss = { pending = null },
                onConfirm = {
                    pending = null
                    if(!latestTarget()) { latestDismiss(); return@DsConfirmDialog }
                    busy = true
                    scope.launch {
                        try {
                            WorkspaceGitRepository.applyEdit(context, runtime, captured, action,
                                if(captured.mode == GitEditMode.CONFLICT) null else capturedIndex)
                                .onSuccess {
                                    if(latestTarget()) {
                                        latestChanged()
                                        if(captured.mode == GitEditMode.CONFLICT) latestDismiss()
                                        else refresh(captured.owner, captured.mode)
                                    }
                                }
                                .onFailure { if(latestTarget()) error = it.message }
                        } finally { busy = false }
                    }
                })
        }
    }
}
