package ai.antigem.ui.files

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.ui.components.AttachmentTypeBadge
import ai.antigem.ui.components.attachmentThumbnailChrome
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import ai.antigem.data.files.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsTransferProgress
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsSheetHeightCap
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

    fun save(folder: String, singleName: String?) {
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
                    conflict = "rename"
                ) { sent -> if (item.size > 0) step = ShareStep.Saving(i, items.size, name, (sent.toFloat() / item.size).coerceIn(0f, 1f)) }
                val savedPath = r.path
                if (r.ok && savedPath != null) saved += savedPath else failed += "$name：${r.error ?: "失败"}"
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
                    onSave = { folder, name -> save(folder, name) },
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
            skipPartiallyExpanded = true,
            dismissible = false
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg)
                    .padding(bottom = AgclioDesign.spacing.xl),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    if (s.total > 1) stringResource(R.string.incoming_share_dialog_saving_of, (s.index + 1).toString(), s.total.toString()) else stringResource(R.string.incoming_share_dialog_saving),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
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

        ShareStep.Choose -> DsBottomSheet(
            onDismiss = onDismiss,
            skipPartiallyExpanded = true
        ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = AgclioDesign.spacing.lg)
                        .padding(bottom = AgclioDesign.spacing.xl)
                ) {
                    Text(
                        if (single != null) stringResource(R.string.incoming_share_dialog_file_received) else stringResource(R.string.incoming_share_dialog_files_received, items.size.toString()),
                        fontSize = 21.sp, fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        if (single != null) stringResource(R.string.incoming_share_dialog_what_would_you_like_to_do_with) else stringResource(R.string.incoming_share_dialog_in_total_what_would_you_like_to, (FileKinds.formatSize(totalSize)).toString()),
                        fontSize = 13.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(14.dp))
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items.take(20).forEach { IncomingPreview(it) }
                        if (items.size > 20) {
                            Text(
                                text = stringResource(R.string.explorer_dialogs_and_more, (items.size - 20).toString()),
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    if (single != null) {
                        val k = single.kind
                        when {
                            k.isTextual -> {
                                if (single.size > MAX_EDITOR_TEXT) {
                                    ShareOption(DsRoundedIcons.Code, "在代码编辑器中打开", "对编辑器来说太大了（${FileKinds.formatSize(single.size)}）", enabled = false) {}
                                } else {
                                    ShareOption(DsRoundedIcons.Code, "在代码编辑器中打开", "先编辑，稍后再保存到任意位置", recommended = true) { onOpenInEditor(single); onDismiss() }
                                }
                                if (k == FileKind.MARKDOWN && single.uri != null) {
                                    ShareOption(DsRoundedIcons.Eye, "预览", "渲染后的 Markdown") { onPreviewMarkdown(single); onDismiss() }
                                }
                            }
                            k == FileKind.IMAGE -> ShareOption(DsRoundedIcons.Image, "在 IDE 中查看", "可缩放的图片查看器") {
                                if (single.size > MAX_EDITOR_TEXT) step = ShareStep.ConfirmBinary else { onOpenInEditor(single); onDismiss() }
                            }
                            else -> ShareOption(DsRoundedIcons.Code, "在代码编辑器中打开", "不是文本文件：可能无法正常工作", warn = true) { step = ShareStep.ConfirmBinary }
                        }
                    }
                    ShareOption(
                        DsRoundedIcons.FolderOpen,
                        if (single != null) "保存到文件夹…" else "全部保存到文件夹…",
                        "可选择任意文件夹，例如某个项目或「下载」",
                        recommended = single == null || !single.kind.isTextual
                    ) { step = ShareStep.PickFolder }
                }
        }
    }
}

@Composable
private fun IncomingPreview(item: IncomingItem) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerLowest).padding(10.dp),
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
            Text(item.name, fontSize = 14.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            Text(
                listOfNotNull(kind.label, if (item.size >= 0) FileKinds.formatSize(item.size) else null).joinToString("  ·  "),
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            item.text?.let { Text(it.lineSequence().firstOrNull { l -> l.isNotBlank() }?.take(80) ?: "", fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
private fun ShareOption(icon: ImageVector, title: String, subtitle: String, recommended: Boolean = false, warn: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    ai.antigem.ui.designsystem.DsSettingsRow(
        title = title,
        subtitle = subtitle,
        icon = icon,
        enabled = enabled,
        destructive = warn,
        showChevron = true,
        modifier = Modifier
            .clip(RoundedCornerShape(AgclioDesign.radii.md))
            .background(if (recommended) ai.antigem.ui.designsystem.dsSoftSelectedFill() else Color.Transparent),
        onClick = onClick
    )
}
