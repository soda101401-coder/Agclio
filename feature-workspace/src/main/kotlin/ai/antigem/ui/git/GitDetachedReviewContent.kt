package ai.antigem.ui.git

import ai.antigem.core.resources.R
import ai.antigem.data.git.GitDetachedReviewRepository
import ai.antigem.data.git.GitRepoSnapshot
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun GitDetachedReviewContent(review: GitDetachedReviewRepository.Review, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var snapshot by remember(review) { mutableStateOf<GitRepoSnapshot?>(null) }
    var error by remember(review) { mutableStateOf<String?>(null) }
    var expanded by remember(review) { mutableStateOf<String?>(null) }
    var loadingPath by remember(review) { mutableStateOf<String?>(null) }
    val diffs = remember(review) { mutableStateMapOf<String, String>() }
    val untracked = stringResource(R.string.git_review_untracked)
    LaunchedEffect(review) {
        GitDetachedReviewRepository.inspect(context, review)
            .onSuccess { snapshot = it }
            .onFailure { error = it.message }
    }
    Column(
        Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
    ) {
        DsButton(text = stringResource(R.string.git_review_back), kind = DsButtonKind.SECONDARY, onClick = onBack)
        Text(stringResource(R.string.git_review_base, review.base), style = AgclioDesign.typography.rowTitle)
        DsHintBanner(text = stringResource(R.string.git_review_note), tone = DsStatusTone.NEUTRAL)
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
        val snap = snapshot
        if (snap != null) {
            GitChangesTabContent(
                snap = snap, expandedPath = expanded, diffCache = diffs, loadingDiffPath = loadingPath,
                commitMsg = "", busy = false, onRequestDiscard = {}, onCommitMsgChange = {}, onCommit = {},
                readOnly = true,
                onToggleFile = { change ->
                    expanded = if (expanded == change.path) null else change.path
                    if (expanded != null && loadingPath == null && change.path !in diffs) {
                        if (change.untracked) {
                            diffs[change.path] = untracked
                        } else {
                            loadingPath = change.path
                            scope.launch {
                                GitDetachedReviewRepository.diff(context, review, change)
                                    .onSuccess { diffs[change.path] = it }
                                    .onFailure { error = it.message }
                                loadingPath = null
                            }
                        }
                    }
                },
            )
        } else if (error == null) DsLoadingRow(stringResource(R.string.agclio_git_workbench_loading_status))
    }
}
