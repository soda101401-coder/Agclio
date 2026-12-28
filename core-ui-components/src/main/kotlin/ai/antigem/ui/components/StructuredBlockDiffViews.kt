package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.chatContentColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Collapsible file diff summary card with `+added / -removed` badges and monospace diff preview.
 */
private const val DEFAULT_VISIBLE_FILES = 3

@Composable
fun FileDiffCard(
    block: StructuredBlock.FileDiff,
    modifier: Modifier = Modifier,
    initiallyExpanded: Boolean = false,
    showDiffPreview: Boolean = true
) {
    val detailed = LocalChatDisplayMode.current == ai.antigem.domain.model.ChatDisplayMode.DETAILED
    val defaultOpenAll = showDiffPreview && (detailed || initiallyExpanded)
    var showAllFiles by remember(block.id, defaultOpenAll, block.entries.size) {
        mutableStateOf(defaultOpenAll || block.entries.size <= DEFAULT_VISIBLE_FILES)
    }
    var expandedPaths by remember(block.id, defaultOpenAll) {
        mutableStateOf(
            if (defaultOpenAll) block.entries.mapIndexed { idx, e -> "${idx}_${e.path}" }.toSet()
            else emptySet()
        )
    }
    val links = LocalFileLinkHandler.current
    val totalAdded = block.entries.sumOf { it.addedLines ?: 0 }
    val totalRemoved = block.entries.sumOf { it.removedLines ?: 0 }
    val scheme = MaterialTheme.colorScheme
    val contentColors = chatContentColors()
    val isDark = isAppInDarkTheme()
    val dividerColor = scheme.onSurface.copy(alpha = if (isDark) 0.14f else 0.08f)
    val allKeys = remember(block.entries) { block.entries.mapIndexed { idx, e -> "${idx}_${e.path}" }.toSet() }
    val allExpanded = allKeys.isNotEmpty() && expandedPaths.containsAll(allKeys)
    val visibleEntries = if (showAllFiles) block.entries else block.entries.take(DEFAULT_VISIBLE_FILES)
    val hiddenCount = (block.entries.size - visibleEntries.size).coerceAtLeast(0)

    // Compact inset-grouped diff card: caps visible rows by default so multi-file edits never fill the screen.
    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.md, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            Text(
                text = stringResource(R.string.agclio_execution_files_changed, block.entries.size),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (totalAdded > 0) {
                Text(
                    text = "+$totalAdded",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColors.success,
                    maxLines = 1
                )
            }
            if (totalRemoved > 0) {
                Text(
                    text = "-$totalRemoved",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColors.error,
                    maxLines = 1
                )
            }
            Spacer(Modifier.weight(1f))
            if (showDiffPreview && block.entries.any { it.diffPreview.isNotBlank() }) {
                Text(
                    text = if (allExpanded) "全部收起" else "全部展开",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = scheme.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                        .clickable {
                            if (allExpanded) {
                                expandedPaths = emptySet()
                                if (!defaultOpenAll && block.entries.size > DEFAULT_VISIBLE_FILES) {
                                    showAllFiles = false
                                }
                            } else {
                                showAllFiles = true
                                expandedPaths = allKeys
                            }
                        }
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }
        visibleEntries.forEachIndexed { idx, entry ->
            DsHairlineDivider(
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
                color = dividerColor,
            )
            val rowKey = "${idx}_${entry.path}"
            val rowExpanded = showDiffPreview && rowKey in expandedPaths
            val fileName = entry.path.substringAfterLast('/').ifBlank { entry.path }
            val shortParent = entry.path
                .substringBeforeLast('/', "")
                .substringAfterLast('/')
                .takeIf { it.isNotBlank() }
            val dotColor = when {
                entry.changeType.equals("add", ignoreCase = true) -> contentColors.success
                entry.changeType.equals("delete", ignoreCase = true) -> contentColors.error
                else -> contentColors.editing
            }
            val chevronRotation = AppMotion.disclosureRotation(rowExpanded)
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            if (showDiffPreview && entry.diffPreview.isNotBlank()) {
                                expandedPaths = if (rowExpanded) expandedPaths - rowKey else expandedPaths + rowKey
                            } else if (entry.path.isNotBlank() && !entry.changeType.equals("delete", ignoreCase = true)) {
                                links.onOpenFile(entry.path)
                            }
                        }
                        .padding(horizontal = AgclioDesign.spacing.md, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = fileName,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (shortParent != null) {
                            Text(
                                text = shortParent,
                                fontSize = 11.sp,
                                color = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    entry.addedLines?.takeIf { it > 0 }?.let {
                        Text(
                            text = "+$it",
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColors.success
                        )
                    }
                    entry.removedLines?.takeIf { it > 0 }?.let {
                        Text(
                            text = "-$it",
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColors.error
                        )
                    }
                    if (showDiffPreview && entry.diffPreview.isNotBlank()) {
                        Icon(
                            imageVector = DsRoundedIcons.Right,
                            contentDescription = null,
                            tint = scheme.onSurfaceVariant,
                            modifier = Modifier
                                .size(AgclioDesign.iconSizes.sm)
                                .graphicsLayer { rotationZ = chevronRotation.value }
                        )
                    }
                }
                DsExpandableContent(expanded = rowExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = AgclioDesign.spacing.md,
                                end = AgclioDesign.spacing.md,
                                bottom = AgclioDesign.spacing.sm
                            )
                    ) {
                        FileDiffEntrySection(
                            entry = entry,
                            eventId = block.id,
                            links = links
                        )
                    }
                }
            }
        }
        if (block.entries.size > DEFAULT_VISIBLE_FILES) {
            DsHairlineDivider(
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md),
                color = dividerColor,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (hiddenCount > 0) {
                            showAllFiles = true
                        } else {
                            showAllFiles = false
                            val keptKeys = block.entries
                                .take(DEFAULT_VISIBLE_FILES)
                                .mapIndexed { idx, e -> "${idx}_${e.path}" }
                                .toSet()
                            expandedPaths = expandedPaths.intersect(keptKeys)
                        }
                    }
                    .padding(horizontal = AgclioDesign.spacing.md, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Text(
                    text = if (hiddenCount > 0) "展开剩余 $hiddenCount 个文件" else "收起文件列表",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = scheme.primary
                )
                Spacer(Modifier.width(4.dp))
                Icon(
                    imageVector = DsRoundedIcons.Right,
                    contentDescription = null,
                    tint = scheme.primary,
                    modifier = Modifier
                        .size(14.dp)
                        .graphicsLayer { rotationZ = if (hiddenCount > 0) 90f else -90f }
                )
            }
        }
    }
}

