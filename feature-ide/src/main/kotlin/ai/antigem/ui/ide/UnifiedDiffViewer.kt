package ai.antigem.ui.ide

import ai.antigem.ui.designsystem.DsOverscrollActionContainer
import ai.antigem.ui.designsystem.DsOverscrollActionEdge
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsTopBarCapsuleSurface
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsMaterialCardColor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File

sealed class DiffLineType {
    object HunkHeader : DiffLineType()
    object Addition : DiffLineType()
    object Deletion : DiffLineType()
    object Context : DiffLineType()
    object Meta : DiffLineType()
}

data class ParsedDiffLine(
    val type: DiffLineType,
    val text: String,
    val oldLineNum: Int? = null,
    val newLineNum: Int? = null
)

@Composable
internal fun UnifiedDiffViewer(
    filePath: String,
    rawDiff: String,
    isStaged: Boolean,
    commitHash: String? = null,
    onOpenCurrentFile: () -> Unit,
    onOpenHistoricalFile: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    isAgentDiff: Boolean = false,
    onNextFile: (() -> Unit)? = null,
    nextFileLabel: String? = null,
    reviewScope: DiffReviewTarget? = null
) {
    val fileName = remember(filePath) { File(filePath).name }

    val parsedLines = remember(rawDiff) {
        parseUnifiedDiff(rawDiff)
    }

    val review = reviewScope?.let { rememberDiffReviewControls(it, filePath, rawDiff, parsedLines) }

    val additionsCount = remember(parsedLines) {
        parsedLines.count { it.type == DiffLineType.Addition }
    }
    val deletionsCount = remember(parsedLines) {
        parsedLines.count { it.type == DiffLineType.Deletion }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(ai.antigem.theme.AppColors.editorBg)
    ) {
        // --- 1. Diff Header Toolbar (Clean capsule bar + single-line path & stats strip) ---
        val pillBorder = BorderStroke(
            AgclioDesign.borders.hairline,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
        )
        val pillFill = dsMaterialCardColor(dsGroupedCardColor())
        val statusBg = when {
            commitHash != null -> AppColors.editorInfoText.copy(alpha = 0.20f)
            isStaged -> ai.antigem.theme.AppColors.success.copy(alpha = 0.20f)
            else -> ai.antigem.theme.AppColors.warning.copy(alpha = 0.20f)
        }
        val statusFg = when {
            commitHash != null -> AppColors.editorInfoText
            isStaged -> ai.antigem.theme.AppColors.success
            else -> ai.antigem.theme.AppColors.warning
        }
        val statusLabel = when {
            isAgentDiff -> "Agent"
            commitHash != null -> stringResource(R.string.unified_diff_viewer_commit, commitHash.take(7))
            isStaged -> stringResource(R.string.unified_diff_viewer_staged)
            else -> stringResource(R.string.unified_diff_viewer_working_tree)
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(ai.antigem.theme.AppColors.editorPanel)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                DsCircleIconButton(
                    icon = DsRoundedIcons.Close,
                    contentDescription = stringResource(R.string.unified_diff_viewer_close_diff),
                    onClick = onClose,
                    size = AgclioDesign.sizes.topBarCircleButton,
                    containerColor = dsGroupedCardColor(),
                    contentColor = ai.antigem.theme.AppColors.editorText,
                    border = pillBorder,
                    separatedSurface = true,
                )
                DsTopBarCapsuleSurface(
                    color = pillFill,
                    border = pillBorder,
                    backdropBase = dsGroupedCardColor(),
                    modifier = Modifier
                        .weight(1f)
                        .height(AgclioDesign.sizes.topBarCircleButton)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = AgclioDesign.spacing.md),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Text(
                            text = fileName,
                            style = AgclioDesign.typography.pageTitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = ai.antigem.theme.AppColors.editorText,
                        )
                    }
                }
                DsCircleIconButton(
                    icon = DsRoundedIcons.Edit,
                    contentDescription = stringResource(R.string.unified_diff_viewer_open_current_file_editable),
                    onClick = onOpenCurrentFile,
                    size = AgclioDesign.sizes.topBarCircleButton,
                    containerColor = dsGroupedCardColor(),
                    contentColor = ai.antigem.theme.AppColors.success,
                    border = pillBorder,
                    separatedSurface = true,
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = filePath,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                    color = ai.antigem.theme.AppColors.editorMuted,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(statusBg)
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = statusLabel,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        color = statusFg,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    DsRollingText(
                        text = "+$additionsCount",
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.5.sp),
                        fontWeight = FontWeight.Bold,
                        color = ai.antigem.theme.AppColors.success
                    )
                    DsRollingText(
                        text = "-$deletionsCount",
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.5.sp),
                        fontWeight = FontWeight.Bold,
                        color = ai.antigem.theme.AppColors.danger
                    )
                }
            }
            if (parsedLines.any { it.oldLineNum != null || it.newLineNum != null }) review?.toolbar?.invoke()
            DsHairlineDivider()
        }


        // --- 2. Unified Diff Content ---
        if (parsedLines.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.unified_diff_viewer_no_changes_detected_or_binary_file),
                    color = AppColors.editorMuted,
                    fontSize = 14.sp
                )
            }
        } else {
            val horizontalScrollState = rememberScrollState()
            val listState = rememberLazyListState()
            LaunchedEffect(filePath, commitHash, isStaged) {
                listState.scrollToItem(0)
            }

            DsOverscrollActionContainer(
                edge = DsOverscrollActionEdge.Bottom,
                enabled = onNextFile != null,
                idleLabel = if (nextFileLabel != null) stringResource(R.string.unified_diff_viewer_pull_named, nextFileLabel)
                else stringResource(R.string.unified_diff_viewer_pull_next),
                armedLabel = if (nextFileLabel != null) stringResource(R.string.unified_diff_viewer_release_named, nextFileLabel)
                else stringResource(R.string.unified_diff_viewer_release_next),
                icon = DsRoundedIcons.ArrowDown,
                onTrigger = { onNextFile?.invoke() },
                modifier = Modifier.fillMaxSize()
            ) {
                BoxWithConstraints(
                    modifier = Modifier.fillMaxSize()
                ) {
                    val minRowWidth = maxWidth
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .horizontalScroll(horizontalScrollState)
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxHeight()
                                .widthIn(min = minRowWidth),
                            contentPadding = PaddingValues(bottom = 24.dp)
                        ) {
                            itemsIndexed(parsedLines) { index, line ->
                                DiffLineRow(
                                    line, minRowWidth,
                                    onSelect = review?.takeIf { it.selecting && (line.oldLineNum != null || line.newLineNum != null) }
                                        ?.let { { it.select(index) } },
                                    selected = review?.selected?.invoke(index) == true
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiffLineRow(line: ParsedDiffLine, minWidth: Dp, onSelect: (() -> Unit)?, selected: Boolean) {
    val (bgColor, textColor, gutterSign) = when (line.type) {
        DiffLineType.Addition -> Triple(ai.antigem.theme.AppColors.editorAddedBg, ai.antigem.theme.AppColors.editorAddedText, "+")
        DiffLineType.Deletion -> Triple(ai.antigem.theme.AppColors.editorRemovedBg, ai.antigem.theme.AppColors.editorRemovedText, "-")
        DiffLineType.HunkHeader -> Triple(ai.antigem.theme.AppColors.editorInfoBg, ai.antigem.theme.AppColors.editorInfoText, "@")
        DiffLineType.Meta -> Triple(ai.antigem.theme.AppColors.editorPanel, ai.antigem.theme.AppColors.editorMuted, " ")
        DiffLineType.Context -> Triple(Color.Transparent, ai.antigem.theme.AppColors.editorText, " ")
    }

    Row(
        modifier = Modifier
            .widthIn(min = minWidth)
            .background(if (selected) ai.antigem.ui.designsystem.dsSoftSelectedFill() else bgColor)
            .then(if (onSelect == null) Modifier else Modifier.clickable(onClick = onSelect))
            .padding(vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Line numbers column
        Row(
            modifier = Modifier
                .width(68.dp)
                .background(ai.antigem.theme.AppColors.editorBg)
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = line.oldLineNum?.toString() ?: "",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = ai.antigem.theme.AppColors.editorMuted
            )
            Text(
                text = line.newLineNum?.toString() ?: "",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = ai.antigem.theme.AppColors.editorMuted
            )
        }

        // Gutter indicator (+ / - / @)
        Text(
            text = gutterSign,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            color = textColor,
            modifier = Modifier
                .width(16.dp)
                .padding(start = 4.dp)
        )

        // Code line text
        Text(
            text = line.text,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            color = textColor,
            softWrap = false,
            modifier = Modifier.padding(start = 4.dp, end = 16.dp)
        )
    }
}

internal fun parseUnifiedDiff(diffText: String): List<ParsedDiffLine> {
    if (diffText.isBlank()) return emptyList()

    val result = mutableListOf<ParsedDiffLine>()
    val lines = diffText.split("\n")

    var insideHunk = false
    var oldLineTracker = 0
    var newLineTracker = 0

    val hunkRegex = Regex("""^@@\s+-(\d+)(?:,\d+)?\s+\+(\d+)(?:,\d+)?\s+@@(.*)""")

    for (raw in lines.dropLastWhile { it.isEmpty() }) {
        // Ignore git special escape markers like "\ No newline at end of file"
        if (raw.startsWith("\\")) {
            continue
        }

        if (raw.startsWith("diff --git ")) insideHunk = false

        val hunkMatch = hunkRegex.find(raw)
        if (hunkMatch != null) {
            insideHunk = true
            oldLineTracker = hunkMatch.groupValues[1].toIntOrNull() ?: 1
            newLineTracker = hunkMatch.groupValues[2].toIntOrNull() ?: 1
            result.add(ParsedDiffLine(type = DiffLineType.HunkHeader, text = raw))
            continue
        }

        if (!insideHunk || raw.firstOrNull() !in listOf(' ', '+', '-')) {
            result.add(ParsedDiffLine(type = DiffLineType.Meta, text = raw))
            continue
        }
        if (raw.startsWith("+")) {
            val content = raw.removePrefix("+")
            result.add(
                ParsedDiffLine(
                    type = DiffLineType.Addition,
                    text = content,
                    oldLineNum = null,
                    newLineNum = newLineTracker
                )
            )
            newLineTracker++
        } else if (raw.startsWith("-")) {
            val content = raw.removePrefix("-")
            result.add(
                ParsedDiffLine(
                    type = DiffLineType.Deletion,
                    text = content,
                    oldLineNum = oldLineTracker,
                    newLineNum = null
                )
            )
            oldLineTracker++
        } else {
            val content = if (raw.startsWith(" ")) raw.removePrefix(" ") else raw
            result.add(
                ParsedDiffLine(
                    type = DiffLineType.Context,
                    text = content,
                    oldLineNum = if (oldLineTracker > 0) oldLineTracker else null,
                    newLineNum = if (newLineTracker > 0) newLineTracker else null
                )
            )
            if (oldLineTracker > 0) oldLineTracker++
            if (newLineTracker > 0) newLineTracker++
        }
    }

    return result
}
