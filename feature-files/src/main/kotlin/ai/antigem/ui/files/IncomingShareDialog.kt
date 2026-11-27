package ai.antigem.ui.files

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.SubcomposeAsyncImage
import ai.antigem.data.files.*
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.dsGroupedCardColor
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
                title = if (tooBig) stringResource(R.string.incoming_share_dialog_too_large_for_the_editor) else stringResource(R.string.incoming_share_dialog_this_may_not_work),
                message = if (tooBig) stringResource(R.string.incoming_share_dialog_is_not_a_text_file_and_is, item.name.toString(), (FileKinds.formatSize(item.size)).toString())
                else stringResource(R.string.incoming_share_dialog_is_not_text_the_code_editor_may, item.name.toString(), (item.kind.label.lowercase()).toString()),
                confirmLabel = if (tooBig) stringResource(R.string.incoming_share_dialog_save_to_folder) else stringResource(R.string.incoming_share_dialog_save_instead),
                dismissLabel = stringResource(R.string.agent_approval_panel_back),
                onConfirm = { step = ShareStep.PickFolder },
                onDismiss = { step = ShareStep.Choose },
                content = if (!tooBig) {
                    {
                        DsButton(
                            text = stringResource(R.string.explorer_dialogs_open_anyway),
                            onClick = { onOpenInEditor(item); onDismiss() },
                            kind = DsButtonKind.TEXT,
                            contentColor = MaterialTheme.colorScheme.error,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                } else null
            )
        }

        is ShareStep.Saving -> Dialog(onDismissRequest = {}, properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false)) {
            Surface(
                shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
                color = dsGroupedCardColor(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        if (s.total > 1) stringResource(R.string.incoming_share_dialog_saving_of, (s.index + 1).toString(), s.total.toString()) else stringResource(R.string.incoming_share_dialog_saving),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    val p = s.progress
                    if (p != null) {
                        DsProgress(progress = p, label = s.name)
                    } else {
                        DsLoadingRow(label = s.name)
                    }
                }
            }
        }

        is ShareStep.Saved -> {
            val savedOne = s.paths.singleOrNull()
            val textual = savedOne != null && FileKinds.of(savedOne.substringAfterLast('/')).isTextual
            val primaryLabel = when {
                textual && savedOne != null -> stringResource(R.string.file_link_handler_open_in_ide)
                s.paths.isNotEmpty() -> stringResource(R.string.incoming_share_dialog_show_in_files)
                else -> stringResource(R.string.checkpoint_restore_sheet_try_again)
            }
            DsConfirmDialog(
                title = when {
                    s.paths.isEmpty() -> stringResource(R.string.incoming_share_dialog_nothing_was_saved)
                    s.failed.isEmpty() -> if (s.paths.size == 1) stringResource(R.string.incoming_share_dialog_saved) else stringResource(R.string.incoming_share_dialog_saved_files, s.paths.size.toString())
                    else -> stringResource(R.string.incoming_share_dialog_saved_failed, s.paths.size.toString(), s.failed.size.toString())
                },
                confirmLabel = primaryLabel,
                dismissLabel = stringResource(R.string.browser_screen_done),
                onConfirm = {
                    when {
                        textual && savedOne != null -> {
                            onOpenSavedInIde(savedOne, savedOne.substringAfterLast('/'), single?.size ?: 0)
                            onDismiss()
                        }
                        s.paths.isNotEmpty() -> {
                            onShowInFiles(s.folder)
                            onDismiss()
                        }
                        else -> step = ShareStep.Choose
                    }
                },
                onDismiss = onDismiss
            ) {
                if (savedOne != null) Text(savedOne, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                else if (s.paths.isNotEmpty()) Text(stringResource(R.string.incoming_share_dialog_in, s.folder.toString()), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                s.failed.take(4).forEach { Text(it, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error) }
                if (textual) {
                    DsButton(
                        text = stringResource(R.string.incoming_share_dialog_show_in_files),
                        onClick = { onShowInFiles(s.folder); onDismiss() },
                        kind = DsButtonKind.OUTLINE,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        ShareStep.Choose -> Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(
                shape = RoundedCornerShape(AntiGemDesign.radii.sheet),
                color = dsGroupedCardColor(),
                modifier = Modifier.fillMaxWidth(0.92f).widthIn(max = 520.dp)
            ) {
                Column(Modifier.padding(20.dp)) {
                    Text(
                        if (single != null) stringResource(R.string.incoming_share_dialog_file_received) else stringResource(R.string.incoming_share_dialog_files_received, items.size.toString()),
                        fontSize = 21.sp, fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        if (single != null) stringResource(R.string.incoming_share_dialog_what_would_you_like_to_do_with) else stringResource(R.string.incoming_share_dialog_in_total_what_would_you_like_to, (FileKinds.formatSize(totalSize)).toString()),
                        fontSize = 13.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(14.dp))
                    LazyColumn(Modifier.heightIn(max = 220.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(items) { IncomingPreview(it) }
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
                        Icons.Outlined.DriveFolderUpload,
                        if (single != null) "保存到文件夹…" else "全部保存到文件夹…",
                        "可选择任意文件夹，例如某个项目或「下载」",
                        recommended = single == null || !single.kind.isTextual
                    ) { step = ShareStep.PickFolder }
                    Spacer(Modifier.height(4.dp))
                    DsButton(
                        text = stringResource(R.string.accounts_ui_cancel),
                        onClick = onDismiss,
                        kind = DsButtonKind.TEXT,
                        modifier = Modifier.align(Alignment.End)
                    )
                }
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
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(tint.copy(alpha = 0.13f)), contentAlignment = Alignment.Center) {
            val icon: @Composable () -> Unit = { Icon(FileKinds.icon(kind, item.name), null, tint = tint, modifier = Modifier.size(23.dp)) }
            if (kind == FileKind.IMAGE && item.uri != null) {
                SubcomposeAsyncImage(model = item.uri, contentDescription = null, contentScale = ContentScale.Crop, loading = { icon() }, error = { icon() }, modifier = Modifier.fillMaxSize())
            } else icon()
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
    val tint = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(16.dp),
        color = if (recommended) MaterialTheme.colorScheme.primary.copy(alpha = 0.10f) else MaterialTheme.colorScheme.surfaceContainerLow,
        border = if (recommended) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)) else null,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(tint.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = tint.copy(alpha = if (enabled) 1f else 0.4f), modifier = Modifier.size(21.dp))
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.45f))
                Text(subtitle, fontSize = 12.5.sp, color = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
