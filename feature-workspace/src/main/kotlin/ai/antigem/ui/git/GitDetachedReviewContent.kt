package ai.antigem.ui.git

import ai.antigem.core.resources.R
import ai.antigem.data.git.GitDetachedReviewRepository
import ai.antigem.data.git.GitRepoSnapshot
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.ensureActive

@Composable
internal fun GitDetachedReviewContent(
    review: GitDetachedReviewRepository.Review,
    onOpenDiff: (path: String, diff: String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var snapshot by remember(review) { mutableStateOf<GitRepoSnapshot?>(null) }
    var error by remember(review) { mutableStateOf<String?>(null) }
    var expanded by remember(review) { mutableStateOf<String?>(null) }
    var diffError by remember(review, expanded) { mutableStateOf<String?>(null) }
    val diffs = remember(review) { mutableStateMapOf<String, String>() }
    val untracked = stringResource(R.string.git_review_untracked)
    LaunchedEffect(review) {
        GitDetachedReviewRepository.inspect(context, review)
            .onSuccess { snapshot = it }
            .onFailure { error = it.message }
    }
    val selectedChange = snapshot?.changes?.firstOrNull { it.path == expanded }
    LaunchedEffect(review, selectedChange) {
        val change = selectedChange ?: return@LaunchedEffect
        if (change.untracked || change.path in diffs) return@LaunchedEffect
        val result = GitDetachedReviewRepository.diff(context, review, change)
        ensureActive()
        if (expanded != change.path) return@LaunchedEffect
        result.onSuccess { diffs[change.path] = it }
            .onFailure { diffError = it.message ?: context.getString(R.string.agclio_git_workbench_diff_failed) }
    }
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
    ) {
        DsSheetHeader(
            title = stringResource(R.string.git_review_base, review.base),
            leading = {
                DsIconButton(
                    icon = DsRoundedIcons.Back,
                    label = stringResource(R.string.git_review_back),
                    onClick = onBack,
                )
            },
        )
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
        val snap = snapshot
        if (snap != null) {
            GitChangesTabContent(
                snap = snap, expandedPath = expanded, diffCache = diffs,
                loadingDiffPath = expanded?.takeIf { it !in diffs && diffError == null },
                expandedDiffError = diffError,
                commitMsg = "", busy = false, onRequestDiscard = {}, onCommitMsgChange = {}, onCommit = {},
                readOnly = true,
                onOpenDiff = onOpenDiff,
                onToggleFile = { change ->
                    expanded = if (expanded == change.path) null else change.path
                    if (expanded != null && change.untracked) diffs[change.path] = untracked
                },
            )
        } else if (error == null) DsLoadingRow(stringResource(R.string.agclio_git_workbench_loading_status))
        DsSectionFooter(text = stringResource(R.string.git_review_note))
    }
}
