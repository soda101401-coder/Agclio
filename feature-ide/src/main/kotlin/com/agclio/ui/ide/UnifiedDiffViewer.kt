package com.agclio.ui.ide

import com.agclio.ui.designsystem.DsOverscrollActionContainer
import com.agclio.ui.designsystem.DsOverscrollActionEdge
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsActivityIndicator
import com.agclio.ui.designsystem.DsCircleIconButton
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsRollingText
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip

import com.agclio.theme.AppColors
import com.agclio.ui.components.CodeSyntax
import com.agclio.ui.components.SyntaxPalette
import com.agclio.ui.components.SyntaxRole
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import com.agclio.core.resources.R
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
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_SYNTAX_HIGHLIGHT_LINES = 3000

private data class ParsedDiffData(
    val lines: List<ParsedDiffLine>,
    val additions: Int,
    val deletions: Int,
    val hasLineNumbers: Boolean,
    val highlighted: List<AnnotatedString?> = emptyList()
)

private fun highlightDiffLines(
    lines: List<ParsedDiffLine>,
    language: String?,
    palette: SyntaxPalette
): List<AnnotatedString?> {
    if (language == null || lines.size > MAX_SYNTAX_HIGHLIGHT_LINES) return emptyList()
    if (lines.any { it.text.indexOf('\u0000') >= 0 || it.text.startsWith("Binary files ") }) return emptyList()
    var state = 0
    return lines.map { line ->
        when (line.type) {
            DiffLineType.Context, DiffLineType.Addition, DiffLineType.Deletion -> {
                val res = CodeSyntax.tokenizeLine(line.text, state, language)
                if (line.type != DiffLineType.Deletion) state = res.state
                if (res.tokens.isEmpty()) null else {
                    val builder = AnnotatedString.Builder(line.text)
                    res.tokens.forEachIndexed { idx, tok ->
                        val end = res.tokens.getOrNull(idx + 1)?.column ?: line.text.length
                        if (end > tok.column && tok.role != SyntaxRole.TEXT) {
                            builder.addStyle(SpanStyle(color = palette.color(tok.role)), tok.column, end)
                        }
                    }
                    builder.toAnnotatedString()
                }
            }
            DiffLineType.HunkHeader -> {
                state = 0
                null
            }
            DiffLineType.Meta -> null
        }
    }
}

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

    val syntaxPalette = SyntaxPalette.current()
    val syntaxLanguage = remember(filePath) { CodeSyntax.fileLanguage(filePath) }
    val parsedDiff by produceState<ParsedDiffData?>(initialValue = null, key1 = rawDiff, key2 = syntaxLanguage, key3 = syntaxPalette) {
        value = withContext(Dispatchers.Default) {
            val lines = parseUnifiedDiff(rawDiff)
            var additions = 0
            var deletions = 0
            var hasLineNumbers = false
            for (line in lines) {
                when (line.type) {
                    DiffLineType.Addition -> additions++
                    DiffLineType.Deletion -> deletions++
                    else -> {}
                }
                if (!hasLineNumbers && (line.oldLineNum != null || line.newLineNum != null)) {
                    hasLineNumbers = true
                }
            }
            val highlighted = highlightDiffLines(lines, syntaxLanguage, syntaxPalette)
            ParsedDiffData(lines, additions, deletions, hasLineNumbers, highlighted)
        }
    }

    val parsedLines = parsedDiff?.lines.orEmpty()
    val isParsing = parsedDiff == null
    val hasLineNumbers = parsedDiff?.hasLineNumbers == true

    // Keyed cleanly on (filePath, rawDiff) inside rememberDiffReviewControls so stale indices are never selected.
    val review = reviewScope?.let { rememberDiffReviewControls(it, filePath, rawDiff, parsedLines) }

    val additionsCount = parsedDiff?.additions ?: 0
    val deletionsCount = parsedDiff?.deletions ?: 0

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(com.agclio.theme.AppColors.current.editorBg)
    ) {
        // --- 1. Diff Header Toolbar (Clean capsule bar + single-line path & stats strip) ---
        val pillBorder = BorderStroke(
            AgclioDesign.borders.hairline,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
        )
            val statusBg = when {
            commitHash != null -> AppColors.current.editorInfoText.copy(alpha = 0.20f)
            isStaged -> com.agclio.theme.AppColors.current.success.copy(alpha = 0.20f)
            else -> com.agclio.theme.AppColors.current.warning.copy(alpha = 0.20f)
        }
        val statusFg = when {
            commitHash != null -> AppColors.current.editorInfoText
            isStaged -> com.agclio.theme.AppColors.current.success
            else -> com.agclio.theme.AppColors.current.warning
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
                .background(com.agclio.theme.AppColors.current.editorPanel)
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
                    contentColor = com.agclio.theme.AppColors.current.editorText,
                    border = pillBorder,
                    separatedSurface = true,
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(AgclioDesign.sizes.topBarCircleButton)
                        .padding(horizontal = AgclioDesign.spacing.xs),
                    contentAlignment = Alignment.CenterStart
                ) {
                    Text(
                        text = fileName,
                        style = AgclioDesign.typography.pageTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = com.agclio.theme.AppColors.current.editorText,
                    )
                }
                DsCircleIconButton(
                    icon = DsRoundedIcons.Edit,
                    contentDescription = stringResource(R.string.unified_diff_viewer_open_current_file_editable),
                    onClick = onOpenCurrentFile,
                    size = AgclioDesign.sizes.topBarCircleButton,
                    containerColor = dsGroupedCardColor(),
                    contentColor = com.agclio.theme.AppColors.current.success,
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
                    color = com.agclio.theme.AppColors.current.editorMuted,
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
                        color = com.agclio.theme.AppColors.current.success
                    )
                    DsRollingText(
                        text = "-$deletionsCount",
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.5.sp),
                        fontWeight = FontWeight.Bold,
                        color = com.agclio.theme.AppColors.current.danger
                    )
                }
            }
            if (!isParsing && hasLineNumbers) review?.toolbar?.invoke()
            DsHairlineDivider()
        }


        // --- 2. Unified Diff Content ---
        if (isParsing) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                DsActivityIndicator(
                    modifier = Modifier.size(22.dp),
                    strokeWidth = 2.dp,
                    color = AppColors.current.editorMuted
                )
            }
        } else if (parsedLines.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.unified_diff_viewer_no_changes_detected_or_binary_file),
                    color = AppColors.current.editorMuted,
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
                            itemsIndexed(
                                items = parsedLines,
                                key = { index, line ->
                                    "${line.type::class.simpleName}:$index:${line.oldLineNum ?: -1}:${line.newLineNum ?: -1}"
                                },
                                contentType = { _, line -> line.type }
                            ) { index, line ->
                                DiffLineRow(
                                    line, minRowWidth,
                                    highlightedText = parsedDiff?.highlighted?.getOrNull(index),
                                    onSelect = review?.takeIf { !isParsing && it.selecting && (line.oldLineNum != null || line.newLineNum != null) }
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
private fun DiffLineRow(line: ParsedDiffLine, minWidth: Dp, highlightedText: AnnotatedString? = null, onSelect: (() -> Unit)?, selected: Boolean) {
    val (bgColor, textColor, gutterSign) = when (line.type) {
        DiffLineType.Addition -> Triple(com.agclio.theme.AppColors.current.editorAddedBg, com.agclio.theme.AppColors.current.editorAddedText, "+")
        DiffLineType.Deletion -> Triple(com.agclio.theme.AppColors.current.editorRemovedBg, com.agclio.theme.AppColors.current.editorRemovedText, "-")
        DiffLineType.HunkHeader -> Triple(com.agclio.theme.AppColors.current.editorInfoBg, com.agclio.theme.AppColors.current.editorInfoText, "@")
        DiffLineType.Meta -> Triple(com.agclio.theme.AppColors.current.editorPanel, com.agclio.theme.AppColors.current.editorMuted, " ")
        DiffLineType.Context -> Triple(Color.Transparent, com.agclio.theme.AppColors.current.editorText, " ")
    }

    Row(
        modifier = Modifier
            .widthIn(min = minWidth)
            .background(if (selected) com.agclio.ui.designsystem.dsSoftSelectedFill() else bgColor)
            .then(
                if (onSelect == null) Modifier
                else Modifier.clickable(onClick = onSelect).semantics { this.selected = selected }
            )
            .padding(vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Line numbers column
        Row(
            modifier = Modifier
                .width(68.dp)
                .background(com.agclio.theme.AppColors.current.editorBg)
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = line.oldLineNum?.toString() ?: "",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = com.agclio.theme.AppColors.current.editorMuted
            )
            Text(
                text = line.newLineNum?.toString() ?: "",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = com.agclio.theme.AppColors.current.editorMuted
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

        // Code line text (syntax highlighted when available)
        if (highlightedText != null) {
            Text(
                text = highlightedText,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                color = textColor,
                softWrap = false,
                modifier = Modifier.padding(start = 4.dp, end = 16.dp)
            )
        } else {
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
}
