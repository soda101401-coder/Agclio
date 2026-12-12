package ai.antigem.ui.components

import ai.antigem.ui.files.fileKindIcon

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsInsetBlock
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.theme.AgclioDesign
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
import java.text.DateFormat
import java.util.Date
import java.util.Locale

data class FileDetailsInfo(
    val name: String,
    val fullPath: String,
    val extension: String,
    val sizeBytes: Long?,
    val lineCount: Int?,
    val lastModified: Long?,
    val exists: Boolean,
    val isMarkdown: Boolean
)

private fun fileDetailsReference(rawPath: String): FileDetailsInfo {
    val cleanPath = rawPath.removePrefix("file://").substringBefore("#")
    val file = File(cleanPath)
    val ext = file.extension.lowercase(Locale.ROOT)
    return FileDetailsInfo(
        name = file.name.ifBlank { cleanPath },
        fullPath = cleanPath,
        extension = ext,
        sizeBytes = null,
        lineCount = null,
        lastModified = null,
        exists = false,
        isMarkdown = ext == "md" || ext == "markdown",
    )
}

fun extractFileDetails(rawPath: String): FileDetailsInfo {
    val reference = fileDetailsReference(rawPath)
    val file = File(reference.fullPath)
    if (!file.exists()) return reference
    val size = file.length().takeIf { file.isFile }
    val lines = if (size != null && size < 5 * 1024 * 1024) {
        runCatching { file.useLines { it.count() } }.getOrNull()
    } else null
    return reference.copy(
        sizeBytes = size,
        lineCount = lines,
        lastModified = file.lastModified().takeIf { it > 0 },
        exists = true,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileDetailsDialog(
    filePath: String,
    onDismiss: () -> Unit,
    onOpenInIde: (path: String) -> Unit,
    onOpenMarkdownViewer: (path: String) -> Unit,
    onOpenWith: (path: String) -> Unit = onOpenInIde
) {
    val context = LocalContext.current
    val reference = remember(filePath) { fileDetailsReference(filePath) }
    val loaded = key(filePath) {
        produceState<FileDetailsInfo?>(initialValue = null) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val local = extractFileDetails(reference.fullPath)
                if (local.exists) local
                else ai.antigem.data.files.FileExplorerApi.stat(reference.fullPath).getOrNull()?.let { stat ->
                    local.copy(
                        sizeBytes = stat.size.takeIf { it >= 0 && !stat.isDir && !stat.partial },
                        exists = true,
                        lastModified = stat.modTime.takeIf { it > 0 }?.let {
                            if (it < 100_000_000_000L) it * 1000 else it
                        },
                    )
                } ?: local
            }
        }.value
    }
    val details = loaded ?: reference
    val date = details.lastModified?.let { DateFormat.getDateInstance().format(Date(it)) }
    val kind = remember(details.name) { ai.antigem.data.files.FileKinds.of(details.name) }
    // only text belongs in the editor; videos, PDFs, archives… get the app chooser
    val opensInIde = kind.isTextual

    DsBottomSheet(onDismiss = onDismiss, skipPartiallyExpanded = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                Icon(
                    imageVector = fileKindIcon(kind, details.name),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(AgclioDesign.iconSizes.lg),
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = details.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = if (details.extension.isNotBlank()) {
                            stringResource(R.string.file_link_handler_file, details.extension)
                        } else stringResource(R.string.file_link_handler_file_reference),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            DsInsetBlock(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.file_link_handler_full_path),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(details.fullPath, style = AgclioDesign.typography.codeInline)
                }
            }

            if (loaded == null) {
                DsLoadingRow(stringResource(R.string.file_link_handler_loading_details))
            } else {
                val sizeText = details.sizeBytes?.let { android.text.format.Formatter.formatFileSize(context, it) }
                val missing = stringResource(R.string.file_link_handler_metadata_unavailable)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FileLinkMetadataRow(stringResource(R.string.file_details_dialog_size), sizeText ?: missing)
                    details.lineCount?.let {
                        FileLinkMetadataRow(stringResource(R.string.file_link_handler_lines), it.toString())
                    }
                    FileLinkMetadataRow(stringResource(R.string.file_link_handler_modified), date ?: missing)
                }
            }

            DsActionPair(
                secondaryLabel = stringResource(R.string.file_link_handler_copy_path),
                primaryLabel = when {
                    details.isMarkdown -> stringResource(R.string.file_link_handler_read_markdown)
                    opensInIde -> stringResource(R.string.file_link_handler_open_in_ide)
                    else -> stringResource(R.string.file_link_handler_open_with)
                },
                onSecondary = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("File Path", details.fullPath))
                    AppToastHelper.showToast(context.getString(R.string.file_details_dialog_path_copied), ChatToastType.SUCCESS)
                },
                onPrimary = {
                    onDismiss()
                    when {
                        details.isMarkdown -> onOpenMarkdownViewer(details.fullPath)
                        opensInIde -> onOpenInIde(details.fullPath)
                        else -> onOpenWith(details.fullPath)
                    }
                }
            )
        }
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
                            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md)
                    ) {
                        Text(content, style = AgclioDesign.typography.codeBlock)
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md
                    ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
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

@Composable
private fun FileLinkMetadataRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        Text(
            label,
            modifier = Modifier.weight(1f),
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, modifier = Modifier.weight(1f), style = AgclioDesign.typography.rowSubtitle)
    }
}
