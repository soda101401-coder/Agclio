package ai.antigem.ui.components

import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.designsystem.DsIconKind
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.ui.designsystem.DsCard
import androidx.compose.foundation.layout.PaddingValues

enum class TableAlignment { LEFT, CENTER, RIGHT }

enum class AlertType { NOTE, TIP, IMPORTANT, WARNING, CAUTION }

@androidx.compose.runtime.Immutable
sealed class MarkdownBlock {
    @androidx.compose.runtime.Immutable
    data class Paragraph(val text: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Alert(val type: AlertType, val title: String? = null, val text: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class AgentThought(val thought: String, val durationMs: Long? = null, val isStreaming: Boolean = false) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class AgentTool(val toolCall: ai.antigem.domain.model.ToolCall) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class AgentError(
        val title: String = "错误",
        val userMessage: String = "",
        val shortError: String = "",
        val fullError: String = "",
        val errorCode: Int? = null,
        val errorId: String = "",
        val rawJson: String = "",
        /** A fix the card offers as a button ("opencode_providers": reconnect in Settings → OpenCode → Providers). */
        val action: String? = null
    ) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Header(val level: Int, val text: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Bullet(val indent: Int, val text: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Numbered(val number: String, val text: String, val indent: Int = 0) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Task(val isChecked: Boolean, val text: String, val indent: Int = 0) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Blockquote(val text: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Code(val language: String, val code: String) : MarkdownBlock()
    /** GPT-style copyable prose card (e.g. ```copy Title or ```draft) rendered in body typography with 1-tap copy. */
    @androidx.compose.runtime.Immutable
    data class CopyCard(val title: String? = null, val text: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Math(val latex: String, val isDisplay: Boolean = true) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Mermaid(val code: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class A2Ui(val json: String, val complete: Boolean) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class InteractiveUi(val htmlCode: String, val title: String = "交互式应用", val complete: Boolean = true, val filePath: String? = null) : MarkdownBlock()
    /** An ```agclio-memory block (Agent memory): shown as a chip; [complete] once its closing fence arrived. */
    @androidx.compose.runtime.Immutable
    data class MemoryChip(val body: String, val complete: Boolean) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Image(val alt: String, val url: String) : MarkdownBlock()

    @androidx.compose.runtime.Immutable
    data class Video(val alt: String, val url: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Audio(val alt: String, val url: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class YouTubeVideo(
        val videoId: String,
        val originalUrl: String,
        val title: String? = null,
        val customThumbnailUrl: String? = null
    ) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Details(val summary: String, val body: String, val defaultOpen: Boolean = false) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Table(val headers: List<String>, val rows: List<List<String>>, val alignments: List<TableAlignment>) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    object HorizontalRule : MarkdownBlock()
}

@Composable
fun MarkdownBlockView(
    block: MarkdownBlock,
    modifier: Modifier = Modifier,
    onApproveTool: ((ai.antigem.domain.model.ToolCall) -> Unit)? = null,
    onRejectTool: ((ai.antigem.domain.model.ToolCall) -> Unit)? = null,
    onTerminateTool: ((ai.antigem.domain.model.ToolCall) -> Unit)? = null,
    onSubmitChoices: ((ai.antigem.domain.model.ToolCall, List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>, String) -> Unit)? = null,
    onSkipChoices: ((ai.antigem.domain.model.ToolCall, List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>) -> Unit)? = null
) {
    val chatStyle = LocalChatVisualStyle.current.tokens()
    when (block) {
        is MarkdownBlock.AgentThought -> {
            ThinkingAccordion(
                thoughtText = block.thought,
                durationMs = block.durationMs,
                isStreaming = block.isStreaming,
                modifier = modifier
            )
        }
        is MarkdownBlock.AgentTool -> {
            AgentToolCallCard(
                toolCall = block.toolCall,
                onApprove = onApproveTool,
                onReject = onRejectTool,
                onTerminate = onTerminateTool,
                onSubmitChoices = onSubmitChoices,
                onSkipChoices = onSkipChoices,
                modifier = modifier
            )
        }
        is MarkdownBlock.AgentError -> {
            AgentErrorCard(error = block, modifier = modifier)
        }
        is MarkdownBlock.A2Ui -> {
            A2UiBlockView(json = block.json, complete = block.complete, modifier = modifier)
        }
        is MarkdownBlock.InteractiveUi -> {
            InteractiveUiView(
                htmlCode = block.htmlCode,
                title = block.title,
                modifier = modifier,
                complete = block.complete,
                filePath = block.filePath
            )
        }
        is MarkdownBlock.Math -> {
            NativeMathView(latex = block.latex, isDisplay = block.isDisplay, modifier = modifier)
        }
        is MarkdownBlock.Mermaid -> {
            MermaidDiagramView(code = block.code, modifier = modifier)
        }
        is MarkdownBlock.MemoryChip -> {
            MemoryChipView(body = block.body, complete = block.complete, modifier = modifier)
        }
        is MarkdownBlock.Code -> {
            val officeKind = detectOfficeArtifactKind(block.language)
            if (officeKind != null) {
                OfficeArtifactCard(
                    content = block.code,
                    language = block.language,
                    kind = officeKind,
                    modifier = modifier
                )
            } else {
                CodeBlock(code = block.code, language = block.language, modifier = modifier)
            }
        }
        is MarkdownBlock.CopyCard -> {
            CopyableProseCard(title = block.title, text = block.text, modifier = modifier)
        }
        is MarkdownBlock.Table -> {
            MarkdownTableView(table = block, modifier = modifier)
        }
        is MarkdownBlock.Image -> {
            MarkdownImageView(image = block, modifier = modifier)
        }
        is MarkdownBlock.Video -> {
            MarkdownVideoView(video = block, modifier = modifier)
        }
        is MarkdownBlock.Audio -> {
            MarkdownAudioView(audio = block, modifier = modifier)
        }
        is MarkdownBlock.YouTubeVideo -> {
            YouTubeVideoView(video = block, modifier = modifier)
        }
        is MarkdownBlock.Details -> {
            MarkdownDetailsView(details = block, modifier = modifier)
        }
        is MarkdownBlock.Header -> {
            val (fontSize, topPad, bottomPad) = when (block.level) {
                1 -> Triple(22.sp, 16.dp, 6.dp)
                2 -> Triple(19.sp, 14.dp, 5.dp)
                3 -> Triple(17.sp, 11.dp, 4.dp)
                4 -> Triple(15.5.sp, 8.dp, 3.dp)
                5 -> Triple(14.5.sp, 6.dp, 2.dp)
                else -> Triple(13.5.sp, 5.dp, 2.dp)
            }
            val scaledSize = fontSize * (chatStyle?.headingScale ?: 1f)
            val headerTextStyle = TextStyle(
                fontSize = scaledSize,
                lineHeight = scaledSize * 1.34f,
                letterSpacing = if (block.level <= 2) (-0.2).sp else 0.sp,
                fontWeight = if (block.level <= 2) FontWeight.Bold else FontWeight.SemiBold,
                platformStyle = PlatformTextStyle(includeFontPadding = false),
                color = if (block.level <= 4) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
            )
            val headerTop = (topPad + (chatStyle?.headingGap ?: 0.dp)).coerceAtLeast(4.dp)
            Column(modifier = modifier.fillMaxWidth().padding(top = headerTop, bottom = bottomPad)) {
                if (chatStyle?.headingAccentBar == true && block.level <= 3) {
                    Row(modifier = Modifier.height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .width(3.dp)
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.75f), RoundedCornerShape(1.5.dp))
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        FormattedInlineText(text = block.text, style = headerTextStyle)
                    }
                } else {
                    FormattedInlineText(text = block.text, style = headerTextStyle)
                }
                if (chatStyle?.headingUnderline == true && block.level <= 2) {
                    DsHairlineDivider(
                        modifier = Modifier.padding(top = 4.dp),
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
                    )
                }
            }
        }
        is MarkdownBlock.Bullet -> {
            val bodySize = chatStyle?.bodySize ?: 15.5.sp
            val bodyLineHeight = chatStyle?.lineHeight ?: 25.sp
            Row(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(vertical = chatStyle?.listItemSpacing ?: 3.5.dp)
                    .padding(start = (chatStyle?.listIndent ?: 16.dp) * block.indent.toFloat()),
                verticalAlignment = Alignment.Top
            ) {
                Text(
                    text = if (block.indent == 0) "•" else "◦",
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = bodySize,
                    lineHeight = bodyLineHeight,
                    modifier = Modifier.widthIn(min = chatStyle?.listMarkerWidth ?: 20.dp),
                    style = TextStyle(
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                        lineHeightStyle = LineHeightStyle(
                            alignment = LineHeightStyle.Alignment.Center,
                            trim = LineHeightStyle.Trim.None
                        )
                    )
                )
                FormattedInlineText(
                    text = block.text,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        is MarkdownBlock.Numbered -> {
            val bodySize = chatStyle?.bodySize ?: 15.5.sp
            val bodyLineHeight = chatStyle?.lineHeight ?: 25.sp
            Row(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(vertical = chatStyle?.listItemSpacing ?: 3.5.dp)
                    .padding(start = (chatStyle?.listIndent ?: 16.dp) * block.indent.toFloat()),
                verticalAlignment = Alignment.Top
            ) {
                Text(
                    text = "${block.number} ",
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = bodySize,
                    lineHeight = bodyLineHeight,
                    modifier = Modifier.widthIn(min = chatStyle?.listMarkerWidth ?: 22.dp),
                    style = TextStyle(
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                        lineHeightStyle = LineHeightStyle(
                            alignment = LineHeightStyle.Alignment.Center,
                            trim = LineHeightStyle.Trim.None
                        )
                    )
                )
                FormattedInlineText(
                    text = block.text,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        is MarkdownBlock.Task -> {
            Row(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp, horizontal = 2.dp)
                    .padding(start = (chatStyle?.listIndent ?: 14.dp) * block.indent.toFloat()),
                verticalAlignment = Alignment.Top
            ) {
                Icon(
                    imageVector = if (block.isChecked) DsRoundedIcons.Success else DsRoundedIcons.CircleMinus,
                    contentDescription = if (block.isChecked) stringResource(R.string.markdown_content_completed) else stringResource(R.string.markdown_content_incomplete),
                    tint = if (block.isChecked) chatContentColors().success else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                    modifier = Modifier
                        .padding(top = 1.5.dp, end = 6.dp)
                        .size(17.dp)
                )
                FormattedInlineText(
                    text = block.text,
                    isStrikethrough = block.isChecked,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        is MarkdownBlock.Alert -> {
            MarkdownAlertView(
                alert = block,
                modifier = modifier
            )
        }

        is MarkdownBlock.Blockquote -> {
            val quoteContext = LocalContext.current
            var quoteCopied by remember(block.text) { mutableStateOf(false) }
            LaunchedEffect(quoteCopied) {
                if (quoteCopied) {
                    delay(1800)
                    quoteCopied = false
                }
            }
            val quoteFill = chatStyle?.quoteFill ?: 0f
            val isBareQuote = quoteFill <= 0.001f
            Surface(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                shape = if (isBareQuote) RoundedCornerShape(0.dp) else RoundedCornerShape(AgclioDesign.radii.sm),
                color = if (isBareQuote) Color.Transparent else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = quoteFill)
            ) {
                Row(
                    modifier = Modifier.height(IntrinsicSize.Min),
                    verticalAlignment = Alignment.Top
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(chatStyle?.quoteBarWidth ?: AgclioDesign.borders.strong)
                            .background(
                                when (chatStyle) {
                                    ChatStyle.ENGINEERING -> MaterialTheme.colorScheme.primary.copy(alpha = 0.70f)
                                    ChatStyle.STANDARD -> MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                                    else -> MaterialTheme.colorScheme.outlineVariant
                                },
                                RoundedCornerShape(2.dp)
                            )
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    CompositionLocalProvider(LocalChatContentMuted provides true) {
                        FormattedInlineText(
                            text = block.text,
                            modifier = Modifier
                                .weight(1f)
                                .padding(
                                    vertical = if (isBareQuote) 2.dp else 8.dp,
                                    horizontal = if (isBareQuote) 0.dp else 4.dp
                                )
                        )
                    }
                    if (chatStyle?.showQuoteCopyButton == true) {
                        Box(
                            modifier = Modifier
                                .padding(top = 4.dp, end = 4.dp)
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable {
                                    copyReadingMarkdownToClipboard(quoteContext, block.text, label = "Quote")
                                    quoteCopied = true
                                    AppToastHelper.showToast(
                                        quoteContext.getString(R.string.code_block_copied),
                                        ChatToastType.SUCCESS
                                    )
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (quoteCopied) DsRoundedIcons.Check else DsIconKind.Copy.vector,
                                contentDescription = stringResource(R.string.copy_text),
                                tint = if (quoteCopied) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.68f),
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }
        }
        is MarkdownBlock.HorizontalRule -> {
            DsHairlineDivider(
                modifier = modifier.padding(vertical = 8.dp),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f)
            )
        }
        is MarkdownBlock.Paragraph -> {
            FormattedInlineText(
                text = block.text,
                modifier = modifier.padding(vertical = chatStyle?.paragraphPadding ?: 3.dp)
            )
        }
    }
}

private data class AlertStyle(
    val accentColor: Color,
    val lightBg: Color,
    val darkBg: Color,
    val defaultTitle: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector
)

@Composable
fun MarkdownAlertView(
    alert: MarkdownBlock.Alert,
    modifier: Modifier = Modifier
) {
    val isDark = isAppInDarkTheme()
    val style = when (alert.type) {
        AlertType.NOTE -> AlertStyle(
            accentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            lightBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            darkBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            defaultTitle = stringResource(R.string.markdown_alert_note),
            icon = DsRoundedIcons.About
        )
        AlertType.TIP -> AlertStyle(
            accentColor = chatContentColors().interaction,
            lightBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            darkBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            defaultTitle = stringResource(R.string.markdown_alert_tip),
            icon = DsRoundedIcons.Lightbulb
        )
        AlertType.IMPORTANT -> AlertStyle(
            accentColor = chatContentColors().activity,
            lightBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            darkBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            defaultTitle = stringResource(R.string.markdown_alert_important),
            icon = DsRoundedIcons.Warning
        )
        AlertType.WARNING -> AlertStyle(
            accentColor = chatContentColors().warning,
            lightBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            darkBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            defaultTitle = stringResource(R.string.markdown_alert_warning),
            icon = DsRoundedIcons.Warning
        )
        AlertType.CAUTION -> AlertStyle(
            accentColor = chatContentColors().error,
            lightBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            darkBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            defaultTitle = stringResource(R.string.markdown_alert_caution),
            icon = DsRoundedIcons.Error
        )
    }

    val displayTitle = alert.title ?: style.defaultTitle

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        shape = RoundedCornerShape(AgclioDesign.radii.sm),
        color = if (isDark) style.darkBg else style.lightBg,
        border = BorderStroke(
            AgclioDesign.borders.hairline,
            MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.12f else 0.09f)
        )
    ) {
        Row(modifier = Modifier.height(IntrinsicSize.Min)) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(AgclioDesign.borders.strong)
                    .background(style.accentColor)
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(bottom = if (alert.text.isNotBlank()) 4.dp else 0.dp)
                ) {
                    Icon(
                        imageVector = style.icon,
                        contentDescription = displayTitle,
                        tint = style.accentColor,
                        modifier = Modifier.size(DsRoundedIcons.messageSize)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = displayTitle,
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        letterSpacing = 0.3.sp
                    )
                }

                if (alert.text.isNotBlank()) {
                    FormattedInlineText(
                        text = alert.text,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}



internal object MarkdownBlockCache {
    private data class Key(val content: String, val parseMode: String)
    private val cache = android.util.LruCache<Key, List<MarkdownBlock>>(128)

    fun get(content: String, parseMode: String = "default"): List<MarkdownBlock>? =
        cache.get(Key(content, parseMode))

    fun put(content: String, parseMode: String = "default", blocks: List<MarkdownBlock>) {
        cache.put(Key(content, parseMode), blocks)
    }

    fun getOrParse(
        content: String,
        toolCalls: List<ai.antigem.domain.model.ToolCall> = emptyList(),
        parseMode: String = "default"
    ): List<MarkdownBlock> {
        val base = cache.get(Key(content, parseMode)) ?: parseMarkdownBlocks(content, toolCalls).also {
            cache.put(Key(content, parseMode), it)
        }
        if (toolCalls.isEmpty()) return base
        val toolsById = toolCalls.associateBy { it.id }
        val patched = ArrayList<MarkdownBlock>(base.size + toolCalls.size)
        val seenIds = HashSet<String>(toolCalls.size)
        for (block in base) {
            if (block is MarkdownBlock.AgentTool) {
                seenIds.add(block.toolCall.id)
                val latest = toolsById[block.toolCall.id]
                patched.add(if (latest != null) MarkdownBlock.AgentTool(latest) else block)
            } else {
                patched.add(block)
            }
        }
        for (tc in toolCalls) {
            if (tc.id !in seenIds) {
                patched.add(MarkdownBlock.AgentTool(tc))
            }
        }
        return patched
    }
}

@Composable
fun MarkdownContent(
    content: String,
    toolCalls: List<ai.antigem.domain.model.ToolCall> = emptyList(),
    modifier: Modifier = Modifier,
    onApproveTool: ((ai.antigem.domain.model.ToolCall) -> Unit)? = null,
    onRejectTool: ((ai.antigem.domain.model.ToolCall) -> Unit)? = null,
    onTerminateTool: ((ai.antigem.domain.model.ToolCall) -> Unit)? = null,
    onSubmitChoices: ((ai.antigem.domain.model.ToolCall, List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>, String) -> Unit)? = null,
    onSkipChoices: ((ai.antigem.domain.model.ToolCall, List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>) -> Unit)? = null
) {
    val incrementalParser = remember { IncrementalMarkdownParser() }
    val blocks = remember(content, toolCalls) {
        val cached = MarkdownBlockCache.get(content, "default")
        if (cached != null && toolCalls.isEmpty()) {
            cached
        } else {
            val parsed = incrementalParser.parse(content, toolCalls)
            if (content.isNotEmpty()) {
                MarkdownBlockCache.put(content, "default", parsed)
            }
            parsed
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        blocks.forEachIndexed { index, block ->
            key(index, block::class, (block as? MarkdownBlock.AgentTool)?.toolCall?.id) {
                MarkdownBlockView(
                    block = block,
                    onApproveTool = onApproveTool,
                    onRejectTool = onRejectTool,
                    onTerminateTool = onTerminateTool,
                    onSubmitChoices = onSubmitChoices,
                    onSkipChoices = onSkipChoices
                )
            }
        }
    }
}
@Composable
fun MarkdownDetailsView(
    details: MarkdownBlock.Details,
    modifier: Modifier = Modifier
) {
    var isExpanded by remember(details.summary, details.defaultOpen) { mutableStateOf(details.defaultOpen) }
    ai.antigem.ui.designsystem.DsCard(
        modifier = modifier, flat = true, contentPadding = PaddingValues(0.dp)
    ) {
        ai.antigem.ui.designsystem.DsDisclosureHeader(
            title = details.summary, expanded = isExpanded, onToggle = { isExpanded = !isExpanded }
        )
        DsExpandableContent(expanded = isExpanded) {
            Column(Modifier.fillMaxWidth().padding(AgclioDesign.spacing.md)) {
                key(isExpanded) {
                    SelectionContainer { MarkdownContent(content = details.body) }
                }
            }
        }
    }
}

/** Use a semantic title, never an arbitrary line of diagnostic payload. */
internal fun shortDiagnosticTitle(title: String): String? =
    title.trim().takeIf { it.isNotEmpty() && it.length <= 64 && '\n' !in it && '\r' !in it }

/** Preserve the original diagnostics even when the supplied title is not displayable. */
fun MarkdownBlock.AgentError.diagnosticText(): String {
    val shortTitle = shortDiagnosticTitle(title)
    return listOfNotNull(
        title.takeIf { shortTitle == null && it.isNotBlank() },
        userMessage.takeIf { it.isNotBlank() && it != shortTitle },
        shortError.takeIf { it.isNotBlank() && it != shortTitle },
        errorCode?.let { "Code: $it" },
        errorId.takeIf { it.isNotBlank() }?.let { "ID: $it" },
        fullError.takeIf { it.isNotBlank() },
        rawJson.takeIf { it.isNotBlank() }
    ).distinct().joinToString("\n\n").ifBlank { title }
}

/** A completed error-only reply shares the original message footer, not a second toolbar. */
fun diagnosticOnlyFooterText(message: ai.antigem.domain.model.ChatMessage, diagnostic: String?): String? =
    diagnostic?.takeIf { it.isNotBlank() && !message.isStreaming && responseTextForActions(message).isBlank() }

@Composable
fun AgentErrorCard(
    error: MarkdownBlock.AgentError,
    modifier: Modifier = Modifier
) {
    var expanded by remember(error.errorId, error.title) { mutableStateOf(false) }
    val title = shortDiagnosticTitle(error.title) ?: stringResource(R.string.markdown_content_error)
    val details = remember(error) { error.diagnosticText() }
    val canRecover = error.action == ai.antigem.ui.opencode.OpenCodeUiEvents.ACTION_PROVIDERS
    // A failed operation does not by itself mean the entire Agent turn failed.
    ChatInlineStatusCard(
        icon = DsRoundedIcons.Warning,
        title = title,
        iconTint = chatContentColors().error,
        expanded = expanded,
        onToggle = { expanded = !expanded },
        modifier = modifier,
        expandedContent = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                ExecutionDiagnosticDetails(details.ifBlank { title })
                if (canRecover) {
                    DsButton(
                        text = stringResource(R.string.markdown_content_reconnect_in_settings),
                        onClick = { ai.antigem.ui.opencode.OpenCodeUiEvents.requestProviders() },
                        kind = DsButtonKind.SECONDARY
                    )
                }
            }
        }
    )
}

/** Use the same session-scoped file reference resolver as clickable links.
 * Network URLs and content/data URIs retain their normal media handling. */


/**
 * GPT-style in-thread copyable prose card for drafts, emails, replies, and prompts.
 * Renders in readable body typography instead of monospace code styling with 1-tap clean copy.
 */
@Composable
fun CopyableProseCard(
    title: String?,
    text: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isDark = isAppInDarkTheme()
    val scheme = MaterialTheme.colorScheme
    var copied by remember(text) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(2000)
            copied = false
        }
    }
    val shape = RoundedCornerShape(AgclioDesign.radii.md)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        shape = shape,
        color = scheme.onSurface.copy(alpha = if (isDark) 0.055f else 0.036f),
        border = BorderStroke(
            AgclioDesign.borders.hairline,
            scheme.onSurface.copy(alpha = if (isDark) 0.10f else 0.08f)
        ),
        shadowElevation = 0.dp,
        tonalElevation = 0.dp
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(scheme.onSurface.copy(alpha = if (isDark) 0.035f else 0.025f))
                    .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.copy_text),
                    modifier = Modifier.weight(1f),
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1
                )
                Surface(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable {
                            copyReadingMarkdownToClipboard(context, text, label = title ?: "Draft")
                            copied = true
                            AppToastHelper.showToast(
                                context.getString(R.string.code_block_copied),
                                ChatToastType.SUCCESS
                            )
                        },
                    shape = CircleShape,
                    color = if (copied) QuotaGreen.copy(alpha = 0.14f) else scheme.surface.copy(alpha = if (isDark) 0.72f else 0.92f),
                    border = BorderStroke(
                        AgclioDesign.borders.hairline,
                        if (copied) Color.Transparent else scheme.onSurface.copy(alpha = 0.08f)
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = if (copied) DsRoundedIcons.Check else DsIconKind.Copy.vector,
                            contentDescription = stringResource(R.string.copy_text),
                            tint = if (copied) QuotaGreen else scheme.onSurface,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = stringResource(if (copied) R.string.code_block_copied else R.string.copy_text),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = if (copied) QuotaGreen else scheme.onSurface
                        )
                    }
                }
            }
            DsHairlineDivider(color = scheme.onSurface.copy(alpha = 0.07f))
            val readableText = remember(text) { stripInlineMarkdownForReading(text) }
            Text(
                text = readableText,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 14.5.sp,
                    lineHeight = 23.sp
                ),
                color = scheme.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 13.dp, vertical = 11.dp)
            )
        }
    }
}