@Composable
private fun DiffStatBadge(text: String, color: Color) {
    Text(
        text = text,
        fontSize = 11.sp,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        color = color,
        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
    )
}

private val DIFF_HUNK = Regex("""^@@ -\d+(?:,(\d+))? \+(\d+)(?:,(\d+))? @@.*$""")

private inline fun scanDiffHunks(
    lines: Sequence<String>,
    onContentLine: (index: Int, prefix: Char, newLineNumber: Int?) -> Unit,
): Boolean {
    var foundHunk = false
    var next = 0
    var oldRemaining = 0
    var newRemaining = 0
    lines.forEachIndexed { index, line ->
        val hunk = DIFF_HUNK.matchEntire(line)
        if (hunk != null) {
            foundHunk = true
            oldRemaining = hunk.groupValues[1].toIntOrNull() ?: 1
            next = hunk.groupValues[2].toIntOrNull() ?: 0
            newRemaining = hunk.groupValues[3].toIntOrNull() ?: 1
        } else when {
            line.startsWith(" ") && oldRemaining > 0 && newRemaining > 0 -> {
                oldRemaining--
                newRemaining--
                onContentLine(index, ' ', (next++).takeIf { it > 0 })
            }
            line.startsWith("+") && newRemaining > 0 -> {
                newRemaining--
                onContentLine(index, '+', (next++).takeIf { it > 0 })
            }
            line.startsWith("-") && oldRemaining > 0 -> {
                oldRemaining--
                onContentLine(index, '-', null)
            }
            line.startsWith("\\") -> Unit
            else -> {
                oldRemaining = 0
                newRemaining = 0
            }
        }
    }
    return foundHunk
}

/** Only context and added lines exist in the new file. Removed lines remain in the diff. */
internal fun diffNewLineNumbers(lines: List<String>): List<Int?> =
    MutableList<Int?>(lines.size) { null }.also { numbers ->
        scanDiffHunks(lines.asSequence()) { index, _, lineNumber -> numbers[index] = lineNumber }
    }

