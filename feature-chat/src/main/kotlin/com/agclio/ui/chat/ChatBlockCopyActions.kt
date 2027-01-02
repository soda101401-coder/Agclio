package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.domain.model.ChatMessage
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.components.LocalFileLinkHandler
import com.agclio.ui.components.MarkdownBlock
import com.agclio.ui.components.SelectTextSheet
import com.agclio.ui.components.copyPlainTextToClipboard
import com.agclio.ui.components.copyReadingMarkdownToClipboard
import com.agclio.ui.components.responseTextForActions
import com.agclio.ui.components.stripInlineMarkdownForReading
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

/** Long-press applies to prose only. Tool, code and media cards own their gestures. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatBlockCopyActions(
    item: ChatFeedItem.AssistantBlock,
    messagesProvider: () -> List<ChatMessage>,
    onQuote: ((String) -> Unit)?,
    onSwipeQuote: (String) -> Unit,
    resolveForkFromHere: ((String) -> (() -> Unit)?)? = null,
    content: @Composable () -> Unit
) {
    val parentLinks = LocalFileLinkHandler.current
    val messageLinks = remember(parentLinks, item.messageId) {
        parentLinks.forMessage?.invoke(item.messageId)
    }
    val scopedContent: @Composable () -> Unit = {
        if (messageLinks == null) content()
        else CompositionLocalProvider(LocalFileLinkHandler provides messageLinks) { content() }
    }
    val markdown = when (val block = item.block) {
        is MarkdownBlock.Paragraph -> block.text
        is MarkdownBlock.Header -> block.text
        is MarkdownBlock.Bullet -> block.text
        is MarkdownBlock.Numbered -> block.text
        is MarkdownBlock.Task -> block.text
        is MarkdownBlock.Blockquote -> block.text
        is MarkdownBlock.Alert -> block.text
        else -> null
    }
    if (markdown.isNullOrBlank()) {
        if (item.block is MarkdownBlock.Table) SelectionContainer { scopedContent() } else scopedContent()
        return
    }
    val context = LocalContext.current
    var showMenu by remember(item.key) { mutableStateOf(false) }
    var showSelection by remember(item.key) { mutableStateOf(false) }
    var selectAfterMenuClose by remember(item.key) { mutableStateOf(false) }
    val interactive: @Composable () -> Unit = {
        Box(
            Modifier.fillMaxWidth().combinedClickable(
                interactionSource = remember(item.key) { MutableInteractionSource() },
                indication = null,
                onClick = {},
                onLongClick = { if (!selectAfterMenuClose && !showSelection) showMenu = true }
            )
        ) {
            scopedContent()
            if (showMenu || selectAfterMenuClose) {
            DsAnchoredPopup(
                expanded = showMenu,
                onDismissRequest = { showMenu = false },
                fitContent = true,
                onClosed = {
                    if (selectAfterMenuClose) {
                        selectAfterMenuClose = false
                        showSelection = true
                    }
                },
            ) {
                BlockAction(stringResource(R.string.copy_text), DsRoundedIcons.Copy) {
                    showMenu = false
                    copyReadingMarkdownToClipboard(context, markdown, label = "段落")
                    AppToastHelper.showToast(context.getString(R.string.code_block_copied), ChatToastType.SUCCESS)
                }
                BlockAction(stringResource(R.string.message_bubble_select_text), DsRoundedIcons.SelectAll) {
                    selectAfterMenuClose = true
                    showMenu = false
                }
                if (onQuote != null) {
                    BlockAction(stringResource(R.string.agclio_gesture_quote), DsRoundedIcons.Reply) {
                        showMenu = false
                        onQuote(stripInlineMarkdownForReading(markdown))
                    }
                }
                val onForkFromHere = remember(resolveForkFromHere, item.messageId) {
                    resolveForkFromHere?.invoke(item.messageId)
                }
                if (onForkFromHere != null) {
                    BlockAction(stringResource(R.string.agy_reply_fork_from_here), DsRoundedIcons.Branch) {
                        showMenu = false
                        onForkFromHere()
                    }
                }
                BlockAction("Markdown", DsRoundedIcons.Code) {
                    showMenu = false
                    copyPlainTextToClipboard(
                        context = context,
                        label = "Markdown",
                        text = markdown,
                        toastMessage = context.getString(R.string.code_block_copied),
                    )
                }
            }
            }
        }
    }
    if (onQuote != null) {
        val lazyQuote = remember(onQuote) { { raw: String -> onQuote(stripInlineMarkdownForReading(raw)) } }
        val lazySwipeQuote = remember(onSwipeQuote) { { raw: String -> onSwipeQuote(stripInlineMarkdownForReading(raw)) } }
        SwipeQuoteContent(markdown, lazyQuote, lazySwipeQuote, interactive)
    } else interactive()
    if (showSelection) {
        val fullReply = remember(item.messageId, markdown) {
            messagesProvider().firstOrNull { it.id == item.messageId }?.let { responseTextForActions(it) }
                ?.takeIf { it.isNotBlank() } ?: markdown
        }
        SelectTextSheet(content = fullReply) { showSelection = false }
    }
}

@Composable
private fun BlockAction(label: String, icon: ImageVector, action: () -> Unit) {
    DsActionItem(
        text = { Text(label) },
        leadingIcon = { Icon(icon, contentDescription = null) },
        onClick = action
    )
}
