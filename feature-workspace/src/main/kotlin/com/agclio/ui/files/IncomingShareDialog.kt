package com.agclio.ui.files

import com.agclio.ui.designsystem.DsRoundedIcons

import com.agclio.core.resources.R
import com.agclio.feature.workspace.R as WorkspaceR
import com.agclio.ui.components.AttachmentTypeBadge
import com.agclio.ui.components.attachmentThumbnailChrome
import androidx.activity.compose.BackHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.SubcomposeAsyncImage
import com.agclio.data.files.*
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsTransferProgress
import com.agclio.ui.designsystem.dsSheetHeightCap
import kotlinx.coroutines.launch

private const val MAX_EDITOR_TEXT = 20L * 1024 * 1024
private const val MAX_EDITOR_BINARY = 2L * 1024 * 1024

private sealed class ShareStep {
    object Choose : ShareStep()
    object ConfirmBinary : ShareStep()
    object PickFolder : ShareStep()
    data class Saving(val index: Int, val total: Int, val name: String, val progress: Float?) : ShareStep()
    data class Saved(val folder: String, val paths: List<String>, val failed: List<String>) : ShareStep()
}

/**
 * Shown when another app shares or opens files with AntiGem: open in the code editor, preview Markdown, or save into
 * any folder (streamed through the IDE bridge, so it also works for a Linux distro or a remote server).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IncomingShareDialog(
    items: List<IncomingItem>,
    onOpenInEditor: (IncomingItem) -> Unit,
    onPreviewMarkdown: (IncomingItem) -> Unit,
    onOpenSavedInIde: (path: String, name: String, size: Long) -> Unit,
    onShowInFiles: (folder: String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf<ShareStep>(ShareStep.Choose) }
    val single = items.singleOrNull()
    val totalSize = items.sumOf { it.size.coerceAtLeast(0) }

    fun save(folder: String, singleName: String?, overwrite: Boolean = false) {
        scope.launch {
            val saved = mutableListOf<String>()
            val failed = mutableListOf<String>()
            items.forEachIndexed { i, item ->
                val name = if (items.size == 1 && !singleName.isNullOrBlank()) singleName else item.name
                step = ShareStep.Saving(i, items.size, name, null)
                val r = FileExplorerApi.upload(
                    input = {
                        item.text?.byteInputStream()
                            ?: context.contentResolver.openInputStream(item.uri!!)
                            ?: throw java.io.IOException("无法读取 $name")
                    },
                    length = item.size,
                    targetPath = "${folder.trimEnd('/')}/$name",
                    conflict = incomingShareConflict(singleName != null, overwrite)
                ) { sent -> if (item.size > 0) step = ShareStep.Saving(i, items.size, name, (sent.toFloat() / item.size).coerceIn(0f, 1f)) }
                val savedPath = r.path
                if (r.ok && incomingShareSavedPath(savedPath, if (singleName == null) null else name) != null) saved += requireNotNull(savedPath)
                else failed += "$name：${r.error ?: "未确认保存路径"}"
            }
            step = ShareStep.Saved(folder, saved, failed)
        }
    }

    when (val s = step) {
        ShareStep.PickFolder -> {
            if (single != null) {
                FileExplorerDialog(
                    stateKey = "import",
                    title = stringResource(R.string.workspace_file_save_shared),
                    saveFileName = single.name,
                    onSave = { folder, name, overwrite -> save(folder, name, overwrite) },
                    showClipboard = false,
                    onDismiss = { step = ShareStep.Choose }
                )
            } else {
                FileExplorerDialog(
                    stateKey = "import",
                    title = stringResource(R.string.workspace_file_save_shared_many, items.size),
                    confirmLabel = stringResource(R.string.workspace_file_save_here),
                    onConfirmFolder = { folder -> save(folder, null) },
                    showClipboard = false,
                    onDismiss = { step = ShareStep.Choose }
                )
            }
        }

        ShareStep.ConfirmBinary -> {
            val item = single ?: return
            val tooBig = item.size > MAX_EDITOR_BINARY
            DsConfirmDialog(
                title = stringResource(
                    if (tooBig) R.string.incoming_share_dialog_too_large_for_the_editor
                    else R.string.incoming_share_dialog_this_may_not_work,
                ),
                message = if (tooBig) {
                    stringResource(
                        R.string.incoming_share_dialog_is_not_a_text_file_and_is,
                        item.name,
                        FileKinds.formatSize(item.size),
                    )
                } else {
                    stringResource(
                        R.string.incoming_share_dialog_is_not_text_the_code_editor_may,
                        item.name,
                        item.kind.label.lowercase(),
                    )
                },
                confirmLabel = stringResource(
                    if (tooBig) R.string.incoming_share_dialog_save_to_folder
                    else R.string.explorer_dialogs_open_anyway,
                ),
                dismissLabel = stringResource(R.string.agent_approval_panel_back),
                destructive = !tooBig,
                onConfirm = {
                    if (tooBig) step = ShareStep.PickFolder
                    else { onOpenInEditor(item); onDismiss() }
                },
                onDismiss = { step = ShareStep.Choose },
            )
        }

        is ShareStep.Saving -> DsBottomSheet(
            onDismiss = {},
            title = if (s.total > 1) stringResource(R.string.incoming_share_dialog_saving_of, (s.index + 1).toString(), s.total.toString()) else stringResource(R.string.incoming_share_dialog_saving),
            skipPartiallyExpanded = true,
            dismissible = false
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                    .padding(bottom = AgclioDesign.spacing.xl),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                DsTransferProgress(
                    label = s.name,
                    progress = s.progress,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        is ShareStep.Saved -> {
            val savedOne = s.paths.singleOrNull()
            val textual = savedOne != null && FileKinds.of(savedOne.substringAfterLast('/')).isTextual
            val title = when {
                s.paths.isEmpty() -> stringResource(R.string.incoming_share_dialog_nothing_was_saved)
                s.failed.isEmpty() -> if (s.paths.size == 1) {
                    stringResource(R.string.incoming_share_dialog_saved)
                } else {
                    stringResource(R.string.incoming_share_dialog_saved_files, s.paths.size.toString())
                }
                else -> stringResource(R.string.incoming_share_dialog_saved_failed, s.paths.size.toString(), s.failed.size.toString())
            }
            DsBottomSheet(onDismiss = onDismiss) {
                Column(Modifier.fillMaxWidth().dsSheetHeightCap(0.84f).padding(horizontal = AgclioDesign.spacing.lg)) {
                    DsSheetHeader(title = title)
                    DsSheetScrollColumn(
                        modifier = Modifier.weight(1f, fill = false),
                        contentPadding = PaddingValues(bottom = AgclioDesign.spacing.md),
                    ) {
                        if (s.paths.isNotEmpty()) {
                            DsSectionFooter(
                                text = savedOne ?: stringResource(R.string.incoming_share_dialog_in, s.folder),
                            )
                        }
                        if (savedOne != null && textual) {
                            DsSettingsRow(
                                title = stringResource(R.string.file_link_handler_open_in_ide),
                                icon = DsRoundedIcons.Code,
                                showChevron = true,
                                onClick = {
                                    onOpenSavedInIde(savedOne, savedOne.substringAfterLast('/'), single?.size ?: 0)
                                    onDismiss()
                                },
                            )
                            DsInsetDivider()
                        }
                        if (s.paths.isNotEmpty()) {
                            DsSettingsRow(
                                title = stringResource(R.string.incoming_share_dialog_show_in_files),
                                icon = DsRoundedIcons.FolderOpen,
                                showChevron = true,
                                onClick = { onShowInFiles(s.folder); onDismiss() },
                            )
                        } else {
                            DsSettingsRow(
                                title = stringResource(R.string.checkpoint_restore_sheet_try_again),
                                icon = DsRoundedIcons.Refresh,
                                onClick = { step = ShareStep.Choose },
                            )
                        }
                        s.failed.forEach { failure ->
                            DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                            Text(
                                text = failure,
                                style = AgclioDesign.typography.rowSubtitle,
                                modifier = Modifier.fillMaxWidth().padding(AgclioDesign.spacing.md),
                            )
                        }
                    }
                }
            }
        }

        ShareStep.Choose -> {
            var reviewingFiles by remember { mutableStateOf(false) }
            val title = if (single == null) {
                stringResource(R.string.incoming_share_dialog_files_received, items.size.toString())
            } else stringResource(R.string.incoming_share_dialog_file_received)
            DsBottomSheet(onDismiss = onDismiss, dismissible = !reviewingFiles) {
                BackHandler(enabled = reviewingFiles) { reviewingFiles = false }
                DsMorphingContent(
                    targetState = reviewingFiles,
                    modifier = Modifier.fillMaxWidth(),
                    direction = { _, showing -> if (showing) 1 else -1 },
                    label = "incoming_share_review",
                ) { showFiles ->
                    Column(Modifier.fillMaxWidth().dsSheetHeightCap(0.84f).padding(horizontal = AgclioDesign.spacing.lg)) {
                        DsSheetHeader(
                            title = if (showFiles) stringResource(WorkspaceR.string.workspace_share_review_files) else title,
                            leading = if (showFiles) {
                                {
                                    DsIconButton(
                                        icon = DsRoundedIcons.Back,
                                        label = stringResource(R.string.agent_approval_panel_back),
                                        onClick = { reviewingFiles = false },
                                    )
                                }
                            } else null,
                        )
                        DsSheetScrollColumn(
                            modifier = Modifier.weight(1f, fill = false),
                            contentPadding = PaddingValues(bottom = AgclioDesign.spacing.lg),
                        ) {
                            if (showFiles) {
                                items.take(20).forEachIndexed { index, item ->
                                    if (index > 0) DsInsetDivider()
                                    IncomingPreview(item)
                                }
                                if (items.size > 20) {
                                    DsSectionFooter(
                                        text = stringResource(R.string.explorer_dialogs_and_more, (items.size - 20).toString()),
                                    )
                                }
                            } else {
                                single?.let { item ->
                                    IncomingPreview(item)
                                    DsInsetDivider()
                                    when {
                                        item.kind.isTextual -> {
                                            val fitsEditor = item.size <= MAX_EDITOR_TEXT
                                            ShareOption(
                                                icon = DsRoundedIcons.Code,
                                                title = stringResource(R.string.file_link_handler_open_in_ide),
                                                subtitle = if (fitsEditor) null else stringResource(
                                                    WorkspaceR.string.workspace_share_editor_size_limit, FileKinds.formatSize(item.size),
                                                ),
                                                recommended = fitsEditor,
                                                enabled = fitsEditor,
                                            ) { onOpenInEditor(item); onDismiss() }
                                            if (item.kind == FileKind.MARKDOWN && item.uri != null) {
                                                ShareOption(DsRoundedIcons.Eye, stringResource(R.string.workspace_file_preview)) {
                                                    onPreviewMarkdown(item)
                                                    onDismiss()
                                                }
                                            }
                                        }
                                        item.kind == FileKind.IMAGE -> ShareOption(
                                            DsRoundedIcons.Image,
                                            stringResource(R.string.file_link_handler_open_in_ide),
                                        ) {
                                            if (item.size > MAX_EDITOR_TEXT) step = ShareStep.ConfirmBinary
                                            else { onOpenInEditor(item); onDismiss() }
                                        }
                                        else -> ShareOption(
                                            DsRoundedIcons.Code,
                                            stringResource(R.string.file_link_handler_open_in_ide),
                                            subtitle = stringResource(WorkspaceR.string.workspace_share_not_text),
                                            warn = true,
                                        ) { step = ShareStep.ConfirmBinary }
                                    }
                                    DsInsetDivider()
                                }
                                ShareOption(
                                    DsRoundedIcons.FolderOpen,
                                    stringResource(
                                        if (single == null) WorkspaceR.string.workspace_share_save_all
                                        else R.string.incoming_share_dialog_save_to_folder,
                                    ),
                                    recommended = single == null || !single.kind.isTextual,
                                ) { step = ShareStep.PickFolder }
                                if (single == null && items.isNotEmpty()) {
                                    DsInsetDivider()
                                    DsSettingsRow(
                                        title = stringResource(WorkspaceR.string.workspace_share_review_files),
                                        trailingText = FileKinds.formatSize(totalSize),
                                        icon = DsRoundedIcons.File,
                                        showChevron = true,
                                        onClick = { reviewingFiles = true },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun IncomingPreview(item: IncomingItem) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val kind = item.kind
        val tint = FileKinds.color(kind, item.name, MaterialTheme.colorScheme.primary)
        if (kind == FileKind.IMAGE && item.uri != null) {
            Box(
                modifier = Modifier.size(44.dp).attachmentThumbnailChrome(),
                contentAlignment = Alignment.Center,
            ) {
                val icon: @Composable () -> Unit = {
                    Icon(fileKindIcon(kind, item.name), null, tint = tint, modifier = Modifier.size(23.dp))
                }
                SubcomposeAsyncImage(
                    model = item.uri,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    loading = { icon() }, error = { icon() },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        } else {
            AttachmentTypeBadge(
                name = item.name,
                uri = item.uri?.toString().orEmpty(),
                isAudio = kind == FileKind.AUDIO,
                isVideo = kind == FileKind.VIDEO,
                isFolder = kind == FileKind.FOLDER,
                size = 44.dp,
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(item.name, style = AgclioDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            Text(
                listOfNotNull(kind.label, if (item.size >= 0) FileKinds.formatSize(item.size) else null).joinToString("  ·  "),
                style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            item.text?.let { Text(it.lineSequence().firstOrNull { l -> l.isNotBlank() }?.take(80) ?: "", style = AgclioDesign.typography.rowSubtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
private fun ShareOption(icon: ImageVector, title: String, subtitle: String? = null, recommended: Boolean = false, warn: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    com.agclio.ui.designsystem.DsSettingsRow(
        title = title,
        subtitle = subtitle,
        icon = icon,
        enabled = enabled,
        destructive = warn,
        showChevron = true,
        modifier = Modifier
            .clip(RoundedCornerShape(AgclioDesign.radii.md))
            .background(if (recommended) com.agclio.ui.designsystem.dsSoftSelectedFill() else Color.Transparent),
        onClick = onClick
    )
}

internal fun incomingShareConflict(singleTarget: Boolean, overwrite: Boolean): String =
    if (!singleTarget) "rename" else if (overwrite) "overwrite" else "fail"

internal fun incomingShareSavedPath(receipt: String?, exactName: String?): String? =
    receipt?.takeIf { it.isNotBlank() && (exactName == null || it.substringAfterLast('/') == exactName) }
