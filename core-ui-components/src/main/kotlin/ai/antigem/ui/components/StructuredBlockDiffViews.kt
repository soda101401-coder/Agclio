package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Collapsible file diff summary card with `+added / -removed` badges and monospace diff preview.
 */
@Composable
fun FileDiffCard(
    block: StructuredBlock.FileDiff,
    modifier: Modifier = Modifier,
    initiallyExpanded: Boolean = false,
    showDiffPreview: Boolean = true
) {
    val detailed = LocalChatDisplayMode.current == ai.antigem.domain.model.ChatDisplayMode.DETAILED
    val defaultCardExpanded = detailed || initiallyExpanded
    val defaultOpenAll = showDiffPreview && (detailed || initiallyExpanded)
    var cardExpanded by remember(block.id, defaultCardExpanded) {
        mutableStateOf(defaultCardExpanded)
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
    val allKeys = remember(block.entries) { block.entries.mapIndexed { idx, e -> "${idx}_${e.path}" }.toSet() }
    val allExpanded = allKeys.isNotEmpty() && expandedPaths.containsAll(allKeys)
    val rowDividerIndent = AgclioDesign.spacing.md + 7.dp + AgclioDesign.spacing.sm
    val cardChevronRotation = AppMotion.disclosureRotation(cardExpanded)

    // Merged: Codex-style compact 1-line collapsible bar + UI V1 Diff icon, no zebra stripes, DsInsetDivider.
    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { cardExpanded = !cardExpanded }
                .padding(horizontal = AgclioDesign.spacing.md, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            Icon(
                imageVector = DsRoundedIcons.Diff,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon)
            )
            Text(
                text = "代码改动 · ${block.entries.size} 个文件",
                style = AgclioDesign.typography.sectionTitle,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (totalAdded > 0) {
                Text(
                    text = "+$totalAdded",
                    style = AgclioDesign.typography.monoBadge,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColors.success,
                    maxLines = 1
                )
            }
            if (totalRemoved > 0) {
                Text(
                    text = "-$totalRemoved",
                    style = AgclioDesign.typography.monoBadge,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColors.error,
                    maxLines = 1
                )
            }
            Spacer(Modifier.weight(1f))
            if (cardExpanded && showDiffPreview && block.entries.any { it.diffPreview.isNotBlank() }) {
                Text(
                    text = if (allExpanded) "全部收起" else "全部展开",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = scheme.primary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                        .clickable {
                            expandedPaths = if (allExpanded) emptySet() else allKeys
                        }
                        .padding(horizontal = AgclioDesign.spacing.xs, vertical = AgclioDesign.spacing.xxs)
                )
            }
            Icon(
                imageVector = DsRoundedIcons.Right,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier
                    .size(AgclioDesign.iconSizes.sm)
                    .graphicsLayer { rotationZ = cardChevronRotation.value }
            )
        }
        DsExpandableContent(expanded = cardExpanded && block.entries.isNotEmpty()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                DsHairlineDivider()
                block.entries.forEachIndexed { idx, entry ->
                    if (idx > 0) {
                        DsInsetDivider(startIndent = rowDividerIndent)
                    }
                    val rowKey = "${idx}_${entry.path}"
                    val rowExpanded = showDiffPreview && rowKey in expandedPaths
                    val fileName = entry.path.substringAfterLast('/').ifBlank { entry.path }
                    val parentPath = entry.path.substringBeforeLast('/', "").takeIf { it.isNotBlank() }
                    val dotColor = when {
                        entry.changeType.equals("add", ignoreCase = true) -> contentColors.success
                        entry.changeType.equals("delete", ignoreCase = true) -> contentColors.error
                        else -> contentColors.editing
                    }
                    val chevronRotation = AppMotion.disclosureRotation(rowExpanded)
                    val compactLabel = buildAnnotatedString {
                        withStyle(SpanStyle(color = scheme.onSurface, fontWeight = FontWeight.Medium)) {
                            append(fileName)
                        }
                        if (parentPath != null) {
                            withStyle(SpanStyle(color = scheme.onSurfaceVariant.copy(alpha = 0.72f))) {
                                append("  ")
                                append(parentPath)
                            }
                        }
                    }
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
                                .padding(horizontal = AgclioDesign.spacing.md, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(dotColor)
                            )
                            Text(
                                text = compactLabel,
                                style = AgclioDesign.typography.rowSubtitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            entry.addedLines?.takeIf { it > 0 }?.let {
                                Text(
                                    text = "+$it",
                                    style = AgclioDesign.typography.monoBadge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = contentColors.success
                                )
                            }
                            entry.removedLines?.takeIf { it > 0 }?.let {
                                Text(
                                    text = "-$it",
                                    style = AgclioDesign.typography.monoBadge,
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
            }
        }
    }
}

private val DIFF_HUNK = Regex("""^@@ -\d+(?:,(\d+))? \+(\d+)(?:,(\d+))? @@.*$""")

/** Only context and added lines exist in the new file. Removed lines remain in the diff. */
internal fun diffNewLineNumbers(lines: List<String>): List<Int?> {
    var next = 0
    var oldRemaining = 0
    var newRemaining = 0
    return lines.map { line ->
        val hunk = DIFF_HUNK.matchEntire(line)
        if (hunk != null) {
            oldRemaining = hunk.groupValues[1].toIntOrNull() ?: 1
            next = hunk.groupValues[2].toIntOrNull() ?: 0
            newRemaining = hunk.groupValues[3].toIntOrNull() ?: 1
            null
        } else when {
            line.startsWith(" ") && oldRemaining > 0 && newRemaining > 0 -> {
                oldRemaining--
                newRemaining--
                (next++).takeIf { it > 0 }
            }
            line.startsWith("+") && newRemaining > 0 -> {
                newRemaining--
                (next++).takeIf { it > 0 }
            }
            line.startsWith("-") && oldRemaining > 0 -> {
                oldRemaining--
                null
            }
            line.startsWith("\\") -> null
            else -> {
                oldRemaining = 0
                newRemaining = 0
                null
            }
        }
    }
}

@Composable
private fun FileDiffEntrySection(entry: FileDiffEntry, eventId: String, links: FileLinkHandler) {
    val canOpenDiff = entry.diffPreview.isNotBlank() && links.onOpenAgentDiff != null
    val canOpenFile = entry.path.isNotBlank() && !entry.changeType.equals("delete", ignoreCase = true)
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            Text(
                text = entry.path,
                style = AgclioDesign.typography.monoBadge,
                color = if (canOpenDiff || canOpenFile) chatContentColors().linkMuted else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .then(
                        if (canOpenDiff) Modifier.clickable { links.onOpenAgentDiff?.invoke(eventId, entry) }
                        else if (canOpenFile) Modifier.clickable { links.onOpenFile(entry.path) }
                        else Modifier
                    )
            )
            if (entry.diffPreview.isNotBlank()) {
                MessageContentActionBar(
                    text = entry.diffPreview,
                    quoteText = "${entry.path}\n${entry.diffPreview}",
                    fillWidth = false
                )
            }
        }
        if (entry.path.isNotBlank()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (entry.diffPreview.isNotBlank() && links.onOpenAgentDiff != null) {
                    DsButton(
                        text = stringResource(R.string.agclio_execution_open_diff),
                        onClick = { links.onOpenAgentDiff?.invoke(eventId, entry) },
                        kind = DsButtonKind.SECONDARY,
                        size = DsButtonSize.COMPACT
                    )
                }
                if (!entry.changeType.equals("delete", ignoreCase = true)) {
                    DsButton(
                        text = stringResource(R.string.agclio_execution_open_file),
                        onClick = { links.onOpenFile(entry.path) },
                        kind = DsButtonKind.TEXT,
                        size = DsButtonSize.COMPACT
                    )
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
                        .horizontalScroll(rememberScrollState())
                        .padding(AgclioDesign.spacing.sm)
                ) {
                    val diffLines = remember(entry.diffPreview) { entry.diffPreview.lines().take(60) }
                    val lineNumbers = remember(diffLines) { diffNewLineNumbers(diffLines) }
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
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (sourceLine != null) {
                                Text(
                                    text = sourceLine.toString(),
                                    style = AgclioDesign.typography.monoBadge,
                                    color = AppColors.editorInfoText,
                                    modifier = Modifier
                                        .widthIn(min = 36.dp)
                                        .clickable { links.onOpenFile("${entry.path}:$sourceLine") }
                                        .padding(end = AgclioDesign.spacing.xs)
                                )
                            } else {
                                Spacer(Modifier.width(36.dp))
                            }
                            Text(
                                text = line.ifEmpty { " " },
                                style = AgclioDesign.typography.monoBadge.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Normal
                                ),
                                color = fg,
                                modifier = Modifier
                                    .background(bg)
                                    .padding(horizontal = AgclioDesign.spacing.xs)
                            )
                        }
                    }
                }
            }
        }
    }
}
