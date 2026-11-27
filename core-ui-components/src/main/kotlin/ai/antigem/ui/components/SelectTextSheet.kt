package ai.antigem.ui.components

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsTopBar
import androidx.compose.ui.res.stringResource
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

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
    val blocks = remember(content) { parseMarkdownBlocks(content) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        DsPageFrame(
            containerColor = MaterialTheme.colorScheme.background,
            header = {
                Column {
                    DsTopBar(
                        title = stringResource(R.string.message_bubble_select_text),
                        navigationIcon = DsIconKind.Back.vector,
                        navigationDescription = stringResource(R.string.accounts_ui_close),
                        onNavigateBack = onDismiss,
                        actions = {
                            DsIconButton(
                                icon = DsIconKind.Copy.vector,
                                label = stringResource(R.string.full_prompt_dialog_copy_all),
                                onClick = {
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    clipboard.setPrimaryClip(ClipData.newPlainText("Copied Response", content))
                                    AppToastHelper.showToast("回复已复制", ChatToastType.SUCCESS)
                                }
                            )
                        }
                    )
                    Row(
                        Modifier.padding(horizontal = AntiGemDesign.spacing.lg, vertical = AntiGemDesign.spacing.sm),
                        horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
                    ) {
                        DsPresetChip(label = "Formatted", selected = !markdown, onClick = { markdown = false })
                        DsPresetChip(label = "Markdown", selected = markdown, onClick = { markdown = true })
                    }
                    DsHairlineDivider()
                }
            }
        ) {
            SelectionContainer(Modifier.fillMaxSize()) {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = AntiGemDesign.spacing.lg, vertical = AntiGemDesign.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xxs)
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
        is MarkdownBlock.YouTubeVideo -> "[YouTube: ${block.originalUrl}]"
        is MarkdownBlock.Mermaid -> "[Diagram]"
        is MarkdownBlock.Stem -> "[Diagram]"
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
