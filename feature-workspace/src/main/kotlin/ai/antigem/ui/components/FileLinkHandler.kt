package ai.antigem.ui.components

import ai.antigem.ui.files.fileKindIcon
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.ui.text.style.TextOverflow
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.theme.AgclioDesign
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File
import java.net.URI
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

private fun fileDetailsPath(rawPath: String): String? {
    if (!rawPath.startsWith("file:", ignoreCase = true)) return rawPath
    val uri = runCatching { URI(rawPath) }.getOrNull() ?: return null
    val authority = uri.rawAuthority
    if (authority != null && !authority.equals("localhost", ignoreCase = true)) return null
    return uri.path?.takeIf { it.startsWith('/') }
}

private fun fileDetailsReference(rawPath: String, localPath: String? = fileDetailsPath(rawPath)): FileDetailsInfo {
    val cleanPath = localPath ?: rawPath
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
    val path = fileDetailsPath(rawPath)
    val reference = fileDetailsReference(rawPath, path)
    val file = path?.let(::File) ?: return reference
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
    @Suppress("UNUSED_PARAMETER")
    onOpenMarkdownViewer: (path: String) -> Unit = onOpenInIde,
    onOpenWith: (path: String) -> Unit = onOpenInIde
) {
    val context = LocalContext.current
    val reference = remember(filePath) { fileDetailsReference(filePath) }
    var expanded by rememberSaveable(filePath) { mutableStateOf(false) }
    var metadataRetry by remember(filePath) { mutableIntStateOf(0) }
    val metadata = if (!expanded) null else key(filePath, metadataRetry) {
        produceState<Result<FileDetailsInfo>?>(initialValue = null) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (fileDetailsPath(filePath) == null) return@withContext Result.success(reference)
                val local = if (ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() ||
                    ai.antigem.data.local.RustPublicServices.isManagedFilePath(reference.fullPath)) reference
                    else extractFileDetails(reference.fullPath)
                if (local.exists) Result.success(local)
                else ai.antigem.data.files.FileExplorerApi.stat(reference.fullPath).map { stat ->
                    local.copy(
                        sizeBytes = stat.size.takeIf { it >= 0 && !stat.isDir && !stat.partial },
                        exists = true,
                        lastModified = stat.modTime.takeIf { it > 0 }?.let {
                            if (it < 100_000_000_000L) it * 1000 else it
                        },
                    )
                }
            }
        }.value
    }
    val details = metadata?.getOrNull() ?: reference
    val date = details.lastModified?.let { DateFormat.getDateInstance().format(Date(it)) }
    val kind = remember(details.name) { ai.antigem.data.files.FileKinds.of(details.name) }
    // only text belongs in the editor; videos, PDFs, archives… get the app chooser
    val opensInIde = kind.isTextual

    DsBottomSheet(onDismiss = onDismiss, animateContentSize = true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.lg)
                .padding(bottom = AgclioDesign.spacing.md),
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
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)) {
                    Text(details.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                    SelectionContainer {
                        Text(
                            details.fullPath,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = if (expanded) Int.MAX_VALUE else 1,
                            overflow = TextOverflow.MiddleEllipsis
                        )
                    }
                }
                DsIconButton(
                    icon = if (expanded) DsRoundedIcons.Up else DsRoundedIcons.More,
                    label = stringResource(if (expanded) R.string.agent_tool_call_card_collapse else R.string.text_selection_more),
                    onClick = { expanded = !expanded }
                )
            }
            if (expanded) {
                if (metadata == null) {
                    DsLoadingRow(stringResource(R.string.file_link_handler_loading_details))
                } else if (metadata.isFailure) {
                    DsHintBanner(
                        text = stringResource(R.string.file_link_handler_metadata_load_failed),
                        tone = DsStatusTone.WARNING,
                        actionLabel = stringResource(R.string.chat_screen_retry),
                        onAction = { metadataRetry++ }
                    )
                } else {
                    val sizeText = details.sizeBytes?.let { android.text.format.Formatter.formatFileSize(context, it) }
                    val missing = stringResource(R.string.file_link_handler_metadata_unavailable)
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                        FileLinkMetadataRow(stringResource(R.string.file_details_dialog_size), sizeText ?: missing)
                        details.lineCount?.let {
                            FileLinkMetadataRow(stringResource(R.string.file_link_handler_lines), it.toString())
                        }
                        FileLinkMetadataRow(stringResource(R.string.file_link_handler_modified), date ?: missing)
                    }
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
                    if (opensInIde) onOpenInIde(details.fullPath) else onOpenWith(details.fullPath)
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

    DsFullScreenDialog(onDismissRequest = onDismiss) {
        DsPageFrame(
            containerColor = MaterialTheme.colorScheme.background,
            overlayHeader = true,
            header = {
                TextReaderHeader(
                    title = fileName,
                    subtitle = null,
                    source = false,
                    onSourceChange = {},
                    renderedLabel = stringResource(R.string.agclio_reader_read),
                    copyLabel = stringResource(R.string.file_link_handler_copy_content),
                    onBack = onDismiss,
                    onCopy = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Markdown Content", content))
                        AppToastHelper.showToast(context.getString(R.string.code_block_copied), ChatToastType.SUCCESS)
                    },
                    // The existing host owns dismissal and editor navigation.
                    onEdit = { onOpenInIde(filePath) },
                    showSourceToggle = false
                )
            }
        ) {
            val headerHeight = LocalPageHeaderHeight.current
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = AgclioDesign.spacing.lg,
                    end = AgclioDesign.spacing.lg,
                    top = headerHeight + AgclioDesign.spacing.md,
                    bottom = AgclioDesign.spacing.md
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
