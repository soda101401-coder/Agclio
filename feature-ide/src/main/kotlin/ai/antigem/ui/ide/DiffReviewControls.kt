package ai.antigem.ui.ide

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.DiffReviewDrafts
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.copyPlainTextToClipboard
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

internal data class DiffReviewTarget(val scope: String, val identity: String, val conversationId: String?)

internal class DiffReviewControls(
    val selecting: Boolean,
    val select: (Int) -> Unit,
    val selected: (Int) -> Boolean,
    val toolbar: @Composable () -> Unit
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun rememberDiffReviewControls(
    target: DiffReviewTarget,
    path: String,
    rawDiff: String,
    lines: List<ParsedDiffLine>
): DiffReviewControls {
    val context = LocalContext.current
    val store = remember(context) { context.getSharedPreferences("ide_diff_review", 0) }
    val identity = remember(target, path) { diffReviewHash(target.scope, target.identity, path) }
    val version = remember(rawDiff) { diffReviewHash(rawDiff) }
    var reviewed by remember(identity, version) { mutableStateOf(store.getString(identity, null)) }
    var selecting by remember(identity, version) { mutableStateOf(false) }
    var start by remember(identity, version) { mutableStateOf<Int?>(null) }
    var end by remember(identity, version) { mutableStateOf<Int?>(null) }
    var noteDialog by remember(identity, version) { mutableStateOf(false) }
    var draftDialog by remember(identity, version) { mutableStateOf(false) }
    var note by remember(identity, version) { mutableStateOf("") }
    val draftKey = "draft:$identity"
    var draft by remember(draftKey) { mutableStateOf(store.getString(draftKey, "").orEmpty()) }
    val coords = start?.let { first -> reviewCoordinates(lines, first, end ?: first) }

    if (noteDialog && coords != null) {
        DsConfirmDialog(
            title = stringResource(R.string.diff_review_note),
            message = "$path · $coords",
            confirmLabel = stringResource(R.string.diff_review_add),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            confirmEnabled = note.isNotBlank(),
            onDismiss = { noteDialog = false },
            onConfirm = {
                draft = listOf(draft, "`$path` ($coords; diff ${version.take(12)}): ${note.trim()}")
                    .filter { it.isNotBlank() }.joinToString("\n\n")
                store.edit().putString(draftKey, draft).apply()
                note = ""
                noteDialog = false
                selecting = false
                start = null
                end = null
            }
        ) { DsTextField(note, { note = it.take(2000) }, singleLine = false, minLines = 2, maxLines = 5) }
    }
    if (draftDialog) {
        val origin = target.conversationId
        DsConfirmDialog(
            title = stringResource(R.string.diff_review_draft),
            message = stringResource(if (origin == null) R.string.diff_review_copy_hint else R.string.diff_review_target_hint),
            confirmLabel = stringResource(if (origin == null) R.string.diff_review_copy else R.string.diff_review_queue),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            confirmEnabled = draft.isNotBlank(),
            onDismiss = { draftDialog = false },
            onConfirm = confirm@{
                if (origin == null) {
                    if (!copyPlainTextToClipboard(context, path, draft, toastMessage = context.getString(R.string.code_block_copied))) {
                        AppToastHelper.showToast(context.getString(R.string.diff_review_copy_failed), ChatToastType.ERROR)
                        return@confirm
                    }
                } else DiffReviewDrafts.offer(context, origin, draft)
                store.edit().remove(draftKey).apply()
                draft = ""
                draftDialog = false
            }
        ) { DsTextField(draft, { draft = it; store.edit().putString(draftKey, it).apply() }, singleLine = false, minLines = 3, maxLines = 9) }
    }
    return DiffReviewControls(
        selecting = selecting,
        select = { index ->
            if (selecting && reviewCoordinates(lines, index, index) != null) {
                val first = start
                if (first == null || end != null || reviewCoordinates(lines, first, index) == null) {
                    start = index
                    end = null
                } else end = index
            }
        },
        selected = { index ->
            start?.let { first -> index in minOf(first, end ?: first)..maxOf(first, end ?: first) } == true
        },
        toolbar = {
            val spacing = AgclioDesign.spacing
            FlowRow(
                Modifier.fillMaxWidth().padding(start = spacing.md, end = spacing.md, bottom = spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(spacing.xs),
                verticalArrangement = Arrangement.spacedBy(spacing.xs)
            ) {
                DsButton(
                    text = stringResource(if (selecting) R.string.diff_review_note else R.string.diff_review_pick),
                    kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT,
                    enabled = !selecting || coords != null,
                    onClick = { if (selecting) noteDialog = true else selecting = true }
                )
                if (selecting) {
                    DsButton(text = stringResource(R.string.accounts_ui_cancel), kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT,
                        onClick = { selecting = false; start = null; end = null })
                } else {
                    if (draft.isNotBlank()) {
                        DsButton(text = stringResource(R.string.diff_review_draft), kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT, onClick = { draftDialog = true })
                    }
                    DsButton(
                        text = stringResource(when {
                            reviewed == version -> R.string.diff_review_reviewed
                            reviewed != null -> R.string.diff_review_changed
                            else -> R.string.diff_review_mark
                        }),
                        kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT,
                        enabled = reviewed != version,
                        onClick = { store.edit().putString(identity, version).apply(); reviewed = version }
                    )
                }
            }
            if (selecting) Text(
                text = stringResource(R.string.diff_review_pick_hint),
                modifier = Modifier.padding(start = spacing.md, end = spacing.md, bottom = spacing.xs),
                style = MaterialTheme.typography.labelSmall,
                color = AppColors.current.editorMuted
            )
        }
    )
}
