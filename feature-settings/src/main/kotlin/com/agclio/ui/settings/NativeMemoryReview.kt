package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.memory.MemoryBridgeClient
import com.agclio.data.memory.NativeMemoryOrigin
import com.agclio.data.preferences.AuthPreferences
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.*
import com.agclio.ui.designsystem.rememberDsFocusOverlayState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException

/** A source review is a read-only comparison of the displayed native snapshot.
 * The actual import independently refreshes the native source and storage scope.
 */
internal data class NativeMemoryReviewState(
    val loading: Boolean = true,
    val copies: List<NativeMemoryOrigin.Review> = emptyList(),
    val error: String? = null
) {
    val ready: Boolean get() = !loading && error == null
}

@Composable
internal fun rememberNativeMemoryReview(origin: NativeMemoryOrigin, project: String?,
    sourceText: String, storageScope: String): NativeMemoryReviewState {
    val runtimeChanged = stringResource(R.string.agclio_native_memory_review_runtime_changed)
    val readFailed = stringResource(R.string.agclio_native_memory_review_read_failed)
    var state by remember(origin, project, storageScope) { mutableStateOf(NativeMemoryReviewState()) }
    LaunchedEffect(origin, project, storageScope) {
        state = NativeMemoryReviewState()
        try {
            fun verify() {
                check(!AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode &&
                    MemoryBridgeClient.storageScope() == storageScope) { runtimeChanged }
            }
            verify()
            val notes = MemoryBridgeClient.list(storageScope).getOrThrow().second
            verify()
            state = NativeMemoryReviewState(loading = false, copies = origin.review(notes, project, sourceText))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            state = NativeMemoryReviewState(loading = false, error = failure.message ?: readFailed)
        }
    }
    return state
}

@Composable
internal fun NativeMemoryReviewContent(state: NativeMemoryReviewState) {
    if (state.loading) {
        DsLoadingRow(stringResource(R.string.agclio_native_memory_review_loading))
        return
    }
    state.error?.let {
        DsHintBanner(text = it, tone = DsStatusTone.DANGER)
        return
    }
    if (state.copies.isEmpty()) {
        DsEmptyState(icon = DsRoundedIcons.Memory, title = stringResource(R.string.agclio_native_memory_review_empty),
            kind = DsEmptyStateKind.INLINE)
        return
    }
    val (changed, edited, missing) = remember(state.copies) {
        Triple(
            state.copies.count { it.sourceChanged },
            state.copies.count { it.publicEdited },
            state.copies.count { it.originalExcerptPresent == false },
        )
    }
    val summary = stringResource(
        R.string.agclio_native_memory_review_summary, state.copies.size, changed, edited,
    )
    if (changed > 0 || edited > 0 || missing > 0) {
        DsHintBanner(text = summary, tone = DsStatusTone.WARNING)
    } else {
        DsSectionFooter(text = summary)
    }
    var showComparison by remember(state) { mutableStateOf(false) }
    DsSettingsRow(
        title = stringResource(R.string.agclio_native_memory_review_comparison),
        subtitle = stringResource(R.string.agclio_native_memory_review_records, state.copies.size),
        showChevron = true,
        onClick = { showComparison = true },
    )
    if (showComparison) {
        NativeMemoryReader(
            title = stringResource(R.string.agclio_native_memory_review_comparison),
            onDismiss = { showComparison = false },
        ) { padding ->
            LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = padding) {
                items(state.copies, key = { it.noteId }) { copy ->
                    DsSettingsRow(
                        title = copy.name,
                        subtitle = listOf(
                            stringResource(
                                if (copy.sourceChanged) R.string.agclio_native_memory_review_source_changed
                                else R.string.agclio_native_memory_review_source_unchanged,
                            ),
                            stringResource(
                                if (copy.publicEdited) R.string.agclio_native_memory_review_copy_edited
                                else R.string.agclio_native_memory_review_copy_unedited,
                            ),
                            when (copy.originalExcerptPresent) {
                                true -> stringResource(R.string.agclio_native_memory_review_excerpt_exists)
                                false -> stringResource(R.string.agclio_native_memory_review_excerpt_missing)
                                null -> stringResource(R.string.agclio_native_memory_review_excerpt_unknown)
                            },
                        ).joinToString(" · "),
                        subtitleMaxLines = 4,
                    )
                    DsHairlineDivider()
                }
            }
        }
    }
}

@Composable
internal fun NativeMemorySourceDialog(
    title: String,
    sourceText: String,
    onDismiss: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
) {
    NativeMemoryReader(title = title, onDismiss = onDismiss, actions = actions) { padding ->
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding)) {
            SelectionContainer {
                Text(text = sourceText, style = AgclioDesign.typography.codeBlock)
            }
        }
    }
}

@Composable
private fun NativeMemoryReader(
    title: String,
    onDismiss: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    val focusMotion = rememberDsFocusOverlayState(title)
    val latestDismiss by rememberUpdatedState(onDismiss)
    val dismissWithMotion = { focusMotion.dismiss { latestDismiss() } }
    DsFullScreenDialog(
        onDismissRequest = { latestDismiss() },
        focusOverlayMotion = focusMotion,
    ) {
        DsPageFrame(
            focusOverlayMotion = focusMotion,
            overlayHeader = true,
            header = {
                DsTopBar(
                    title = title,
                    navigationIcon = DsRoundedIcons.Back,
                    navigationDescription = stringResource(R.string.agent_approval_panel_back),
                    onNavigateBack = dismissWithMotion,
                    actions = actions,
                )
            },
        ) {
            content(
                PaddingValues(
                    start = AgclioDesign.spacing.lg,
                    top = LocalPageHeaderHeight.current + AgclioDesign.spacing.sm,
                    end = AgclioDesign.spacing.lg,
                    bottom = AgclioDesign.spacing.lg,
                )
            )
        }
    }
}
