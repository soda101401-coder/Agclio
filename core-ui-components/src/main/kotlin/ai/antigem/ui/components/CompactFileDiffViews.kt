package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.chatContentColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private const val DEFAULT_SUMMARY_VISIBLE_FILES = 6
private const val SHEET_MAX_DIFF_LINES = 400

/**
 * Minimal single-row turn diff summary bar placed at the bottom of a completed turn.
 * Stays collapsed by default; expands into a flat file list and opens a bottom-sheet diff viewer on tap.
 */
@Composable
fun TurnFileDiffSummaryBar(
    block: StructuredBlock.FileDiff,
    modifier: Modifier = Modifier,
) {
    if (block.entries.isEmpty()) return
    var expanded by rememberSaveable(block.id) { mutableStateOf(false) }
    val counts = remember(block.entries) { block.entries.map(::resolveDiffCounts) }
    val totalAdded = remember(counts) { counts.sumOf { it.first } }
    val totalRemoved = remember(counts) { counts.sumOf { it.second } }
    val scheme = MaterialTheme.colorScheme
    val contentColors = chatContentColors()
    val isDark = isAppInDarkTheme()
    val cardBg = scheme.onSurface.copy(alpha = if (isDark) 0.06f else 0.04f)
    val cardBorder = scheme.outlineVariant.copy(alpha = if (isDark) 0.30f else 0.42f)
    val dividerColor = scheme.onSurface.copy(alpha = if (isDark) 0.10f else 0.07f)
    val chevronRotation = AppMotion.disclosureRotation(expanded)

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = cardBg,
        contentColor = scheme.onSurface,
        border = BorderStroke(0.5.dp, cardBorder),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(38.dp)
                .clickable { expanded = !expanded }
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(
                imageVector = DsRoundedIcons.Diff,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = stringResource(R.string.agclio_execution_files_changed, block.entries.size),
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (totalAdded > 0) {
                DiffCountText("+$totalAdded", contentColors.success)
            }
            if (totalRemoved > 0) {
                DiffCountText("-$totalRemoved", contentColors.error)
            }
            Spacer(Modifier.weight(1f))
            Icon(
                imageVector = DsRoundedIcons.Right,
                contentDescription = null,
                tint = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                modifier = Modifier
                    .size(14.dp)
                    .graphicsLayer { rotationZ = chevronRotation.value },
            )
        }
        DsExpandableContent(expanded = expanded) {
            Column(modifier = Modifier.fillMaxWidth()) {
                DsHairlineDivider(
                    modifier = Modifier.padding(horizontal = 12.dp),
                    color = dividerColor,
                )
                CompactFileDiffList(
                    block = block,
                    horizontalPadding = 12.dp,
                    maxCollapsedFiles = DEFAULT_SUMMARY_VISIBLE_FILES,
                )
            }
        }
        }
    }
}

/**
 * Flat minimal file list for the execution capsule's DIFF tab and the expanded bottom summary bar.
 * Avoids nested cards and auto-expanded diffs; tapping a file opens [FileDiffPreviewSheet].
 */