/** Semantic line markers: hunk bodies take precedence over patch file headers. */
internal fun diffContentPrefixes(lines: List<String>): List<Char?> {
    val prefixes = MutableList<Char?>(lines.size) { null }
    val foundHunk = scanDiffHunks(lines.asSequence()) { index, prefix, _ -> prefixes[index] = prefix }
    if (!foundHunk) {
        lines.forEachIndexed { index, line ->
            val isFileHeader = (line.startsWith("--- ") && lines.getOrNull(index + 1)?.startsWith("+++ ") == true) ||
                (line.startsWith("+++ ") && lines.getOrNull(index - 1)?.startsWith("--- ") == true)
            if (!isFileHeader && (line.startsWith("+") || line.startsWith("-"))) {
                prefixes[index] = line.first()
            }
        }
    }
    return prefixes
}

/** Counts real hunk bodies when present; still accepts provider snippets without hunk headers. */
fun unifiedDiffCounts(text: String): Pair<Int, Int>? {
    val prefixes = diffContentPrefixes(text.lines())
    val added = prefixes.count { it == '+' }
    val removed = prefixes.count { it == '-' }
    return if (added > 0 || removed > 0) added to removed else null
}

@Composable
private fun FileDiffEntrySection(entry: FileDiffEntry, eventId: String, links: FileLinkHandler) {
    val canOpenDiff = entry.diffPreview.isNotBlank() && links.onOpenAgentDiff != null
    val canOpenFile = entry.path.isNotBlank() && !entry.changeType.equals("delete", ignoreCase = true)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = entry.path,
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                color = if (canOpenDiff || canOpenFile) chatContentColors().linkMuted else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).then(
                    if (canOpenDiff) Modifier.clickable { links.onOpenAgentDiff?.invoke(eventId, entry) }
                    else if (canOpenFile) Modifier.clickable { links.onOpenFile(entry.path) }
                    else Modifier
                )
            )
            entry.addedLines?.takeIf { it > 0 }?.let { DiffStatBadge("+$it", chatContentColors().success) }
            entry.removedLines?.takeIf { it > 0 }?.let { DiffStatBadge("-$it", chatContentColors().error) }
            if (entry.diffPreview.isNotBlank()) {
                MessageContentActionBar(text = entry.diffPreview, quoteText = "${entry.path}\n${entry.diffPreview}", fillWidth = false)
            }
        }
        if (entry.path.isNotBlank()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (entry.diffPreview.isNotBlank() && links.onOpenAgentDiff != null) {
                    DsButton(text = stringResource(R.string.agclio_execution_open_diff), onClick = { links.onOpenAgentDiff?.invoke(eventId, entry) }, kind = DsButtonKind.SECONDARY, size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT)
                }
                if (!entry.changeType.equals("delete", ignoreCase = true)) {
                    DsButton(text = stringResource(R.string.agclio_execution_open_file), onClick = { links.onOpenFile(entry.path) }, kind = DsButtonKind.TEXT, size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT)
                }
            }
        }
        if (entry.diffPreview.isNotBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                    .background(AppColors.editorBg)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .width(IntrinsicSize.Max)
                        .padding(8.dp)
                ) {
                    val diffLines = remember(entry.diffPreview) { entry.diffPreview.lines().take(60) }
                    val lineNumbers = remember(diffLines) { diffNewLineNumbers(diffLines) }
                    val prefixes = remember(diffLines) { diffContentPrefixes(diffLines) }
                    diffLines.forEachIndexed { index, line ->
                        val sourceLine = lineNumbers[index]?.takeIf { canOpenFile }
                        val (bg, fg) = when {
                            prefixes[index] == '+' ->
                                AppColors.editorAddedBg to AppColors.editorAddedText
                            prefixes[index] == '-' ->
                                AppColors.editorRemovedBg to AppColors.editorRemovedText
                            line.startsWith("@@") ->
                                AppColors.editorInfoBg to AppColors.editorInfoText
                            else -> Color.Transparent to AppColors.editorText
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(bg),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (sourceLine != null) Text(
                                text = sourceLine.toString(),
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                fontFamily = FontFamily.Monospace,
                                color = AppColors.editorInfoText,
                                modifier = Modifier.widthIn(min = 36.dp).clickable { links.onOpenFile("${entry.path}:$sourceLine") }.padding(end = 6.dp)
                            ) else Spacer(Modifier.width(36.dp))
                            Text(
                                text = line.ifEmpty { " " },
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                fontFamily = FontFamily.Monospace,
                                color = fg,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 4.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
