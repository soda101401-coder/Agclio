package ai.antigem.ui.components

import ai.antigem.ui.files.fileKindIcon

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.theme.AntiGemDesign
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.ui.designsystem.DsModalDialog
import androidx.compose.ui.window.DialogProperties
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class FileDetailsInfo(
    val name: String,
    val fullPath: String,
    val extension: String,
    val sizeBytes: Long,
    val lineCount: Int?,
    val lastModified: String,
    val exists: Boolean,
    val isMarkdown: Boolean
)

fun extractFileDetails(rawPath: String): FileDetailsInfo {
    val cleanPath = rawPath.removePrefix("file://").substringBefore("#")
    val file = File(cleanPath)
    val name = file.name.ifBlank { cleanPath.substringAfterLast('/') }
    val ext = file.extension.lowercase()
    val isMd = ext == "md" || ext == "markdown"

    var lineCount: Int? = null
    var size = 0L
    var lastModStr = "未知"
    val exists = file.exists()

    if (exists) {
        size = file.length()
        try {
            if (file.isFile && size < 5 * 1024 * 1024) {
                lineCount = file.readLines().size
            }
            val sdf = SimpleDateFormat("yyyy年M月d日 HH:mm:ss", Locale.getDefault())
            lastModStr = sdf.format(Date(file.lastModified()))
        } catch (e: Exception) {
            // Ignore read errors for system protected files
        }
    }

    return FileDetailsInfo(
        name = name,
        fullPath = cleanPath,
        extension = ext,
        sizeBytes = size,
        lineCount = lineCount,
        lastModified = lastModStr,
        exists = exists,
        isMarkdown = isMd
    )
}

@Composable
fun FileDetailsDialog(
    filePath: String,
    onDismiss: () -> Unit,
    onOpenInIde: (path: String) -> Unit,
    onOpenMarkdownViewer: (path: String) -> Unit,
    onOpenWith: (path: String) -> Unit = onOpenInIde
) {
    val context = LocalContext.current
    val details by produceState(
        initialValue = FileDetailsInfo(File(filePath).name, filePath, File(filePath).extension, 0, null, "—", false,
            File(filePath).extension.lowercase() in setOf("md", "markdown")),
        key1 = filePath
    ) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val local = extractFileDetails(filePath)
            if (local.exists) local
            else ai.antigem.data.files.FileExplorerApi.stat(filePath).getOrNull()?.let { stat ->
                local.copy(sizeBytes = stat.size, exists = true,
                    lastModified = if (stat.modTime > 0) java.text.SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
                        .format(Date(if (stat.modTime < 100_000_000_000L) stat.modTime * 1000 else stat.modTime)) else "—")
            } ?: local
        }
    }
    val kind = remember(details.name) { ai.antigem.data.files.FileKinds.of(details.name) }
    // only text belongs in the editor; videos, PDFs, archives… get the app chooser
    val opensInIde = kind.isTextual

    DsConfirmDialog(
        title = details.name,
        confirmLabel = when {
            details.isMarkdown -> stringResource(R.string.file_link_handler_read_markdown)
            opensInIde -> stringResource(R.string.file_link_handler_open_in_ide)
            else -> stringResource(R.string.file_link_handler_open_with)
        },
        dismissLabel = stringResource(R.string.accounts_ui_close),
        onConfirm = {
            onDismiss()
            when {
                details.isMarkdown -> onOpenMarkdownViewer(details.fullPath)
                opensInIde -> onOpenInIde(details.fullPath)
                else -> onOpenWith(details.fullPath)
            }
        },
        onDismiss = onDismiss
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.size(36.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = fileKindIcon(kind, details.name),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = if (details.extension.isNotBlank()) stringResource(R.string.file_link_handler_file, details.extension.toString()) else stringResource(R.string.file_link_handler_file_reference),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(10.dp)) {
                Text(
                    text = stringResource(R.string.file_link_handler_full_path),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = details.fullPath,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(stringResource(R.string.file_details_dialog_size), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    text = formatFileSize(details.sizeBytes),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            if (details.lineCount != null) {
                Column {
                    Text(stringResource(R.string.file_link_handler_lines), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text = stringResource(R.string.code_block_lines_2, details.lineCount.toString()),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
            Column {
                Text(stringResource(R.string.file_link_handler_modified), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    text = details.lastModified.take(12),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        DsButton(
            text = stringResource(R.string.file_link_handler_copy_path),
            onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("File Path", details.fullPath))
                AppToastHelper.showToast("路径已复制到剪贴板", ChatToastType.SUCCESS)
            },
            kind = DsButtonKind.OUTLINE,
            leadingIcon = DsRoundedIcons.Copy,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MarkdownDocViewerModal(
    filePath: String,
    content: String,
    onDismiss: () -> Unit,
    onOpenInIde: (path: String) -> Unit
) {
    val context = LocalContext.current
    val fileName = remember(filePath) { File(filePath).name }
    val blocks = remember(content) { parseMarkdownBlocks(content) }
    val listState = rememberLazyListState()
    var source by rememberSaveable(filePath) { mutableStateOf(false) }
    val sourceScroll = rememberScrollState()

    DsModalDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        ai.antigem.theme.ApplyDialogSystemBars(MaterialTheme.colorScheme.background)
        DsPageFrame(
            containerColor = MaterialTheme.colorScheme.background,
            header = {
                TextReaderHeader(
                    title = fileName,
                    subtitle = "Markdown",
                    source = source,
                    onSourceChange = { source = it },
                    renderedLabel = stringResource(R.string.agclio_reader_read),
                    copyLabel = stringResource(R.string.file_link_handler_copy_content),
                    onBack = onDismiss,
                    onCopy = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Markdown Content", content))
                        AppToastHelper.showToast(context.getString(R.string.code_block_copied), ChatToastType.SUCCESS)
                    },
                    // The existing host owns dismissal and editor navigation.
                    onEdit = { onOpenInIde(filePath) }
                )
            }
        ) {
            if (source) {
                SelectionContainer(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.fillMaxSize().verticalScroll(sourceScroll)
                            .padding(horizontal = AntiGemDesign.spacing.lg, vertical = AntiGemDesign.spacing.md)
                    ) {
                        Text(content, style = AntiGemDesign.typography.codeBlock)
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        horizontal = AntiGemDesign.spacing.lg, vertical = AntiGemDesign.spacing.md
                    ),
                    verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)
                ) {
                    itemsIndexed(blocks) { _, block ->
                        SelectionContainer {
                            MarkdownBlockView(block = block, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }
}

private fun formatFileSize(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB")
    val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt()
    return "%.1f %s".format(bytes / Math.pow(1024.0, digitGroups.toDouble()), units[digitGroups])
}