@Composable
fun CompactFileDiffList(
    block: StructuredBlock.FileDiff,
    modifier: Modifier = Modifier,
    horizontalPadding: androidx.compose.ui.unit.Dp = 4.dp,
    maxCollapsedFiles: Int = Int.MAX_VALUE,
) {
    if (block.entries.isEmpty()) return
    val links = LocalFileLinkHandler.current
    val scheme = MaterialTheme.colorScheme
    val contentColors = chatContentColors()
    val isDark = isAppInDarkTheme()
    val dividerColor = scheme.onSurface.copy(alpha = if (isDark) 0.10f else 0.07f)
    var showAll by remember(block.id, block.entries.size, maxCollapsedFiles) {
        mutableStateOf(block.entries.size <= maxCollapsedFiles)
    }
    var activeIndex by remember(block.id) { mutableStateOf<Int?>(null) }

    val visibleEntries = if (showAll) block.entries else block.entries.take(maxCollapsedFiles)
    val hiddenCount = (block.entries.size - visibleEntries.size).coerceAtLeast(0)

    Column(modifier = modifier.fillMaxWidth()) {
        visibleEntries.forEachIndexed { idx, entry ->
            if (idx > 0) {
                DsHairlineDivider(
                    modifier = Modifier.padding(horizontal = horizontalPadding),
                    color = dividerColor,
                )
            }
            val fileName = entry.path.substringAfterLast('/').ifBlank { entry.path }
            val shortParent = entry.path
                .substringBeforeLast('/', "")
                .substringAfterLast('/')
                .takeIf { it.isNotBlank() }
            val dotColor = changeTypeColor(entry.changeType, contentColors)
            val isDeleted = entry.changeType.equals("delete", ignoreCase = true)
            val hasPreview = entry.diffPreview.isNotBlank()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(36.dp)
                    .clickable {
                        when {
                            hasPreview -> activeIndex = idx
                            entry.path.isNotBlank() && !isDeleted -> links.onOpenFile(entry.path)
                            else -> activeIndex = idx
                        }
                    }
                    .padding(horizontal = horizontalPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = fileName,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (shortParent != null) {
                        Text(
                            text = shortParent,
                            fontSize = 11.sp,
                            color = scheme.onSurfaceVariant.copy(alpha = 0.65f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                val (addedCount, removedCount) = remember(entry) { resolveDiffCounts(entry) }
                if (addedCount > 0) DiffCountText("+$addedCount", contentColors.success)
                if (removedCount > 0) DiffCountText("-$removedCount", contentColors.error)
                Icon(
                    imageVector = DsRoundedIcons.Right,
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant.copy(alpha = 0.58f),
                    modifier = Modifier.size(13.dp),
                )
            }
        }
        if (block.entries.size > maxCollapsedFiles) {
            DsHairlineDivider(
                modifier = Modifier.padding(horizontal = horizontalPadding),
                color = dividerColor,
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(30.dp)
                    .clickable { showAll = !showAll },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (hiddenCount > 0) {
                        stringResource(R.string.agclio_execution_show_more_files, hiddenCount)
                    } else {
                        stringResource(R.string.agclio_execution_collapse_files)
                    },
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
    }

    val selected = activeIndex
    if (selected != null && selected in block.entries.indices) {
        FileDiffPreviewSheet(
            block = block,
            initialIndex = selected,
            onDismiss = { activeIndex = null },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FileDiffPreviewSheet(
    block: StructuredBlock.FileDiff,
    initialIndex: Int,
    onDismiss: () -> Unit,
) {
    val entries = block.entries
    if (entries.isEmpty()) return
    var currentIndex by remember(block.id, initialIndex, entries.size) {
        mutableIntStateOf(initialIndex.coerceIn(0, entries.lastIndex))
    }
    val entry = entries[currentIndex]
    val links = LocalFileLinkHandler.current
    val scheme = MaterialTheme.colorScheme
    val contentColors = chatContentColors()
    val isDark = isAppInDarkTheme()
    val dividerColor = scheme.onSurface.copy(alpha = if (isDark) 0.12f else 0.08f)
    val pillBg = scheme.onSurface.copy(alpha = if (isDark) 0.09f else 0.06f)
    val fileName = entry.path.substringAfterLast('/').ifBlank { entry.path }
    val isDeleted = entry.changeType.equals("delete", ignoreCase = true)
    val canOpenFile = entry.path.isNotBlank() && !isDeleted
    val canOpenDiff = entry.diffPreview.isNotBlank() && links.onOpenAgentDiff != null

    DsBottomSheet(onDismiss = onDismiss) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = fileName,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (entry.path.isNotBlank() && entry.path != fileName) {
                        Text(
                            text = entry.path,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (entries.size > 1) {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(pillBg)
                            .height(28.dp)
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val hasPrev = currentIndex > 0
                        val hasNext = currentIndex < entries.lastIndex
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .clickable(enabled = hasPrev) { currentIndex-- }
                                .alpha(if (hasPrev) 1f else 0.3f),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Left,
                                contentDescription = stringResource(R.string.agclio_execution_prev_file),
                                tint = scheme.onSurface,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                        Text(
                            text = "${currentIndex + 1}/${entries.size}",
                            fontSize = 11.sp,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .clickable(enabled = hasNext) { currentIndex++ }
                                .alpha(if (hasNext) 1f else 0.3f),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Right,
                                contentDescription = stringResource(R.string.agclio_execution_next_file),
                                tint = scheme.onSurface,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(pillBg)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Close,
                        contentDescription = stringResource(R.string.agclio_execution_close),
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
            DsHairlineDivider(color = dividerColor)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 140.dp, max = 420.dp)
                    .background(AppColors.editorBg),
            ) {
                if (entry.diffPreview.isBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.agclio_execution_diff_no_preview),
                            fontSize = 12.5.sp,
                            color = AppColors.editorText.copy(alpha = 0.6f),
                        )
                    }
                } else {
                    val diffLines = remember(entry.diffPreview) {
                        entry.diffPreview.lines().take(SHEET_MAX_DIFF_LINES)
                    }
                    val lineNumbers = remember(diffLines) { diffNewLineNumbers(diffLines) }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(vertical = 8.dp),
                    ) {
                        diffLines.forEachIndexed { index, line ->
                            val sourceLine = lineNumbers[index]?.takeIf { canOpenFile }
                            val (bg, fg) = when {
                                line.startsWith("+") && !line.startsWith("+++") ->
                                    AppColors.editorAddedBg to AppColors.editorAddedText
                                line.startsWith("-") && !line.startsWith("---") ->
                                    AppColors.editorRemovedBg to AppColors.editorRemovedText
                                line.startsWith("@@") ->
                                    AppColors.editorInfoBg to AppColors.editorInfoText
                                else -> Color.Transparent to AppColors.editorText
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(bg)
                                    .padding(end = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (sourceLine != null) {
                                    Text(
                                        text = sourceLine.toString(),
                                        fontSize = 10.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = AppColors.editorInfoText.copy(alpha = 0.72f),
                                        modifier = Modifier
                                            .widthIn(min = 38.dp)
                                            .clickable {
                                                onDismiss()
                                                links.onOpenFile("${entry.path}:$sourceLine")
                                            }
                                            .padding(start = 8.dp, end = 8.dp),
                                    )
                                } else {
                                    Spacer(Modifier.width(38.dp))
                                }
                                Text(
                                    text = line.ifEmpty { " " },
                                    fontSize = 11.sp,
                                    lineHeight = 17.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = fg,
                                    modifier = Modifier.padding(horizontal = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
            DsHairlineDivider(color = dividerColor)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(changeTypeColor(entry.changeType, contentColors)),
                )
                Text(
                    text = changeTypeLabel(entry.changeType),
                    fontSize = 12.sp,
                    color = scheme.onSurfaceVariant,
                )
                val (addedCount, removedCount) = remember(entry) { resolveDiffCounts(entry) }
                if (addedCount > 0) DiffCountText("+$addedCount", contentColors.success)
                if (removedCount > 0) DiffCountText("-$removedCount", contentColors.error)
                Spacer(Modifier.weight(1f))
                if (canOpenDiff) {
                    DsButton(
                        text = stringResource(R.string.agclio_execution_open_diff),
                        onClick = {
                            onDismiss()
                            links.onOpenAgentDiff?.invoke(block.id, entry)
                        },
                        kind = DsButtonKind.TEXT,
                        size = DsButtonSize.COMPACT,
                    )
                }
                if (canOpenFile) {
                    DsButton(
                        text = stringResource(R.string.agclio_execution_open_file),
                        onClick = {
                            onDismiss()
                            links.onOpenFile(entry.path)
                        },
                        kind = DsButtonKind.SECONDARY,
                        size = DsButtonSize.COMPACT,
                    )
                }
            }
        }
    }
}

private fun resolveDiffCounts(entry: FileDiffEntry): Pair<Int, Int> {
    if (entry.addedLines != null || entry.removedLines != null) {
        return (entry.addedLines ?: 0) to (entry.removedLines ?: 0)
    }
    if (entry.diffPreview.isBlank()) return 0 to 0
    var added = 0
    var removed = 0
    entry.diffPreview.lineSequence().forEach { line ->
        when {
            line.startsWith("+++ ") || line.startsWith("--- ") -> Unit
            line.startsWith("+") -> added++
            line.startsWith("-") -> removed++
        }
    }
    return added to removed
}

@Composable
private fun DiffCountText(text: String, color: Color) {
    Text(
        text = text,
        fontSize = 11.5.sp,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        color = color,
        maxLines = 1,
    )
}

private fun changeTypeColor(
    changeType: String,
    contentColors: ai.antigem.theme.ChatContentColors,
): Color = when {
    changeType.equals("add", ignoreCase = true) -> contentColors.success
    changeType.equals("delete", ignoreCase = true) -> contentColors.error
    else -> contentColors.editing
}

@Composable
private fun changeTypeLabel(changeType: String): String = when {
    changeType.equals("add", ignoreCase = true) -> stringResource(R.string.agclio_execution_change_added)
    changeType.equals("delete", ignoreCase = true) -> stringResource(R.string.agclio_execution_change_deleted)
    else -> stringResource(R.string.agclio_execution_change_modified)
}
