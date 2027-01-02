package com.agclio.ui.components

import com.agclio.theme.AgclioDesign
import com.agclio.core.resources.R
import com.agclio.ui.designsystem.DsFullScreenDialog
import com.agclio.ui.designsystem.rememberDsFocusOverlayState
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.LocalPageHeaderHeight
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A whole reply in one selection area, so text can be selected across paragraphs, lists and code in one drag.
 * The chat feed draws a reply as many list items (one per block) and only lets each block be selected on its own;
 * this sheet is built only when opened, so the feed keeps its speed. "Formatted" looks like the chat (media,
 * diagrams and tool cards are left out so nothing interferes with selecting); "Markdown" is the exact text.
 */
@Composable
fun SelectTextSheet(content: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var markdown by rememberSaveable { mutableStateOf(false) }
    val cachedBlocks = remember(content) { MarkdownBlockCache.get(content, "default") }
    val blocks by produceState(initialValue = cachedBlocks ?: emptyList(), content) {
        if (cachedBlocks != null) {
            value = cachedBlocks
        } else {
            val parsed = withContext(Dispatchers.Default) { parseMarkdownBlocks(content) }
            if (content.isNotEmpty()) {
                MarkdownBlockCache.put(content, "default", parsed)
            }
            value = parsed
        }
    }
    val formattedScroll = rememberScrollState()
    val sourceScroll = rememberScrollState()

    val focusMotion = rememberDsFocusOverlayState(content.hashCode())
    val latestDismiss by rememberUpdatedState(onDismiss)
    val dismissWithMotion = { focusMotion.dismiss { latestDismiss() } }

    DsFullScreenDialog(
        onDismissRequest = { latestDismiss() },
        systemBarSurfaceColor = MaterialTheme.colorScheme.background,
        focusOverlayMotion = focusMotion,
    ) {
        DsPageFrame(
            focusOverlayMotion = focusMotion,
            containerColor = MaterialTheme.colorScheme.background,
            overlayHeader = true,
            header = {
                TextReaderHeader(
                    title = stringResource(R.string.message_bubble_select_text),
                    source = markdown,
                    onSourceChange = { markdown = it },
                    renderedLabel = stringResource(R.string.agclio_reader_formatted),
                    copyLabel = stringResource(R.string.full_prompt_dialog_copy_all),
                    onBack = dismissWithMotion,
                    onCopy = {
                        if (markdown) {
                            copyPlainTextToClipboard(context = context, label = "Markdown", text = content)
                        } else {
                            copyReadingMarkdownToClipboard(context, content, label = "已复制回复")
                        }
                        AppToastHelper.showToast(context.getString(R.string.message_bubble_copied_response), ChatToastType.SUCCESS)
                    }
                )
            }
        ) {
            val headerHeight = LocalPageHeaderHeight.current
            SelectionContainer(Modifier.fillMaxSize()) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(if (markdown) sourceScroll else formattedScroll)
                        .padding(
                            start = AgclioDesign.spacing.lg,
                            end = AgclioDesign.spacing.lg,
                            top = headerHeight + AgclioDesign.spacing.md,
                            bottom = AgclioDesign.spacing.md
                        ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
                ) {
                    if (markdown) {
                        Text(content, fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.sp)
                    } else {
                        blocks.forEach { block -> SelectableBlock(block) }
                    }
                }
            }
        }
    }
}

/** Text blocks render as in the chat; anything else becomes a short placeholder line. */
@Composable
private fun SelectableBlock(block: MarkdownBlock) {
    val placeholder = when (block) {
        is MarkdownBlock.Image -> "[Image${block.alt.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()}]"
        is MarkdownBlock.Video -> "[Video${block.alt.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()}]"
        is MarkdownBlock.Audio -> "[Audio${block.alt.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()}]"
        is MarkdownBlock.YouTubeVideo -> "[YouTube: ${block.originalUrl}]"
        is MarkdownBlock.Mermaid -> "[Diagram]"
        is MarkdownBlock.InteractiveUi -> "[${block.title}]"
        is MarkdownBlock.AgentTool, is MarkdownBlock.AgentThought, is MarkdownBlock.AgentError, is MarkdownBlock.MemoryChip -> return
        is MarkdownBlock.Math -> {
            Text(block.latex, fontFamily = FontFamily.Monospace, fontSize = 13.sp, modifier = Modifier.padding(vertical = 4.dp))
            return
        }
        else -> null
    }
    if (placeholder != null) {
        Text(
            placeholder,
            fontSize = 12.5.sp,
            fontStyle = FontStyle.Italic,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
            modifier = Modifier.padding(vertical = 4.dp)
        )
    } else {
        MarkdownBlockView(block = block)
    }
}
