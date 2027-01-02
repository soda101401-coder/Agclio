package com.agclio.ui.files

import com.agclio.core.resources.R
import com.agclio.data.files.ArchiveEntry
import com.agclio.data.files.ExplorerEntry
import com.agclio.data.files.ExplorerSide
import com.agclio.data.files.ExplorerSource
import com.agclio.data.files.FileKinds
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsFullScreenDialog
import androidx.compose.runtime.rememberUpdatedState
import com.agclio.ui.designsystem.rememberDsFocusOverlayState
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.LocalPageHeaderHeight
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** One long-list reader for both the file manager and linked archives. */
@Composable
internal fun ArchiveContentsDialog(
    entry: ExplorerEntry,
    onExtractHere: () -> Unit,
    onExtractTo: () -> Unit,
    onDismiss: () -> Unit,
    side: ExplorerSide = ExplorerSide.BRIDGE,
) {
    var entries by remember(entry.path, side) { mutableStateOf<List<ArchiveEntry>?>(null) }
    var truncated by remember(entry.path, side) { mutableStateOf(false) }
    var error by remember(entry.path, side) { mutableStateOf<String?>(null) }
    val unreadable = stringResource(R.string.workspace_file_cannot_read, entry.name)
    LaunchedEffect(entry.path, side) {
        ExplorerSource.of(side).archiveEntries(entry.path)
            .onSuccess { (items, isTruncated) -> entries = items; truncated = isTruncated }
            .onFailure { error = it.message?.takeIf(String::isNotBlank) ?: unreadable }
    }
    val archiveState = when {
        error != null -> 1
        entries == null -> 0
        else -> 2
    }
    val list = entries.orEmpty()
    val (fileCount, totalBytes) = remember(list) { list.count { !it.isDir } to list.sumOf { it.size } }
    val canExtract = FileKinds.isExtractable(entry.name) &&
        (side != ExplorerSide.PHONE || entry.name.endsWith(".zip", ignoreCase = true))

    val focusMotion = rememberDsFocusOverlayState(entry.path)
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
                    title = entry.name,
                    navigationIcon = DsRoundedIcons.Back,
                    navigationDescription = stringResource(R.string.agent_approval_panel_back),
                    onNavigateBack = dismissWithMotion,
                )
            },
        ) {
            val headerHeight = LocalPageHeaderHeight.current
            DsMorphingContent(
                targetState = archiveState,
                modifier = Modifier.fillMaxSize(),
                label = "archive_sheet_content",
            ) { state ->
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = AgclioDesign.spacing.screenHorizontal,
                        end = AgclioDesign.spacing.screenHorizontal,
                        top = headerHeight + AgclioDesign.spacing.sm,
                        bottom = AgclioDesign.spacing.xl,
                    ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                ) {
                    if (canExtract) {
                        item("archive_actions") {
                            DsActionPair(
                                secondaryLabel = stringResource(R.string.explorer_dialogs_extract_to),
                                primaryLabel = stringResource(R.string.explorer_dialogs_extract_here),
                                onSecondary = onExtractTo,
                                onPrimary = onExtractHere,
                            )
                        }
                    }
                    when (state) {
                        0 -> item("archive_loading") {
                            DsLoadingRow(label = stringResource(R.string.explorer_dialogs_reading))
                        }
                        1 -> item("archive_error") {
                            DsHintBanner(text = error ?: unreadable, tone = DsStatusTone.DANGER)
                        }
                        else -> {
                            item("archive_summary") {
                                DsSectionFooter(
                                    text = stringResource(
                                        R.string.explorer_dialogs_files_unpacked,
                                        fileCount.toString(),
                                        if (truncated) "+" else "",
                                        FileKinds.formatSize(totalBytes),
                                    ),
                                )
                            }
                            items(list) { archiveEntry -> ArchiveContentsRow(archiveEntry) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArchiveContentsRow(entry: ArchiveEntry) {
    val depth = entry.name.trimEnd('/').count { it == '/' }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = (depth * 12).coerceAtMost(72).dp, top = AgclioDesign.spacing.xs, bottom = AgclioDesign.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
    ) {
        Icon(
            imageVector = if (entry.isDir) DsRoundedIcons.Folder else fileKindIcon(FileKinds.of(entry.name), entry.name),
            contentDescription = null,
            tint = if (entry.isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(AgclioDesign.iconSizes.md),
        )
        Text(
            text = entry.name.trimEnd('/').substringAfterLast('/'),
            style = AgclioDesign.typography.rowTitle,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!entry.isDir) {
            Text(
                text = FileKinds.formatSize(entry.size),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
