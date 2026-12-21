package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.data.memory.NativeMemoryOrigin
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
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
    val changed = state.copies.count { it.sourceChanged }
    val edited = state.copies.count { it.publicEdited }
    val missing = state.copies.count { it.originalExcerptPresent == false }
    DsHintBanner(
        text = stringResource(R.string.agclio_native_memory_review_summary, state.copies.size, changed, edited),
        tone = if (changed > 0 || edited > 0 || missing > 0) DsStatusTone.WARNING else DsStatusTone.NEUTRAL,
    )
    var expanded by remember(state.copies) { mutableStateOf(false) }
    DsGroupedCard {
        DsSettingsRow(
            title = stringResource(R.string.agclio_native_memory_review_comparison),
            subtitle = stringResource(R.string.agclio_native_memory_review_records, state.copies.size),
            expanded = expanded,
            onClick = { expanded = !expanded },
        )
        DsExpandableContent(expanded = expanded) {
            Column(Modifier.fillMaxWidth()) {
                val visible = state.copies.take(20)
                visible.forEach { copy ->
                    ai.antigem.ui.designsystem.DsHairlineDivider()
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
                            }
                        ).joinToString(" · ")
                    )
                }
            }
        }
    }
    if (expanded && state.copies.size > 20) {
        SettingsSectionFooter(stringResource(R.string.agclio_native_memory_review_more, state.copies.size - 20))
    }
}
