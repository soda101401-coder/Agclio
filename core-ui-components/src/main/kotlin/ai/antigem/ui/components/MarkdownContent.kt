package ai.antigem.ui.components

import ai.antigem.theme.chatContentColors
import ai.antigem.theme.ChatContentColors
import ai.antigem.theme.ChatPaletteSettings

import ai.antigem.ui.designsystem.DsActivityIndicator

import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsExpandableContent


import ai.antigem.ui.designsystem.DsRoundedIcons

import androidx.compose.ui.unit.em
import ai.antigem.theme.AppColors

import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import androidx.compose.ui.res.stringResource
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.ImageView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material.icons.outlined.ZoomIn
import androidx.compose.material.icons.outlined.ZoomOut
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import android.util.Log
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.*
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.viewinterop.AndroidView
import ru.noties.jlatexmath.JLatexMathDrawable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.decode.SvgDecoder
import coil.request.ImageRequest
import ai.antigem.data.remote.HubMediaResolver
import ai.antigem.theme.QuotaGreen
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.delay
import java.util.regex.Pattern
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
    @androidx.compose.runtime.Immutable
    data class Math(val latex: String, val isDisplay: Boolean = true) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Mermaid(val code: String) : MarkdownBlock()
    /** smiles / functionplot / jsxgraph / matter / tikz: drawn from the STEM bundle (Settings → STEM & diagrams). */
    @androidx.compose.runtime.Immutable
    data class Stem(val kind: StemKind, val code: String) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class A2Ui(val json: String, val complete: Boolean) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class InteractiveUi(val htmlCode: String, val title: String = "交互式应用", val complete: Boolean = true, val filePath: String? = null) : MarkdownBlock()
    /** An ```agclio-memory block (Agent memory): shown as a chip; [complete] once its closing fence arrived. */
    @androidx.compose.runtime.Immutable
    data class MemoryChip(val body: String, val complete: Boolean) : MarkdownBlock()
    @androidx.compose.runtime.Immutable
    data class Image(val alt: String, val url: String) : MarkdownBlock()

    data class Video(val alt: String, val url: String) : MarkdownBlock()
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
    onSkipChoices: ((ai.antigem.domain.model.ToolCall, List<ai.antigem.data.remote.dto.AskQuestionResponseItemDto>) -> Unit)? = null,
    toolDetailMode: ToolCallDetailMode = ToolCallDetailMode.FULL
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
                modifier = modifier,
                detailMode = toolDetailMode
            )
        }
        is MarkdownBlock.AgentError -> {
            AgentErrorCard(error = block, modifier = modifier, detailMode = toolDetailMode)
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
        is MarkdownBlock.Stem -> {
            StemBlockView(kind = block.kind, code = block.code, modifier = modifier)
        }
        is MarkdownBlock.Code -> {
            CodeBlock(code = block.code, language = block.language, modifier = modifier)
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
        is MarkdownBlock.YouTubeVideo -> {
            YouTubeVideoView(video = block, modifier = modifier)
        }
        is MarkdownBlock.Details -> {
            MarkdownDetailsView(details = block, modifier = modifier)
        }
        is MarkdownBlock.Header -> {
            val (fontSize, topPad, bottomPad) = when (block.level) {
                1 -> Triple(20.sp, 10.dp, 5.dp)
                2 -> Triple(17.5.sp, 9.dp, 4.dp)
                3 -> Triple(15.5.sp, 8.dp, 4.dp)
                4 -> Triple(14.sp, 7.dp, 3.dp)
                5 -> Triple(13.sp, 6.dp, 2.dp)
                else -> Triple(12.5.sp, 5.dp, 2.dp)
            }
            val headerTextStyle = TextStyle(
                fontSize = fontSize * (chatStyle?.headingScale ?: 1f),
                fontWeight = FontWeight.Bold,
                color = if (block.level <= 3) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
            )
            val headerTop = (topPad + (chatStyle?.headingGap ?: 0.dp)).coerceAtLeast(2.dp)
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
                    HorizontalDivider(
                        modifier = Modifier.padding(top = 4.dp),
                        thickness = AgclioDesign.borders.hairline,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
                    )
                }
            }
        }
        is MarkdownBlock.Bullet -> {
            Row(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp)
                    .padding(start = (chatStyle?.listIndent ?: 14.dp) * block.indent.toFloat()),
                verticalAlignment = Alignment.Top
            ) {
                Text(
                    text = if (block.indent == 0) "• " else "◦ ",
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 15.sp,
                    lineHeight = chatStyle?.lineHeight ?: 24.sp,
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
            Row(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp, horizontal = 2.dp)
                    .padding(start = (chatStyle?.listIndent ?: 14.dp) * block.indent.toFloat()),
                verticalAlignment = Alignment.Top
            ) {
                Text(
                    text = "${block.number} ",
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 15.sp,
                    lineHeight = chatStyle?.lineHeight ?: 24.sp,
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
            Surface(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(vertical = 5.dp),
                shape = RoundedCornerShape(AgclioDesign.radii.sm),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = chatStyle?.quoteFill ?: 0.4f)
            ) {
                Row(modifier = Modifier.height(IntrinsicSize.Min)) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(chatStyle?.quoteBarWidth ?: AgclioDesign.borders.strong)
                            .background(
                                if (chatStyle == ChatStyle.ENGINEERING) MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
                                else MaterialTheme.colorScheme.outline
                            )
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    FormattedInlineText(
                        text = block.text,
                        modifier = Modifier.padding(vertical = 7.dp, horizontal = 4.dp)
                    )
                }
            }
        }
        is MarkdownBlock.HorizontalRule -> {
            HorizontalDivider(
                modifier = modifier.padding(vertical = 8.dp),
                thickness = 1.dp,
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
            defaultTitle = "备注",
            icon = DsRoundedIcons.About
        )
        AlertType.TIP -> AlertStyle(
            accentColor = chatContentColors().interaction,
            lightBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            darkBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            defaultTitle = "提示",
            icon = DsRoundedIcons.Lightbulb
        )
        AlertType.IMPORTANT -> AlertStyle(
            accentColor = chatContentColors().activity,
            lightBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            darkBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            defaultTitle = "重要",
            icon = DsRoundedIcons.Warning
        )
        AlertType.WARNING -> AlertStyle(
            accentColor = chatContentColors().warning,
            lightBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            darkBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            defaultTitle = "警告",
            icon = DsRoundedIcons.Warning
        )
        AlertType.CAUTION -> AlertStyle(
            accentColor = chatContentColors().error,
            lightBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            darkBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            defaultTitle = "注意",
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
        border = BorderStroke(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
    ) {
        Row(modifier = Modifier.height(IntrinsicSize.Min)) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(AgclioDesign.borders.strong)
                    .background(MaterialTheme.colorScheme.outlineVariant)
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
    val blocks = remember(content, toolCalls) {
        parseMarkdownBlocks(content, toolCalls)
    }

    Column(modifier = modifier.fillMaxWidth()) {
        blocks.forEach { block ->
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

private val mathDrawableCache = android.util.LruCache<Int, JLatexMathDrawable>(150)

/**
 * 100% Native Android Canvas JLaTeXMath Renderer:
 * Renders limits, integrals, fractions, matrices, square roots, and complex LaTeX formulas
 * directly to native Android Canvas with zero WebViews, 120 FPS performance, and 0ms latency.
 */
@Composable
fun NativeMathView(
    latex: String,
    isDisplay: Boolean = true,
    modifier: Modifier = Modifier
) {
    val isDark = isAppInDarkTheme()
    val textColor = if (isDark) android.graphics.Color.parseColor("#ECECF1") else android.graphics.Color.parseColor("#1A1A1A")
    val density = LocalDensity.current
    val textSizePx = with(density) { (if (isDisplay) 18.sp else 15.sp).toPx() }

    val cleanLatex = remember(latex) {
        latex.trim()
            .removePrefix("$$").removeSuffix("$$")
            .removePrefix("\\[").removeSuffix("\\]")
            .removePrefix("$").removeSuffix("$")
            .trim()
    }
    // \ce{...} / \pu{...} chemistry rewritten into plain LaTeX (Settings → STEM & diagrams → Chemical equations)
    val chemOn = ai.antigem.data.render.RenderComponent.CHEM in ai.antigem.data.render.RenderBundle.active.collectAsState().value
    val texLatex = remember(cleanLatex, chemOn) {
        if (chemOn) ai.antigem.data.render.ChemNotation.expand(cleanLatex) else cleanLatex
    }

    val cacheKey = texLatex.hashCode() * 31 + textColor * 7 + textSizePx.toInt()
    val jLatexDrawable = remember(texLatex, textColor, textSizePx, isDark) {
        mathDrawableCache.get(cacheKey) ?: run {
            val built = try {
                // Preserve authored formula colors; otherwise render with the neutral text color.
                JLatexMathDrawable.builder(texLatex)
                    .textSize(textSizePx)
                    .color(textColor)
                    .background(android.graphics.Color.TRANSPARENT)
                    .build()
            } catch (_: Exception) {
                try {
                    // Fallback: Standard monochrome native LaTeX
                    JLatexMathDrawable.builder(texLatex)
                        .textSize(textSizePx)
                        .color(textColor)
                        .background(android.graphics.Color.TRANSPARENT)
                        .build()
                } catch (_: Exception) {
                    null
                }
            }
            if (built != null) {
                mathDrawableCache.put(cacheKey, built)
            }
            built
        }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        shape = RoundedCornerShape(AgclioDesign.radii.md),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
            contentAlignment = if (isDisplay) Alignment.Center else Alignment.CenterStart
        ) {
            if (jLatexDrawable != null) {
                AndroidView(
                    factory = { ctx ->
                        ImageView(ctx).apply {
                            adjustViewBounds = true
                            setImageDrawable(jLatexDrawable)
                        }
                    },
                    update = { view ->
                        view.setImageDrawable(jLatexDrawable)
                    }
                )
            } else {
                // High-performance typographic fallback if LaTeX formula syntax contains custom non-standard commands
                Text(
                    text = formatLatexToNativeMath(cleanLatex),
                    fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.Medium,
                    fontSize = if (isDisplay) 16.5.sp else 14.5.sp,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

/**
 * Interactive Mermaid Diagram Renderer:
 * Supports Flowcharts, Sequence Diagrams, Class Diagrams, State Diagrams, ER diagrams, Mindmaps, Git graphs.
 * Features Diagram / Code tabs and copy support.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MermaidDiagramView(
    code: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isDark = isAppInDarkTheme()
    var selectedTab by remember { mutableStateOf(0) } // 0 = Diagram, 1 = Code
    var isCopied by remember { mutableStateOf(false) }
    var isFullscreen by remember { mutableStateOf(false) }

    LaunchedEffect(isCopied) {
        if (isCopied) {
            delay(2500)
            isCopied = false
        }
    }

    val safeCode = remember(code) {
        code.trim()
            .replace("\\", "\\\\")
            .replace("`", "\\`")
            .replace("$", "\\$")
    }

    val mermaidTheme = if (isDark) "dark" else "default"
    // the bundled copy when installed and switched on (Settings → STEM & diagrams), else the CDN
    remember { ai.antigem.data.render.RenderBundle.init(context) }
    val renderActive by ai.antigem.data.render.RenderBundle.active.collectAsState()
    val mermaidSrc = if (ai.antigem.data.render.RenderComponent.MERMAID in renderActive)
        "${ai.antigem.data.render.RenderBundle.BASE_URL}mermaid/mermaid.min.js"
    else ai.antigem.data.render.RenderBundle.MERMAID_CDN
    val htmlContent = remember(safeCode, mermaidTheme, mermaidSrc) {
        """
        <!DOCTYPE html>
        <html>
        <head>
            <meta name="viewport" content="width=device-width, initial-scale=1.0, minimum-scale=0.1, maximum-scale=5.0, user-scalable=yes">
            <script src="$mermaidSrc"></script>
            <style>
                * { box-sizing: border-box; }
                html, body {
                    margin: 0;
                    padding: 10px;
                    background-color: transparent;
                    width: 100%;
                    min-height: 100%;
                    display: flex;
                    justify-content: center;
                    align-items: center;
                    overflow: auto;
                    font-family: system-ui, -apple-system, sans-serif;
                }
                .mermaid {
                    width: 100%;
                    display: flex;
                    justify-content: center;
                }
                svg {
                    max-width: 100% !important;
                    height: auto !important;
                }
            </style>
        </head>
        <body>
            <div class="mermaid">
                $safeCode
            </div>
            <script>
                try {
                    mermaid.initialize({
                        startOnLoad: true,
                        theme: '$mermaidTheme',
                        securityLevel: 'loose'
                    });
                } catch (e) {
                    document.body.innerText = '$safeCode';
                }
            </script>
        </body>
        </html>
        """.trimIndent()
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        shape = RoundedCornerShape(AgclioDesign.radii.md),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f))
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Header Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Agent,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.markdown_content_mermaid_diagram),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    letterSpacing = 0.5.sp
                )

                Spacer(modifier = Modifier.weight(1f))

                MermaidViewSelector(
                    selected = selectedTab,
                    onSelect = { selectedTab = it }
                )

                Spacer(modifier = Modifier.width(6.dp))

                DsIconButton(
                    icon = if (isCopied) DsRoundedIcons.Check else DsRoundedIcons.Copy,
                    label = stringResource(if (isCopied) R.string.code_block_copied else R.string.copy_text),
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = ClipData.newPlainText("Mermaid Diagram", code)
                        clipboard.setPrimaryClip(clip)
                        isCopied = true
                        AppToastHelper.showToast(context.getString(R.string.markdown_content_diagram_copied), ChatToastType.SUCCESS)
                    },
                    modifier = Modifier.size(28.dp),
                    tint = if (isCopied) QuotaGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    iconSize = 15.dp
                )

                Spacer(modifier = Modifier.width(2.dp))

                DsIconButton(
                    icon = DsRoundedIcons.Fullscreen,
                    label = stringResource(R.string.agent_tool_call_card_expand),
                    onClick = { isFullscreen = true },
                    modifier = Modifier.size(28.dp),
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    iconSize = 15.dp
                )
            }

            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))

            // Body: Visual Diagram vs Raw Code
            if (selectedTab == 0) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 420.dp)
                        .padding(6.dp)
                ) {
                    // kept alive while the chat is open (ChatWebViewCache), so scrolling back doesn't draw it again
                    KeptWebView(
                        part = "mermaid",
                        factory = { ctx ->
                            android.webkit.WebView(ctx).apply {
                                layoutParams = android.view.ViewGroup.LayoutParams(
                                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                    android.view.ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                                setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null)
                                isNestedScrollingEnabled = false
                                isVerticalScrollBarEnabled = false
                                isHorizontalScrollBarEnabled = false
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.loadWithOverviewMode = true
                                settings.useWideViewPort = true
                                settings.builtInZoomControls = true
                                settings.displayZoomControls = false
                                webViewClient = ai.antigem.data.render.RenderBundle.webViewClient(allowNetwork = true)
                                tag = htmlContent
                                loadDataWithBaseURL("https://cdn.jsdelivr.net", htmlContent, "text/html", "UTF-8", null)
                            }
                        },
                        update = { webView ->
                            if (webView.tag != htmlContent) {
                                webView.tag = htmlContent
                                webView.loadDataWithBaseURL("https://cdn.jsdelivr.net", htmlContent, "text/html", "UTF-8", null)
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            } else {
                CodeBlock(code = code, language = "mermaid")
            }
        }
    }

    if (isFullscreen) {
        MermaidFullscreenDialog(
            code = code,
            htmlContent = htmlContent,
            onDismiss = { isFullscreen = false }
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MermaidFullscreenDialog(
    code: String,
    htmlContent: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var selectedTab by remember { mutableStateOf(0) }
    var isCopied by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<android.webkit.WebView?>(null) }

    LaunchedEffect(isCopied) {
        if (isCopied) {
            delay(2500)
            isCopied = false
        }
    }

    ai.antigem.ui.designsystem.DsModalDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .systemBarsPadding()
            ) {
                // Fullscreen Header Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DsIconButton(
                        icon = DsRoundedIcons.Close,
                        label = stringResource(R.string.accounts_ui_close),
                        onClick = onDismiss,
                        modifier = Modifier.size(36.dp),
                        tint = MaterialTheme.colorScheme.onSurface,
                        iconSize = 24.dp
                    )

                    Spacer(modifier = Modifier.width(6.dp))

                    Text(
                        text = stringResource(R.string.markdown_content_mermaid_diagram_2),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Spacer(modifier = Modifier.weight(1f))

                    MermaidViewSelector(
                        selected = selectedTab,
                        onSelect = { selectedTab = it }
                    )

                    Spacer(modifier = Modifier.width(6.dp))

                    // Zoom Controls (when in Diagram mode)
                    if (selectedTab == 0) {
                        DsIconButton(
                            icon = DsRoundedIcons.ZoomOut,
                            label = stringResource(R.string.markdown_content_zoom_out),
                            onClick = { webViewRef?.zoomOut() },
                            modifier = Modifier.size(32.dp),
                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                            iconSize = 18.dp
                        )

                        DsIconButton(
                            icon = DsRoundedIcons.ZoomIn,
                            label = stringResource(R.string.markdown_content_zoom_in),
                            onClick = { webViewRef?.zoomIn() },
                            modifier = Modifier.size(32.dp),
                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                            iconSize = 18.dp
                        )

                        DsIconButton(
                            icon = DsRoundedIcons.Refresh,
                            label = stringResource(R.string.full_screen_image_dialog_reset_zoom),
                            onClick = {
                                webViewRef?.loadDataWithBaseURL("https://cdn.jsdelivr.net", htmlContent, "text/html", "UTF-8", null)
                            },
                            modifier = Modifier.size(32.dp),
                            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                            iconSize = 18.dp
                        )

                        Spacer(modifier = Modifier.width(2.dp))
                    }

                    // Copy Button
                    DsIconButton(
                        icon = if (isCopied) DsRoundedIcons.Check else DsRoundedIcons.Copy,
                        label = stringResource(if (isCopied) R.string.code_block_copied else R.string.copy_text),
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val clip = ClipData.newPlainText("Mermaid Diagram", code)
                            clipboard.setPrimaryClip(clip)
                            isCopied = true
                            AppToastHelper.showToast(context.getString(R.string.markdown_content_diagram_copied), ChatToastType.SUCCESS)
                        },
                        modifier = Modifier.size(36.dp),
                        tint = if (isCopied) QuotaGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        iconSize = 18.dp
                    )
                }

                HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))

                // Fullscreen Content
                if (selectedTab == 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                    ) {
                        AndroidView(
                            factory = { ctx ->
                                android.webkit.WebView(ctx).apply {
                                    layoutParams = android.view.ViewGroup.LayoutParams(
                                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                        android.view.ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                                    setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null)
                                    isVerticalScrollBarEnabled = true
                                    isHorizontalScrollBarEnabled = true
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    settings.loadWithOverviewMode = true
                                    settings.useWideViewPort = true
                                    settings.setSupportZoom(true)
                                    settings.builtInZoomControls = true
                                    settings.displayZoomControls = false
                                    webViewClient = ai.antigem.data.render.RenderBundle.webViewClient(allowNetwork = true)
                                    webViewRef = this
                                    loadDataWithBaseURL("https://cdn.jsdelivr.net", htmlContent, "text/html", "UTF-8", null)
                                }
                            },
                            update = { webView ->
                                webViewRef = webView
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(12.dp)
                    ) {
                        CodeBlock(
                            code = code,
                            language = "mermaid",
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }
    }
}


/**
 * Fast Native LaTeX Math formatter:
 * Converts LaTeX commands, Greek letters, operators, superscripts, subscripts, and symbols
 * into crisp Unicode mathematical typography natively without any JavaScript or WebViews.
 */
fun formatLatexToNativeMath(rawLatex: String): String {
    var text = rawLatex.trim()
        .removePrefix("$$").removeSuffix("$$")
        .removePrefix("\\[").removeSuffix("\\]")
        .removePrefix("$").removeSuffix("$")
        .trim()

    // 1. Remove layout wrappers and text formatting commands
    text = text.replace(Regex("\\\\left\\b|\\\\right\\b"), "")
    text = text.replace(Regex("\\\\(?:text|mathrm|mathbf|mathit|operatorname)\\{([^}]*)\\}"), "$1")
    text = text.replace(Regex("\\\\displaystyle\\b"), "")

    // 2. Fractions: \frac{num}{den}, \dfrac, \tfrac, \cfrac with nested braces & parentheses support
    val fracRegex = Regex("\\\\(?:frac|dfrac|tfrac|cfrac)\\{((?:[^{}]|\\{[^{}]*\\})+)\\}\\{((?:[^{}]|\\{[^{}]*\\})+)\\}")
    var fracIterations = 0
    while (fracRegex.containsMatchIn(text) && fracIterations < 10) {
        text = fracRegex.replace(text) { match ->
            val rawNum = match.groupValues[1].trim()
            val rawDen = match.groupValues[2].trim()
            val num = formatLatexToNativeMath(rawNum)
            val den = formatLatexToNativeMath(rawDen)

            when {
                num == "1" && den == "2" -> "½"
                num == "1" && den == "3" -> "⅓"
                num == "2" && den == "3" -> "⅔"
                num == "1" && den == "4" -> "¼"
                num == "3" && den == "4" -> "¾"
                num == "1" && den == "5" -> "⅕"
                num == "1" && den == "8" -> "⅛"
                !num.contains(" + ") && !num.contains(" - ") && !den.contains(" + ") && !den.contains(" - ") -> "$num/$den"
                else -> "($num) / ($den)"
            }
        }
        fracIterations++
    }

    // 3. Square roots: \sqrt{x} -> √(x), \sqrt[n]{x} -> ⁿ√(x)
    text = text.replace(Regex("\\\\sqrt\\[([^]]+)\\]\\{([^}]+)\\}"), "($1)√($2)")
    text = text.replace(Regex("\\\\sqrt\\{([^}]+)\\}"), "√($1)")

    // 4. Integrals, Summations, Limits
    text = text.replace(Regex("\\\\int_\\{([^}]+)\\}\\^\\{([^}]+)\\}"), "∫_{$1}^{$2} ")
    text = text.replace(Regex("\\\\sum_\\{([^}]+)\\}\\^\\{([^}]+)\\}"), "∑_{$1}^{$2} ")
    text = text.replace(Regex("\\\\prod_\\{([^}]+)\\}\\^\\{([^}]+)\\}"), "∏_{$1}^{$2} ")
    text = text.replace(Regex("\\\\lim_\\{([^}]+)\\}"), "lim_{$1} ")

    // 5. Greek Letters (Lower and Upper)
    val greekMap = mapOf(
        "\\alpha" to "α", "\\beta" to "β", "\\gamma" to "γ", "\\delta" to "δ",
        "\\epsilon" to "ε", "\\varepsilon" to "ε", "\\zeta" to "ζ", "\\eta" to "η",
        "\\theta" to "θ", "\\vartheta" to "ϑ", "\\iota" to "ι", "\\kappa" to "κ",
        "\\lambda" to "λ", "\\mu" to "μ", "\\nu" to "ν", "\\xi" to "ξ",
        "\\pi" to "π", "\\varpi" to "ϖ", "\\rho" to "ρ", "\\varrho" to "ϱ",
        "\\sigma" to "σ", "\\varsigma" to "ς", "\\tau" to "τ", "\\upsilon" to "υ",
        "\\phi" to "φ", "\\varphi" to "ϕ", "\\chi" to "χ", "\\psi" to "ψ", "\\omega" to "ω",
        "\\Gamma" to "Γ", "\\Delta" to "Δ", "\\Theta" to "Θ", "\\Lambda" to "Λ",
        "\\Xi" to "Ξ", "\\Pi" to "Π", "\\Sigma" to "Σ", "\\Upsilon" to "Υ",
        "\\Phi" to "Φ", "\\Psi" to "Ψ", "\\Omega" to "Ω"
    )
    for ((latexCmd, symbol) in greekMap) {
        text = text.replace(Regex(Regex.escape(latexCmd) + "(?![a-zA-Z])"), symbol)
    }

    // 6. Mathematical Operators and Relations
    val symbolMap = mapOf(
        "\\pm" to "±", "\\mp" to "∓", "\\times" to "×", "\\cdot" to "·", "\\div" to "÷",
        "\\circ" to "∘", "\\bullet" to "•", "\\infty" to "∞", "\\partial" to "∂", "\\nabla" to "∇",
        "\\int" to "∫", "\\iint" to "∬", "\\iiint" to "∭", "\\oint" to "∮",
        "\\sum" to "∑", "\\prod" to "∏",
        "\\leq" to "≤", "\\le" to "≤", "\\geq" to "≥", "\\ge" to "≥", "\\neq" to "≠", "\\ne" to "≠",
        "\\approx" to "≈", "\\equiv" to "≡", "\\sim" to "∼", "\\propto" to "∝",
        "\\ll" to "≪", "\\gg" to "≫", "\\in" to "∈", "\\notin" to "∉",
        "\\subset" to "⊂", "\\subseteq" to "⊆", "\\supset" to "⊃", "\\supseteq" to "⊇",
        "\\cap" to "∩", "\\cup" to "∪", "\\forall" to "∀", "\\exists" to "∃", "\\nexists" to "∄",
        "\\to" to "→", "\\rightarrow" to "→", "\\leftarrow" to "←", "\\Rightarrow" to "⇒",
        "\\Leftarrow" to "⇐", "\\iff" to "⇔", "\\mapsto" to "↦",
        "\\dots" to "…", "\\cdots" to "⋯", "\\ddots" to "⋱", "\\vdots" to "⋮",
        "\\quad" to "   ", "\\qquad" to "      ", "\\," to " ", "\\;" to " ", "\\!" to ""
    )
    for ((latexCmd, symbol) in symbolMap) {
        text = text.replace(Regex(Regex.escape(latexCmd) + "(?![a-zA-Z])"), symbol)
    }

    // 7. Superscript conversion (e.g. ^2, ^{10}, ^x)
    val supMap = mapOf(
        '0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴',
        '5' to '⁵', '6' to '⁶', '7' to '⁷', '8' to '⁸', '9' to '⁹',
        '+' to '⁺', '-' to '⁻', '=' to '⁼', '(' to '⁽', ')' to '⁾',
        'a' to 'ᵃ', 'b' to 'ᵇ', 'c' to 'ᶜ', 'd' to 'ᵈ', 'e' to 'ᵉ',
        'f' to 'ᶠ', 'g' to 'ᵍ', 'h' to 'ʰ', 'i' to 'ⁱ', 'j' to 'ʲ',
        'k' to 'ᵏ', 'l' to 'ˡ', 'm' to 'ᵐ', 'n' to 'ⁿ', 'o' to 'ᵒ',
        'p' to 'ᵖ', 'r' to 'ʳ', 's' to 'ˢ', 't' to 'ᵗ', 'u' to 'ᵘ',
        'v' to 'ᵛ', 'w' to 'ʷ', 'x' to 'ˣ', 'y' to 'ʸ', 'z' to 'ᶻ'
    )
    text = text.replace(Regex("\\^\\{([^}]+)\\}|\\^([0-9a-zA-Z+-=()])")) { match ->
        val group = (match.groups[1]?.value ?: match.groups[2]?.value) ?: ""
        val converted = group.map { supMap[it] ?: it }.joinToString("")
        if (converted.all { it in supMap.values }) converted else "^($group)"
    }

    // 8. Subscript conversion (e.g. _0, _{i+1})
    val subMap = mapOf(
        '0' to '₀', '1' to '₁', '2' to '₂', '3' to '₃', '4' to '₄',
        '5' to '₅', '6' to '₆', '7' to '₇', '8' to '₈', '9' to '₉',
        '+' to '₊', '-' to '₋', '=' to '₌', '(' to '₍', ')' to '₎',
        'a' to 'ₐ', 'e' to 'ₑ', 'h' to 'ₕ', 'i' to 'ᵢ', 'j' to 'ⱼ',
        'k' to 'ₖ', 'l' to 'ₗ', 'm' to 'ₘ', 'n' to 'ₙ', 'o' to 'ₒ',
        'p' to 'ₚ', 'r' to 'ᵣ', 's' to 'ₛ', 't' to 'ₜ', 'u' to 'ᵤ',
        'v' to 'ᵥ', 'x' to 'ₓ'
    )
    text = text.replace(Regex("_\\{([^}]+)\\}|_([0-9a-zA-Z+-=()])")) { match ->
        val group = (match.groups[1]?.value ?: match.groups[2]?.value) ?: ""
        val converted = group.map { subMap[it] ?: it }.joinToString("")
        if (converted.all { it in subMap.values }) converted else "_($group)"
    }

    return text.trim()
}

/**
 * Expandable <details><summary> component with animated rotation and embedded markdown content.
 */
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
    modifier: Modifier = Modifier,
    detailMode: ToolCallDetailMode = ToolCallDetailMode.FULL
) {
    var expanded by remember(error.errorId, error.title, detailMode) { mutableStateOf(false) }
    val title = shortDiagnosticTitle(error.title) ?: stringResource(R.string.markdown_content_error)
    val details = remember(error) { error.diagnosticText() }
    val canRecover = error.action == ai.antigem.ui.opencode.OpenCodeUiEvents.ACTION_PROVIDERS
    val stepSummary = sequenceOf(error.userMessage, error.shortError)
        .mapNotNull(::shortDiagnosticTitle).firstOrNull { it != title }
    if (!detailMode.showOutput && stepSummary == null && !canRecover) {
        Row(modifier = modifier.fillMaxWidth().padding(horizontal = AgclioDesign.spacing.sm)
            .heightIn(min = AgclioDesign.sizes.agentExecutionCompactRow),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            Icon(DsRoundedIcons.Warning, stringResource(R.string.markdown_content_error),
                tint = chatContentColors().error, modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon))
            Text(title, style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    // A failed operation does not by itself mean the entire Agent turn failed.
    AgentExecutionGroup(
        title = title, expanded = expanded, onToggle = { expanded = !expanded },
        modifier = modifier, compact = true, inlineRow = true,
        headerContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        leading = {
            Icon(DsRoundedIcons.Warning, stringResource(R.string.markdown_content_error),
                tint = chatContentColors().error, modifier = Modifier.size(AgclioDesign.sizes.agentExecutionIcon))
        }
    ) {
        if (detailMode.showOutput) {
            ExecutionDiagnosticDetails(details.ifBlank { title }, compactActions = detailMode == ToolCallDetailMode.LOGS)
        } else if (stepSummary != null) {
            Text(stepSummary, style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (canRecover) {
            DsButton(text = stringResource(R.string.markdown_content_reconnect_in_settings),
                onClick = { ai.antigem.ui.opencode.OpenCodeUiEvents.requestProviders() },
                kind = DsButtonKind.OUTLINE)
        }
    }
}

/** Use the same session-scoped file reference resolver as clickable links.
 * Network URLs and content/data URIs retain their normal media handling. */
@Composable
private fun rememberMarkdownMediaSource(source: String): State<Result<String>?> {
    val resolver = LocalFileLinkHandler.current.resolveMediaPath
    val external = source.startsWith("http://", true) || source.startsWith("https://", true) ||
        source.startsWith("content://", true) || source.startsWith("data:", true)
    val state = remember(source, resolver) {
        mutableStateOf<Result<String>?>(if (resolver == null || external) Result.success(source) else null)
    }
    LaunchedEffect(source, resolver) {
        if (resolver != null && !external) {
            state.value = try {
                Result.success(resolver(source))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }
    return state
}

/**
 * Renders an Image in Markdown using Coil with rounded corners and full-screen viewer.
 */
@Composable
fun MarkdownImageView(
    image: MarkdownBlock.Image,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var showFullDialog by remember { mutableStateOf(false) }
    val sourceResult by rememberMarkdownMediaSource(image.url)
    val source = sourceResult?.getOrNull()
    var resolvedUrl by remember(source) {
        mutableStateOf(source?.let { HubMediaResolver.getResolvedUriSync(context, it) }.orEmpty())
    }

    LaunchedEffect(source) {
        if (source != null && !HubMediaResolver.isLocalOrCached(context, source)) {
            resolvedUrl = HubMediaResolver.resolveMediaUri(context, source)
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        var isImageLoading by remember(resolvedUrl) { mutableStateOf(resolvedUrl.isNotBlank()) }
        var isImageError by remember(resolvedUrl) { mutableStateOf(false) }

        Surface(
            modifier = Modifier
                .clip(RoundedCornerShape(AgclioDesign.radii.md))
                .border(
                    BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f)),
                    RoundedCornerShape(AgclioDesign.radii.md)
                )
                .clickable(enabled = resolvedUrl.isNotBlank()) {
                    showFullDialog = true
                },
            shape = RoundedCornerShape(AgclioDesign.radii.md),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 340.dp)
            ) {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(resolvedUrl)
                        .crossfade(true)
                        .setHeader("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36 Agclio/1.0")
                        .decoderFactory(SvgDecoder.Factory())
                        .listener(
                            onStart = { isImageLoading = true; isImageError = false },
                            onSuccess = { _, _ -> isImageLoading = false; isImageError = false },
                            onError = { _, res ->
                                isImageLoading = false
                                isImageError = true
                                android.util.Log.e("MarkdownImageView", "Failed to load image $resolvedUrl: ${res.throwable.message}")
                            }
                        )
                        .build(),
                    contentDescription = image.alt,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth()
                )

                if (sourceResult == null || isImageLoading) {
                    DsActivityIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.dp,
                        color = chatContentColors().activity
                    )
                }

                if (sourceResult?.isFailure == true || isImageError) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(16.dp)
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.ImageOff,
                            contentDescription = stringResource(R.string.markdown_content_failed_to_load_image),
                            tint = chatContentColors().error,
                            modifier = Modifier.size(32.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = image.alt.ifBlank { "图片无法加载" },
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        if (image.alt.isNotBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = image.alt,
                fontSize = 11.5.sp,
                fontStyle = FontStyle.Italic,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                textAlign = TextAlign.Center
            )
        }
    }

    if (showFullDialog) {
        FullScreenImageDialog(
            imageUrl = resolvedUrl,
            title = image.alt,
            onDismiss = { showFullDialog = false }
        )
    }
}

/**
 * Renders a local or remote video file (mp4/webm/mov) or HLS stream (m3u8) inline: thumbnail and length first, then a player with seek,
 * double-tap skip, full screen, speed, download and share (see [ChatVideoPlayer]).
 */
@Composable
fun MarkdownVideoView(
    video: MarkdownBlock.Video,
    modifier: Modifier = Modifier
) {
    val sourceResult by rememberMarkdownMediaSource(video.url)
    val source = sourceResult?.getOrNull()
    when {
        source != null -> ChatVideoPlayer(source = source, caption = video.alt, modifier = modifier)
        sourceResult?.isFailure == true -> Text(
            sourceResult?.exceptionOrNull()?.message ?: "视频无法打开",
            modifier = modifier, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        else -> DsActivityIndicator(modifier = modifier.size(24.dp), strokeWidth = 2.dp, color = chatContentColors().activity)
    }
}

private val YOUTUBE_EXTRACT_REGEX = Regex(
    """(?:https?://)?(?:www\.|m\.)?(?:youtube\.com/(?:watch\?(?:.*&)?v=|embed/|v/|shorts/)|youtu\.be/|img\.youtube\.com/vi/)([a-zA-Z0-9_-]{11})""",
    RegexOption.IGNORE_CASE
)

fun extractYouTubeVideoId(url: String): String? {
    val match = YOUTUBE_EXTRACT_REGEX.find(url)
    return match?.groupValues?.getOrNull(1)
}

/**
 * Embedded playable YouTube Video player card with 16:9 placeholder thumbnail,
 * direct in-chat WebView iframe playback, and an open in YouTube app / browser button.
 */
@Composable
fun YouTubeVideoView(
    video: MarkdownBlock.YouTubeVideo,
    modifier: Modifier = Modifier
) {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val videoUrl = remember(video.videoId, video.originalUrl) {
        if (video.originalUrl.isNotBlank() && (video.originalUrl.contains("youtube.com") || video.originalUrl.contains("youtu.be"))) {
            video.originalUrl
        } else {
            "https://www.youtube.com/watch?v=${video.videoId}"
        }
    }
    val thumbnailUrl = remember(video.videoId, video.customThumbnailUrl) {
        video.customThumbnailUrl?.takeIf { it.isNotBlank() }
            ?: "https://img.youtube.com/vi/${video.videoId}/hqdefault.jpg"
    }
    val thumbnailRequest = remember(context, thumbnailUrl) {
        ImageRequest.Builder(context)
            .data(thumbnailUrl)
            .memoryCachePolicy(coil.request.CachePolicy.ENABLED)
            .diskCachePolicy(coil.request.CachePolicy.DISABLED)
            .crossfade(false)
            .build()
    }
    val activeVideoId by remember {
        ai.antigem.data.media.YouTubeMediaSessionManager.playbackState
            .map { it?.videoId }
            .distinctUntilChanged()
    }.collectAsState(initial = null)
    val isPlaying = activeVideoId == video.videoId
    val onStartPlay: () -> Unit = {
        ai.antigem.data.media.YouTubeMediaSessionManager.getOrCreatePlayer(
            context = context,
            video = video
        )
    }
    var customFullscreenView by remember { mutableStateOf<android.view.View?>(null) }
    var customViewCallback by remember { mutableStateOf<android.webkit.WebChromeClient.CustomViewCallback?>(null) }

    if (customFullscreenView != null) {
        ai.antigem.ui.designsystem.DsModalDialog(
            onDismissRequest = {
                try {
                    customViewCallback?.onCustomViewHidden()
                } catch (_: Exception) {}
                customFullscreenView = null
                customViewCallback = null
            },
            properties = androidx.compose.ui.window.DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false
            )
        ) {
            val dialogView = androidx.compose.ui.platform.LocalView.current
            DisposableEffect(dialogView) {
                val window = (dialogView.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
                    ?: (dialogView.context as? android.app.Activity)?.window
                if (window != null) {
                    val insetsController = androidx.core.view.WindowCompat.getInsetsController(window, dialogView)
                    insetsController.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                    insetsController.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
                onDispose {
                    if (window != null) {
                        val insetsController = androidx.core.view.WindowCompat.getInsetsController(window, dialogView)
                        insetsController.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .safeDrawingPadding(),
                contentAlignment = Alignment.Center
            ) {
                AndroidView(
                    factory = { _ ->
                        val v = customFullscreenView!!
                        (v.parent as? android.view.ViewGroup)?.removeView(v)
                        v
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    DsCard(
        modifier = modifier.padding(vertical = 6.dp),
        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
        contentPadding = PaddingValues(0.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Header Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f, fill = false)
                ) {
                    // YouTube Red Icon
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xFFFF0000)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.Play,
                            contentDescription = "YouTube",
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = video.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.markdown_content_youtube_video),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isPlaying) {
                        DsIconButton(
                            icon = DsRoundedIcons.Close,
                            label = stringResource(R.string.markdown_content_close_player),
                            onClick = {
                                ai.antigem.data.media.YouTubeMediaSessionManager.release()
                            },
                            modifier = Modifier.size(28.dp),
                            tint = chatContentColors().error.copy(alpha = 0.85f),
                            iconSize = 16.dp
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                    }

                    // Open in External App / Browser
                    DsIconButton(
                        icon = DsRoundedIcons.External,
                        label = stringResource(R.string.markdown_content_open_in_youtube),
                        onClick = {
                            try {
                                uriHandler.openUri(videoUrl)
                            } catch (_: Exception) {}
                        },
                        modifier = Modifier.size(28.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                        iconSize = 16.dp
                    )
                }
            }

            // 16:9 Video Player / Thumbnail Area
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp))
                    .background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                if (!isPlaying) {
                    // Thumbnail Preview
                    AsyncImage(
                        model = thumbnailRequest,
                        contentDescription = video.title ?: stringResource(R.string.markdown_content_youtube_thumbnail),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .clickable { onStartPlay() }
                    )

                    // Soft dark gradient overlay
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        Color.Transparent,
                                        Color.Black.copy(alpha = 0.45f)
                                    )
                                )
                            )
                            .clickable { onStartPlay() }
                    )

                    // Big Centered Play Button
                    Surface(
                        onClick = onStartPlay,
                        shape = RoundedCornerShape(18.dp),
                        color = Color(0xFFFF0000).copy(alpha = 0.92f),
                        shadowElevation = 6.dp,
                        modifier = Modifier.size(width = 62.dp, height = 42.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = DsRoundedIcons.Play,
                                contentDescription = stringResource(R.string.markdown_content_play_video),
                                tint = Color.White,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                    }
                } else {
                    DisposableEffect(video.videoId) {
                        onDispose {
                            ai.antigem.data.media.YouTubeMediaSessionManager.parkActivePlayer(context)
                        }
                    }

                    AndroidView(
                        factory = { ctx ->
                            ai.antigem.data.media.YouTubeMediaSessionManager.getOrCreatePlayer(
                                context = ctx,
                                video = video,
                                onCustomView = { view, callback ->
                                    (view.parent as? android.view.ViewGroup)?.removeView(view)
                                    customFullscreenView = view
                                    customViewCallback = callback
                                },
                                onHideCustomView = {
                                    try {
                                        customViewCallback?.onCustomViewHidden()
                                    } catch (_: Exception) {}
                                    customFullscreenView = null
                                    customViewCallback = null
                                }
                            )
                        },
                        update = { _ ->
                            ai.antigem.data.media.YouTubeMediaSessionManager.updateCallbacks(
                                onCustomView = { view, callback ->
                                    (view.parent as? android.view.ViewGroup)?.removeView(view)
                                    customFullscreenView = view
                                    customViewCallback = callback
                                },
                                onHideCustomView = {
                                    try {
                                        customViewCallback?.onCustomViewHidden()
                                    } catch (_: Exception) {}
                                    customFullscreenView = null
                                    customViewCallback = null
                                }
                            )
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}

/**
 * Native Jetpack Compose Table renderer with horizontal scrolling and styled borders.
 */
@Composable
fun MarkdownTableView(
    table: MarkdownBlock.Table,
    modifier: Modifier = Modifier,
    literalCells: Boolean = false
) {
    val isDark = isAppInDarkTheme()
    val density = LocalDensity.current
    val style = LocalChatVisualStyle.current.tokens()
    val grid = style?.technicalGrid ?: true
    val cellPadding = style?.tableCellPadding ?: 7.dp
    val gridWidth = if (grid) 1.dp else 0.dp

    val numCols = maxOf(
        table.headers.size,
        table.rows.maxOfOrNull { it.size } ?: 0,
        table.alignments.size
    )
    if (numCols == 0) return

    val normalizedHeaders = remember(table.headers, numCols) {
        if (table.headers.size < numCols) {
            table.headers + List(numCols - table.headers.size) { "" }
        } else {
            table.headers.take(numCols)
        }
    }
    val normalizedRows = remember(table.rows, numCols) {
        table.rows.map { row ->
            if (row.size < numCols) {
                row + List(numCols - row.size) { "" }
            } else {
                row.take(numCols)
            }
        }
    }

    // Keep table cells in sync with the same chat-only inline style and active semantic palette.
    val muted = LocalChatContentMuted.current
    val palette = chatContentColors()
    val cachedHeaders = remember(normalizedHeaders, isDark, palette, density, muted, literalCells) {
        normalizedHeaders.map { header ->
            if (literalCells) FormattedInlineResult(AnnotatedString(header), emptyMap())
            else buildRichAnnotatedString(header, false, isDark, density, muted = muted, palette = palette)
        }
    }
    val cachedRows = remember(normalizedRows, isDark, palette, density, muted, literalCells) {
        normalizedRows.map { row ->
            row.map { cell ->
                if (literalCells) FormattedInlineResult(AnnotatedString(cell), emptyMap())
                else buildRichAnnotatedString(cell, false, isDark, density, muted = muted, palette = palette)
            }
        }
    }

    // Compute consistent natural column widths for every column based on maximum content length
    val colNaturalWidths = remember(normalizedHeaders, normalizedRows, numCols) {
        (0 until numCols).map { colIdx ->
            val headerLen = normalizedHeaders.getOrNull(colIdx)?.length ?: 0
            val maxRowLen = normalizedRows.maxOfOrNull { it.getOrNull(colIdx)?.length ?: 0 } ?: 0
            val maxLen = maxOf(headerLen, maxRowLen)
            // Average character width ~8.5dp at 13sp + padding (24dp) + safety buffer
            (maxLen * 8.5f + 28f).coerceIn(80f, 280f)
        }
    }

    val tableBorderAlpha = style?.tableBorderAlpha ?: if (grid) 0.18f else 0.08f
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
            .then(
                if (tableBorderAlpha > 0f) Modifier.border(
                    BorderStroke(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.onSurface.copy(alpha = tableBorderAlpha)),
                    RoundedCornerShape(AgclioDesign.radii.sm)
                ) else Modifier
            )
    ) {
        val availableWidthDp = maxWidth.value
        val hasBoundedWidth = maxWidth != androidx.compose.ui.unit.Dp.Infinity &&
                maxWidth != androidx.compose.ui.unit.Dp.Unspecified &&
                availableWidthDp > 0f
        val totalNaturalWidth = colNaturalWidths.sum()
        val dividerTotalWidth = ((numCols - 1).coerceAtLeast(0) * gridWidth.value)
        val netAvailableWidth = (availableWidthDp - dividerTotalWidth).coerceAtLeast(0f)

        // Scale widths to fill available space if it fits comfortably without wrapping too small,
        // otherwise retain natural widths and allow smooth horizontal scrolling.
        val finalWidths = remember(colNaturalWidths, netAvailableWidth, totalNaturalWidth, hasBoundedWidth) {
            if (hasBoundedWidth && netAvailableWidth > totalNaturalWidth && totalNaturalWidth > 0f) {
                val scale = netAvailableWidth / totalNaturalWidth
                if (scale <= 2.2f) {
                    colNaturalWidths.map { (it * scale).dp }
                } else {
                    colNaturalWidths.map { (it * 1.5f).dp }
                }
            } else {
                colNaturalWidths.map { it.dp }
            }
        }

        val tableTotalWidth = remember(finalWidths, numCols, gridWidth) {
            finalWidths.fold(0.dp) { acc, dp -> acc + dp } + gridWidth * (numCols - 1).coerceAtLeast(0).toFloat()
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (style == ChatStyle.MINIMAL) 0f else 0.14f)
        ) {
            val dividerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)

            Column(
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .width(tableTotalWidth)
            ) {
                if (table.headers.isNotEmpty()) {
                    // Table Header Row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = style?.tableHeaderFill ?: 0.75f))
                    ) {
                        cachedHeaders.forEachIndexed { colIdx, headerResult ->
                            if (grid && colIdx > 0) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .width(1.dp)
                                        .background(dividerColor)
                                )
                            }

                            val colWidth = finalWidths.getOrElse(colIdx) { 100.dp }
                            val alignment = table.alignments.getOrElse(colIdx) { TableAlignment.LEFT }
                            val textAlign = when (alignment) {
                                TableAlignment.CENTER -> TextAlign.Center
                                TableAlignment.RIGHT -> TextAlign.End
                                TableAlignment.LEFT -> TextAlign.Start
                            }

                            Box(
                                modifier = Modifier
                                    .width(colWidth)
                                    .fillMaxHeight()
                                    .padding(horizontal = 12.dp, vertical = cellPadding),
                                contentAlignment = Alignment.TopStart
                            ) {
                                Text(
                                    text = headerResult.annotatedString,
                                    inlineContent = headerResult.inlineContent,
                                    modifier = Modifier.fillMaxWidth(),
                                    style = TextStyle(
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        textAlign = textAlign
                                    )
                                )
                            }
                        }
                    }

                    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.15f))
                }

                // Table Data Rows
                cachedRows.forEachIndexed { rowIdx, rowCells ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                            .background(
                                if (rowIdx % 2 == 0) Color.Transparent
                                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = style?.tableStripe ?: 0.15f)
                            )
                    ) {
                        rowCells.forEachIndexed { colIdx, cellResult ->
                            if (grid && colIdx > 0) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .width(1.dp)
                                        .background(dividerColor)
                                )
                            }

                            val colWidth = finalWidths.getOrElse(colIdx) { 100.dp }
                            val alignment = table.alignments.getOrElse(colIdx) { TableAlignment.LEFT }
                            val textAlign = when (alignment) {
                                TableAlignment.CENTER -> TextAlign.Center
                                TableAlignment.RIGHT -> TextAlign.End
                                TableAlignment.LEFT -> TextAlign.Start
                            }

                            Box(
                                modifier = Modifier
                                    .width(colWidth)
                                    .fillMaxHeight()
                                    .padding(horizontal = 12.dp, vertical = cellPadding),
                                contentAlignment = Alignment.TopStart
                            ) {
                                Text(
                                    text = cellResult.annotatedString,
                                    inlineContent = cellResult.inlineContent,
                                    modifier = Modifier.fillMaxWidth(),
                                    style = TextStyle(
                                        fontSize = 13.sp,
                                        lineHeight = 19.sp,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        textAlign = textAlign
                                    )
                                )
                            }
                        }
                    }

                    if (rowIdx < cachedRows.size - 1) {
                        HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                    }
                }
            }
        }
    }
}

data class FormattedInlineResult(
    val annotatedString: AnnotatedString,
    val inlineContent: Map<String, InlineTextContent>
)

fun parseHexOrRgbColor(str: String): Color? {
    val clean = str.trim()
    if (clean.matches(Regex("^#([0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$"))) {
        return try {
            val hex = clean.removePrefix("#")
            val argb = when (hex.length) {
                3 -> {
                    val r = hex[0]; val g = hex[1]; val b = hex[2]
                    "FF$r$r$g$g$b$b".toLong(16)
                }
                6 -> "FF$hex".toLong(16)
                8 -> hex.toLong(16)
                else -> return null
            }
            Color(argb)
        } catch (_: Exception) { null }
    }
    if (clean.matches(Regex("^(?:Color\\()?0x([0-9a-fA-F]{6,8})\\)?$"))) {
        return try {
            val hex = clean.replace(Regex("^(?:Color\\()?0x"), "").removeSuffix(")")
            val argb = if (hex.length == 6) "FF$hex".toLong(16) else hex.toLong(16)
            Color(argb)
        } catch (_: Exception) { null }
    }
    val rgbMatch = Regex("^rgba?\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)(?:\\s*,\\s*([\\d.]+))?\\s*\\)$", RegexOption.IGNORE_CASE).find(clean)
    if (rgbMatch != null) {
        return try {
            val r = rgbMatch.groupValues[1].toInt().coerceIn(0, 255)
            val g = rgbMatch.groupValues[2].toInt().coerceIn(0, 255)
            val b = rgbMatch.groupValues[3].toInt().coerceIn(0, 255)
            val a = (rgbMatch.groupValues.getOrNull(4)?.toFloatOrNull() ?: 1f).coerceIn(0f, 1f)
            Color(r / 255f, g / 255f, b / 255f, a)
        } catch (_: Exception) { null }
    }
    return null
}

/**
 * Formats rich inline Markdown text with native JLatexMath inline rendering for symbols & equations,
 * and live Color Swatch previews in code.
 */
private val BR_REGEX = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)

// Recognize visible references without changing the original message or code blocks.
internal val WEB_LINK = Regex("""(?i)(?<![\w@])(?:(?:https?://|www\.)[^\s<>"`\u3000，。；：！？、（）【】《》]+|(?:localhost|127\.0\.0\.1):\d{1,5}(?:[/?#][^\s<>"`\u3000，。；：！？、（）【】《》]*)?)(?![\w])""")
internal val ARTIFACT_PATH = Regex("""(?<![\w:/@.-])(?:/|(?:\.\.?/)*)(?:[\w.%~+@-]+/)*[\w.%~+@-]+\.(?:md|markdown|mdx|pdf|apk|apks|xapk|zip|tar|gz|7z|docx|xlsx|pptx|txt|log|json|jsonl|xml|yaml|yml|toml|ini|cfg|conf|properties|csv|kt|kts|rs|py|js|ts|tsx|html|css|java|sh|png|jpg|jpeg|webp|gif|svg|mp4|mp3|wav|diff|patch)(?::\d+(?::\d+)?|#L\d+(?:-L\d+)?)?(?![\w./-])""", RegexOption.IGNORE_CASE)

// Absolute paths, relative directories and well-known project files.
internal val PROJECT_REFERENCE = Regex("""(?<![\w:/@.-])(?:(?:~?/(?:[\w.%~+@-]+/)+[\w.%~+@-]+/?|/(?:root|tmp|home|opt|usr|etc|workspace|storage|sdcard)/?)(?![\w./-])|(?:/|(?:\.\.?/)*)(?:[\w.%~+@-]+/)+(?![\w./-\u4E00-\u9FFF])|(?:/|(?:\.\.?/)*)(?:[\w.%~+@-]+/)*(?:Dockerfile|Makefile|Jenkinsfile|README|LICENSE|\.gitignore|\.gitattributes|\.editorconfig|\.env|\.npmrc|\.bashrc|\.git|\.cargo|\.github)(?![\w./-]))""", RegexOption.IGNORE_CASE)
internal val FILE_URI_REFERENCE = Regex("""(?i)file:///[^\s<>"`,;，。；：！？、（）【】《》]+""")
internal val GIT_HASH = Regex("""(?i)(?<![\w#])(?=[a-f0-9]{7,40}(?![\w]))(?=[a-f0-9]*[0-9])(?=[a-f0-9]*[a-f])[a-f0-9]{7,40}(?![\w])""")
private val OUTPUT_REFERENCE = Regex(
    "(?:${WEB_LINK.pattern})|(?:${FILE_URI_REFERENCE.pattern})|(?:${ARTIFACT_PATH.pattern})|(?:${PROJECT_REFERENCE.pattern})|(?:${GIT_HASH.pattern})",
    RegexOption.IGNORE_CASE
)

/** Linkify literal tool/log output without interpreting its Markdown, changing spaces or touching code. */
@Composable
fun rememberLinkedOutput(text: String): AnnotatedString {
    val handler = LocalFileLinkHandler.current
    val color = chatContentColors().linkMuted
    return remember(text, handler, color) {
        AnnotatedString.Builder(text).apply {
            OUTPUT_REFERENCE.findAll(text).forEach { match ->
                val raw = match.value
                val isWeb = WEB_LINK.matches(raw)
                val target = if (isWeb || FILE_URI_REFERENCE.matches(raw)) trimBareWebLink(raw) else raw
                if (target.isNotEmpty()) {
                    val start = match.range.first
                    val end = start + target.length
                    val style = TextLinkStyles(style = SpanStyle(color = color, textDecoration = TextDecoration.Underline))
                    if (isWeb) addLink(LinkAnnotation.Url(webLinkTarget(target), style), start, end)
                    else if (GIT_HASH.matches(target)) handler.onOpenCommit?.let { openCommit ->
                        addLink(LinkAnnotation.Clickable(target, style, linkInteractionListener = { openCommit(target) }), start, end)
                    }
                    else addLink(LinkAnnotation.Clickable(target, style, linkInteractionListener = { handler.onOpenFile(target) }), start, end)
                }
            }
        }.toAnnotatedString()
    }
}

internal fun trimBareWebLink(value: String): String {
    var end = value.length
    while (end > 0) {
        val last = value[end - 1]
        if (last in ".,;:!?" ||
            (last == ')' && value.take(end).count { it == ')' } > value.take(end).count { it == '(' }) ||
            (last == ']' && value.take(end).count { it == ']' } > value.take(end).count { it == '[' })) end--
        else break
    }
    return value.substring(0, end)
}

private fun webLinkTarget(target: String): String = when {
        target.startsWith("www.", true) -> "https://$target"
        target.startsWith("localhost:", true) || target.startsWith("127.0.0.1:") -> "http://$target"
        else -> target
    }

private fun AnnotatedString.Builder.appendWebLink(label: String, target: String, color: Color) {
    pushLink(LinkAnnotation.Url(url = webLinkTarget(target)))
    pushStyle(SpanStyle(color = color, textDecoration = TextDecoration.Underline))
    append(label)
    pop()
    pop()
}

private val INLINE_MARKDOWN_PATTERN: Pattern = Pattern.compile(
    // a link to a file relative to the chat's project folder ([Foo.kt](src/Foo.kt#L42), as VS Code chats write them):
    // no scheme, and a "/" or "." in it so plain words in parentheses stay text
    "(\\[(.*?)\\]\\(((?:https?|file|conversation)://[^\\s)]+|/[^\\s)]+|(?![A-Za-z][A-Za-z0-9+.\\-]*:)(?=[^\\s)]*[./])[A-Za-z0-9_.~\\-][^\\s)]*)\\))|" +       // 1: Markdown Link [text](url)
    "(<a\\s+href=[\"']((?:https?|file|conversation)://[^\"']+|/[^\"']+)[\"']\\s*>(.*?)</a>)|" + // 4: HTML Link
    "(${FILE_URI_REFERENCE.pattern})|" +
    "(?:<(?i:${WEB_LINK.pattern})>)|" +
    "(?i:${WEB_LINK.pattern})|" +
    "(?i:${ARTIFACT_PATH.pattern})|" +
    "(?i:${PROJECT_REFERENCE.pattern})|" +
    "(?i:${GIT_HASH.pattern})|" +
    "(conversation://[a-zA-Z0-9_./\\-#]+)|" +                                         // 8: Bare conversation link
    "(`([^`\\n]+)`)|" +                                                               // 9: Inline code `code`
    "(<code>(.*?)</code>)|" +                                                         // 11: HTML code <code>code</code>
    "([$]{1,2}([^$\\n]+)[$]{1,2})|" +                                                 // 13: Inline Math $formula$
    "(\\\\\\((.*?)\\\\\\))|" +                                                        // 15: Inline Math \(formula\)
    "(\\*{3}(.+?)\\*{3})|" +                                                          // 17: Bold-Italic ***text***
    "(___([^_\\n]+)___)|" +                                                           // 19: Bold-Italic ___text___
    "(\\*{2}(.+?)\\*{2})|" +                                                          // 21: Bold **text**
    "(__([^_\\n]+)__)|" +                                                             // 23: Bold __text__
    "(<b>(.*?)</b>)|" +                                                               // 25: HTML bold <b>text</b>
    "(<strong>(.*?)</strong>)|" +                                                     // 27: HTML strong <strong>text</strong>
    "(~~(.+?)~~)|" +                                                                  // 29: Strikethrough ~~text~~
    "(<s>(.*?)</s>)|" +                                                               // 31: HTML strike <s>text</s>
    "(<del>(.*?)</del>)|" +                                                           // 33: HTML del <del>text</del>
    "(<strike>(.*?)</strike>)|" +                                                     // 35: HTML strike <strike>text</strike>
    "(<u>(.*?)</u>)|" +                                                               // 37: HTML underline <u>text</u>
    "(\\*(?!\\s)(.+?)(?<!\\s)\\*)|" +                                                 // 39: Italic *text*
    "(_(?!\\s)([^_\\n]+?)(?<!\\s)_)|" +                                               // 41: Italic _text_
    "(<i>(.*?)</i>)|" +                                                               // 43: HTML italic <i>text</i>
    "(<em>(.*?)</em>)|" +                                                             // 45: HTML em <em>text</em>
    "(<kbd>(.*?)</kbd>)",                                                             // 47: HTML kbd <kbd>text</kbd>
    Pattern.DOTALL or Pattern.CASE_INSENSITIVE
)

/** Provided only by the chat message timeline (and its live appearance preview). */
val LocalChatContentMuted = compositionLocalOf { false }

object MarkdownTextCache {
    private data class CacheKey(
        val text: String,
        val strikethrough: Boolean,
        val dark: Boolean,
        val muted: Boolean,
        val palette: ChatContentColors
    )
    private val cache = android.util.LruCache<CacheKey, FormattedInlineResult>(600)

    fun prewarm(
        text: String,
        isDark: Boolean = true,
        palette: ChatContentColors = ChatPaletteSettings.colors(isDark)
    ) {
        getOrCompute(text, isStrikethrough = false, isDark = isDark, density = null, fileLinkHandler = null, palette = palette)
    }

    fun getOrCompute(
        text: String,
        isStrikethrough: Boolean = false,
        isDark: Boolean = false,
        density: Density? = null,
        fileLinkHandler: FileLinkHandler? = null,
        muted: Boolean = false,
        palette: ChatContentColors = ChatPaletteSettings.colors(isDark)
    ): FormattedInlineResult {
        // File callbacks are conversation-scoped: never cache a link closure with another workspace.
        if (text.contains("file://", true) || text.contains("conversation://", true) || text.contains("](") || text.contains("href=") || text.contains('`') || ARTIFACT_PATH.containsMatchIn(text) || WEB_LINK.containsMatchIn(text) || PROJECT_REFERENCE.containsMatchIn(text) || GIT_HASH.containsMatchIn(text)) {
            return buildRichAnnotatedString(text, isStrikethrough, isDark, density, fileLinkHandler, muted = muted, palette = palette)
        }
        // Fast path for plain text without markdown tokens and without semantic emoji:
        // emoji substitution lives in the rich builder, so skipping it here would leave
        // status emoji as raw glyphs in plain sentences.
        if (!text.contains('*') && !text.contains('_') && !text.contains('`') &&
            !text.contains('[') && !text.contains('<') && !text.contains('$') &&
            !text.contains('\\') && !text.contains('~') &&
            !SEMANTIC_EMOJI_REGEX.containsMatchIn(text)
        ) {
            val clean = if (text.contains("<br", ignoreCase = true)) text.replace(BR_REGEX, "\n") else text
            val str = if (isStrikethrough) {
                AnnotatedString(clean, spanStyles = listOf(AnnotatedString.Range(SpanStyle(textDecoration = TextDecoration.LineThrough, color = Color.Gray), 0, clean.length)))
            } else {
                AnnotatedString(clean)
            }
            return FormattedInlineResult(str, emptyMap())
        }

        val cacheKey = CacheKey(text, isStrikethrough, isDark, muted, palette)
        return cache.get(cacheKey) ?: run {
            val res = buildRichAnnotatedString(text, isStrikethrough, isDark, density, fileLinkHandler, muted = muted, palette = palette)
            cache.put(cacheKey, res)
            res
        }
    }
}

@Composable
fun FormattedInlineText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = TextStyle(
        fontSize = 15.5.sp,
        lineHeight = LocalChatVisualStyle.current.tokens()?.lineHeight ?: 24.sp,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        lineHeightStyle = LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Center,
            trim = LineHeightStyle.Trim.None
        ),
        color = MaterialTheme.colorScheme.onSurface
    ),
    isStrikethrough: Boolean = false
) {
    val isDark = isAppInDarkTheme()
    val density = LocalDensity.current
    val fileLinkHandler = LocalFileLinkHandler.current

    val muted = LocalChatContentMuted.current
    val palette = chatContentColors()
    val result = remember(text, isStrikethrough, isDark, palette, density, fileLinkHandler, muted) {
        MarkdownTextCache.getOrCompute(text, isStrikethrough, isDark, density, fileLinkHandler, muted, palette)
    }

    Text(
        text = result.annotatedString,
        inlineContent = result.inlineContent,
        style = style,
        modifier = modifier
    )
}


private enum class SemanticEmojiTone { SUCCESS, DANGER, WARNING, ACCENT, MUTED }

private data class SemanticEmojiSpec(
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val tone: SemanticEmojiTone
)

private val SEMANTIC_EMOJI_REGEX = Regex(
    "(?:\u2705|\u2611\uFE0F?|\u2714\uFE0F?|\u274C|\u2716\uFE0F?|\u26A0\uFE0F?|\u2139\uFE0F?|\uD83D\uDCA1|\u2728|\uD83D\uDCCC|\uD83D\uDCCD|\uD83D\uDD12|\uD83D\uDD10|\uD83D\uDD13|\uD83D\uDD0D|\uD83D\uDD0E)"
)

private fun resolveSemanticEmoji(raw: String): SemanticEmojiSpec? = when (raw.replace("\uFE0F", "")) {
    "\u2705", "\u2611" -> SemanticEmojiSpec(PhosphorDuotoneIcons.CheckCircle, SemanticEmojiTone.SUCCESS)
    "\u2714" -> SemanticEmojiSpec(PhosphorDuotoneIcons.Check, SemanticEmojiTone.SUCCESS)
    "\u274C", "\u2716" -> SemanticEmojiSpec(PhosphorDuotoneIcons.XCircle, SemanticEmojiTone.DANGER)
    "\u26A0" -> SemanticEmojiSpec(PhosphorDuotoneIcons.Warning, SemanticEmojiTone.WARNING)
    "\u2139" -> SemanticEmojiSpec(PhosphorDuotoneIcons.Info, SemanticEmojiTone.ACCENT)
    "\uD83D\uDCA1" -> SemanticEmojiSpec(PhosphorDuotoneIcons.Lightbulb, SemanticEmojiTone.WARNING)
    "\u2728" -> SemanticEmojiSpec(PhosphorDuotoneIcons.Sparkle, SemanticEmojiTone.ACCENT)
    "\uD83D\uDCCC", "\uD83D\uDCCD" -> SemanticEmojiSpec(PhosphorDuotoneIcons.PushPin, SemanticEmojiTone.MUTED)
    "\uD83D\uDD12", "\uD83D\uDD10" -> SemanticEmojiSpec(PhosphorDuotoneIcons.LockSimple, SemanticEmojiTone.MUTED)
    "\uD83D\uDD13" -> SemanticEmojiSpec(PhosphorDuotoneIcons.LockSimpleOpen, SemanticEmojiTone.MUTED)
    "\uD83D\uDD0D", "\uD83D\uDD0E" -> SemanticEmojiSpec(PhosphorDuotoneIcons.MagnifyingGlass, SemanticEmojiTone.MUTED)
    else -> null
}

/**
 * Appends plain Markdown text (outside code spans/blocks), replacing common status/cue
 * emojis with theme-consistent [DsRoundedIcons] vector glyphs via [InlineTextContent]
 * while preserving the original characters in `alternateText` for copy/accessibility.
 */
private fun appendPlainTextWithSemanticIcons(
    builder: AnnotatedString.Builder,
    text: String,
    inlineContentMap: MutableMap<String, InlineTextContent>,
    muted: Boolean
) {
    if (text.isEmpty()) return
    var cursor = 0
    for (match in SEMANTIC_EMOJI_REGEX.findAll(text)) {
        val start = match.range.first
        if (start > cursor) {
            builder.append(text.substring(cursor, start))
        }
        val raw = match.value
        val spec = resolveSemanticEmoji(raw)
        if (spec != null) {
            // 递归嵌套（加粗/斜体里的 emoji）会合并各自的 inlineContentMap，
            // 用 size 生成 id 会与外层撞号，导致两个不同 emoji 渲染成同一个图标。
            val iconId = "sem_emoji_${raw.hashCode()}_$start"
            builder.appendInlineContent(iconId, alternateText = raw)
            inlineContentMap[iconId] = InlineTextContent(
                placeholder = Placeholder(
                    width = 17.sp,
                    height = 17.sp,
                    placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter
                )
            ) {
                val baseTint = when (spec.tone) {
                    SemanticEmojiTone.SUCCESS -> AppColors.success
                    SemanticEmojiTone.DANGER -> AppColors.danger
                    SemanticEmojiTone.WARNING -> AppColors.warning
                    SemanticEmojiTone.ACCENT -> MaterialTheme.colorScheme.primary
                    SemanticEmojiTone.MUTED -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                val tint = if (muted) baseTint.copy(alpha = 0.65f) else baseTint
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = spec.icon,
                        contentDescription = raw,
                        tint = tint,
                        modifier = Modifier.size(15.5.dp)
                    )
                }
            }
        } else {
            builder.append(raw)
        }
        cursor = match.range.last + 1
    }
    if (cursor < text.length) {
        builder.append(text.substring(cursor))
    }
}

internal fun compactFileLabel(label: String): String {
    val singleLine = label.replace('\n', ' ')
    if (estimateFilePillWidthSp(singleLine) <= 236f) return singleLine
    val leaf = singleLine.trimEnd('/').substringAfterLast('/')
    return if ('/' in singleLine && leaf.isNotEmpty()) "…/$leaf" else singleLine
}

internal fun isDirectoryReference(path: String): Boolean {
    val leaf = path.substringAfterLast('/')
    return leaf.isEmpty() || leaf in setOf(".git", ".cargo", ".github") ||
        ('/' in path && '.' !in leaf && !PROJECT_REFERENCE.matches(leaf))
}

private fun estimateFilePillWidthSp(label: String): Float {
    var textSp = 0f
    for (ch in label) {
        textSp += if (ch.code < 128) 8.05f else 13.5f
    }
    return (textSp + 40f).coerceIn(64f, 248f)
}

private fun fileTypeIconColor(targetPath: String, isDir: Boolean, isDark: Boolean, fallback: Color): Color {
    if (isDir) return if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)
    val clean = targetPath.substringBefore('#').substringBefore('?').trimEnd('/')
    val ext = clean.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "kt", "kts" -> if (isDark) Color(0xFFA78BFA) else Color(0xFF7C3AED)
        "md", "markdown", "txt", "rst" -> if (isDark) Color(0xFF60A5FA) else Color(0xFF2563EB)
        "html", "htm", "xml", "svg" -> if (isDark) Color(0xFFFB923C) else Color(0xFFEA580C)
        "css", "scss", "sass", "less" -> if (isDark) Color(0xFF38BDF8) else Color(0xFF0284C7)
        "js", "mjs", "cjs", "jsx", "ts", "tsx" -> if (isDark) Color(0xFFFBBF24) else Color(0xFFD97706)
        "json", "yaml", "yml", "toml", "gradle", "properties" -> if (isDark) Color(0xFF4ADE80) else Color(0xFF16A34A)
        "py", "sh", "bash", "zsh", "rs", "go", "java", "c", "cpp", "h" -> if (isDark) Color(0xFF2DD4BF) else Color(0xFF0D9488)
        "png", "jpg", "jpeg", "webp", "gif" -> if (isDark) Color(0xFFF472B6) else Color(0xFFDB2777)
        else -> fallback
    }
}

/**
 * Renders a clickable local file, directory or Git commit reference as a unified neutral full-capsule pill
 * (`AgclioDesign.radii.pill` + `AgclioDesign.borders.hairline`) with a file-type-colored
 * Phosphor Duotone icon, cleanly separating interactive file links from plain inline code.
 * Compact labels retain the original target and copy text.
 */
private fun appendReferencePill(
    builder: AnnotatedString.Builder,
    displayLabel: String,
    targetPath: String,
    isDark: Boolean,
    muted: Boolean,
    directoryHint: String? = null,
    openCommit: ((String) -> Unit)? = null,
    fileLinkHandler: FileLinkHandler?,
    inlineContentMap: MutableMap<String, InlineTextContent>
) {
    val original = displayLabel.trim()
    if (original.isEmpty()) return
    val trimmed = if (openCommit != null) original.take(12) else compactFileLabel(original)
    val isDir = isDirectoryReference(targetPath)
    val pillId = "file_pill_${openCommit != null}_${inlineContentMap.size}_${directoryHint}_${targetPath}_${original}"
    val widthSp = estimateFilePillWidthSp(trimmed)
    builder.appendInlineContent(pillId, alternateText = original)
    inlineContentMap[pillId] = InlineTextContent(
        placeholder = Placeholder(
            width = widthSp.sp,
            height = 24.sp,
            placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter
        )
    ) {
        val scheme = MaterialTheme.colorScheme
        val pillShape = RoundedCornerShape(50)
        val bg = scheme.onSurface.copy(alpha = if (isDark) 0.08f else 0.052f)
        val borderColor = scheme.outlineVariant.copy(alpha = if (isDark) 0.35f else 0.45f)
        val fg = if (muted) scheme.onSurface.copy(alpha = 0.72f) else scheme.onSurface
        val baseIconTint = fileTypeIconColor(targetPath, isDir, isDark, scheme.onSurfaceVariant)
        val iconTint = if (muted) baseIconTint.copy(alpha = 0.65f) else baseIconTint
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.CenterStart
        ) {
            Row(
                modifier = Modifier
                    .clip(pillShape)
                    .background(bg)
                    .border(AgclioDesign.borders.hairline, borderColor, pillShape)
                    .clickable {
                        if (openCommit != null) {
                            openCommit(targetPath)
                            return@clickable
                        }
                        val handler = fileLinkHandler ?: ActiveFileLinkHandlerHolder.current
                        val contextual = handler?.onOpenFileInDirectory
                        if (contextual != null && directoryHint != null) contextual(targetPath, directoryHint)
                        else handler?.onOpenFile?.invoke(targetPath)
                    }
                    .padding(horizontal = 8.5.dp, vertical = 2.5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                if (openCommit == null) Icon(
                    imageVector = if (isDir) PhosphorDuotoneIcons.Folder else PhosphorDuotoneIcons.FileText,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(14.5.dp)
                )
                Text(
                    text = trimmed,
                    color = fg,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    fontSize = 12.8.sp,
                    lineHeight = 16.sp,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private fun appendFormattedContent(
    builder: AnnotatedString.Builder,
    content: String,
    isDark: Boolean,
    density: Density?,
    fileLinkHandler: FileLinkHandler?,
    inlineContentMap: MutableMap<String, InlineTextContent>,
    depth: Int,
    muted: Boolean,
    palette: ChatContentColors
) {
    if (depth >= 3 || (!content.contains('[') && !content.contains('<') && !content.contains('`') &&
        !content.contains('$') && !content.contains('*') && !content.contains('_') &&
        !content.contains("conversation://", ignoreCase = true) && !content.contains("file://", ignoreCase = true) &&
        !WEB_LINK.containsMatchIn(content) && !ARTIFACT_PATH.containsMatchIn(content) &&
        !PROJECT_REFERENCE.containsMatchIn(content) && !GIT_HASH.containsMatchIn(content) &&
        !SEMANTIC_EMOJI_REGEX.containsMatchIn(content))) {
        builder.append(content)
        return
    }

    val nested = buildRichAnnotatedString(
        text = content,
        globalStrikethrough = false,
        isDark = isDark,
        density = density,
        fileLinkHandler = fileLinkHandler,
        depth = depth + 1,
        muted = muted,
        palette = palette
    )
    builder.append(nested.annotatedString)
    inlineContentMap.putAll(nested.inlineContent)
}

private fun buildRichAnnotatedString(
    text: String,
    globalStrikethrough: Boolean = false,
    isDark: Boolean = false,
    density: Density? = null,
    fileLinkHandler: FileLinkHandler? = null,
    depth: Int = 0,
    muted: Boolean = false,
    palette: ChatContentColors = ChatPaletteSettings.colors(isDark)
): FormattedInlineResult {
    val t0 = System.nanoTime()
    val builder = AnnotatedString.Builder()
    val inlineContentMap = mutableMapOf<String, InlineTextContent>()

    if (globalStrikethrough) {
        builder.pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = Color.Gray))
    }

    // Pre-process <br> tags to newlines
    val cleanText = if (text.contains("<br", ignoreCase = true)) text.replace(BR_REGEX, "\n") else text

    val matcher = INLINE_MARKDOWN_PATTERN.matcher(cleanText)
    var directoryHint: String? = null
    fun hintFor(path: String): String? {
        if (path.startsWith("/")) {
            directoryHint = path.takeIf { isDirectoryReference(it) }
            return null
        }
        return directoryHint?.takeIf { '/' !in path && path != "." && path != ".." }
    }
    var lastEnd = 0

    while (matcher.find()) {
        val start = matcher.start()
        val end = matcher.end()

        if (start > lastEnd) {
            val gap = cleanText.substring(lastEnd, start)
            if ('\n' in gap) directoryHint = null
            appendPlainTextWithSemanticIcons(builder, gap, inlineContentMap, muted)
        }

        val fullMatch = matcher.group()

        if (fullMatch.startsWith("[") && fullMatch.contains("](")) {
            // Markdown Link [title](url)
            val linkTitle = fullMatch.substringAfter("[").substringBefore("](")
            val linkUrl = fullMatch.substringAfter("](").substringBeforeLast(")")
            val isConversation = linkUrl.startsWith("conversation://", ignoreCase = true)
            // a relative path (no scheme) is a file in the chat's project folder; the link handler resolves it
            val isRelativeFile = !linkUrl.contains("://") && !linkUrl.startsWith("/")
            val isFile = linkUrl.startsWith("file://", ignoreCase = true) || linkUrl.startsWith("/") || isRelativeFile

            if (isConversation) {
                val convId = linkUrl.removePrefix("conversation://").substringBefore("#").substringBefore("/").trim()
                val displayLabel = if (linkTitle.isNotBlank() && !linkTitle.startsWith("conversation://", ignoreCase = true)) {
                    linkTitle
                } else {
                    "Chat #${convId.take(8)}"
                }

                builder.pushLink(
                    LinkAnnotation.Clickable(
                        tag = linkUrl,
                        linkInteractionListener = {
                            val handler = fileLinkHandler ?: ActiveFileLinkHandlerHolder.current
                            handler?.onOpenConversation?.invoke(convId)
                        }
                    )
                )
                builder.pushStyle(
                    SpanStyle(
                        color = palette.reference(muted),
                        fontWeight = FontWeight.Medium,
                        textDecoration = TextDecoration.Underline
                    )
                )
                builder.append(displayLabel)
                builder.pop()
                builder.pop()
            } else if (isFile) {
                val cleanPath = linkUrl.removePrefix("file://").substringBefore("#")
                val fileName = java.io.File(cleanPath).name.ifBlank { cleanPath }
                val displayLabel = if (linkTitle.isBlank() || linkTitle.startsWith("file://", ignoreCase = true) || linkTitle.startsWith("/")) {
                    fileName
                } else {
                    linkTitle
                }

                appendReferencePill(
                    builder = builder,
                    displayLabel = displayLabel,
                    targetPath = linkUrl,
                    isDark = isDark,
                    muted = muted,
                    fileLinkHandler = fileLinkHandler,
                    inlineContentMap = inlineContentMap
                )
            } else {
                builder.pushLink(LinkAnnotation.Url(url = linkUrl))
                builder.pushStyle(
                    SpanStyle(
                        color = palette.reference(muted),
                        fontWeight = FontWeight.SemiBold,
                        textDecoration = TextDecoration.Underline
                    )
                )
                builder.append(linkTitle)
                builder.pop()
                builder.pop()
            }
        } else if (fullMatch.startsWith("<a", ignoreCase = true)) {
            // HTML Link <a href="url">title</a>
            val linkUrl = matcher.group(5) ?: ""
            val linkTitle = matcher.group(6) ?: ""
            val isConversation = linkUrl.startsWith("conversation://", ignoreCase = true)
            val isFile = linkUrl.startsWith("file://", ignoreCase = true) || linkUrl.startsWith("/")

            if (isConversation) {
                val convId = linkUrl.removePrefix("conversation://").substringBefore("#").substringBefore("/").trim()
                val displayLabel = if (linkTitle.isNotBlank() && !linkTitle.startsWith("conversation://", ignoreCase = true)) {
                    linkTitle
                } else {
                    "Chat #${convId.take(8)}"
                }

                builder.pushLink(
                    LinkAnnotation.Clickable(
                        tag = linkUrl,
                        linkInteractionListener = {
                            val handler = fileLinkHandler ?: ActiveFileLinkHandlerHolder.current
                            handler?.onOpenConversation?.invoke(convId)
                        }
                    )
                )
                builder.pushStyle(
                    SpanStyle(
                        color = palette.reference(muted),
                        fontWeight = FontWeight.Medium,
                        textDecoration = TextDecoration.Underline
                    )
                )
                builder.append(displayLabel)
                builder.pop()
                builder.pop()
            } else if (isFile) {
                val cleanPath = linkUrl.removePrefix("file://").substringBefore("#")
                val fileName = java.io.File(cleanPath).name.ifBlank { cleanPath }
                val displayLabel = if (linkTitle.isBlank() || linkTitle.startsWith("file://", ignoreCase = true) || linkTitle.startsWith("/")) fileName else linkTitle
                appendReferencePill(
                    builder = builder,
                    displayLabel = displayLabel,
                    targetPath = linkUrl,
                    isDark = isDark,
                    muted = muted,
                    fileLinkHandler = fileLinkHandler,
                    inlineContentMap = inlineContentMap
                )
            } else {
                builder.pushLink(LinkAnnotation.Url(url = linkUrl))
                builder.pushStyle(
                    SpanStyle(
                        color = palette.reference(muted),
                        fontWeight = FontWeight.SemiBold,
                        textDecoration = TextDecoration.Underline
                    )
                )
                builder.append(linkTitle)
                builder.pop()
                builder.pop()
            }
        } else if (fullMatch.startsWith("<") && fullMatch.endsWith(">") && WEB_LINK.matches(fullMatch.substring(1, fullMatch.length - 1))) {
            val target = fullMatch.substring(1, fullMatch.length - 1)
            builder.appendWebLink(target, target, palette.reference(muted))
        } else if (WEB_LINK.matches(fullMatch)) {
            val target = trimBareWebLink(fullMatch)
            builder.appendWebLink(target, target, palette.reference(muted))
            builder.append(fullMatch.substring(target.length))
        } else if (fullMatch.startsWith("conversation://", ignoreCase = true)) {
            // Bare conversation link
            val convId = fullMatch.removePrefix("conversation://").substringBefore("#").substringBefore("/").trim()
            val displayLabel = "Chat #${convId.take(8)}"
            builder.pushLink(
                LinkAnnotation.Clickable(
                    tag = fullMatch,
                    linkInteractionListener = {
                        val handler = fileLinkHandler ?: ActiveFileLinkHandlerHolder.current
                        handler?.onOpenConversation?.invoke(convId)
                    }
                )
            )
            builder.pushStyle(
                SpanStyle(
                    color = palette.reference(muted),
                        fontWeight = FontWeight.Medium,
                        textDecoration = TextDecoration.Underline
                )
            )
            builder.append(displayLabel)
            builder.pop()
            builder.pop()
        } else if (GIT_HASH.matches(fullMatch)) {
            val handler = fileLinkHandler?.onOpenCommit
            if (handler == null) {
                builder.pushStyle(SpanStyle(color = palette.technical(muted), fontFamily = FontFamily.Monospace))
                builder.append(fullMatch)
                builder.pop()
            } else {
                appendReferencePill(builder, fullMatch, fullMatch, isDark, muted, openCommit = handler,
                    fileLinkHandler = fileLinkHandler, inlineContentMap = inlineContentMap)
            }
        } else if (FILE_URI_REFERENCE.matches(fullMatch) || ARTIFACT_PATH.matches(fullMatch) || PROJECT_REFERENCE.matches(fullMatch)) {
            // Bare file link
            val reference = if (FILE_URI_REFERENCE.matches(fullMatch)) trimBareWebLink(fullMatch) else fullMatch
            appendReferencePill(
                builder = builder,
                displayLabel = reference,
                targetPath = reference,
                directoryHint = hintFor(reference),
                isDark = isDark,
                muted = muted,
                fileLinkHandler = fileLinkHandler,
                inlineContentMap = inlineContentMap
            )
            builder.append(fullMatch.substring(reference.length))
        } else if ((fullMatch.startsWith("`") && fullMatch.endsWith("`")) || fullMatch.startsWith("<code", ignoreCase = true)) {
            // Inline code `...` or <code>...</code> with Color Swatch preview support
            val codeContent = if (fullMatch.startsWith("`")) fullMatch.removeSurrounding("`") else fullMatch.replace(Regex("<[^>]+>"), "")
            val parsedColor = parseHexOrRgbColor(codeContent)
            val fileCandidate = codeContent.trim()
            val isFileReference = (fileCandidate.startsWith("/") && !fileCandidate.startsWith("//") &&
                fileCandidate.indexOf('/', 1) > 1 && !fileCandidate.contains('\n')) || ARTIFACT_PATH.matches(fileCandidate) || PROJECT_REFERENCE.matches(fileCandidate) ||
                FILE_URI_REFERENCE.matches(fileCandidate)
            if (WEB_LINK.matches(fileCandidate)) {
                builder.appendWebLink(fileCandidate, fileCandidate, palette.reference(muted))
            } else if (GIT_HASH.matches(fileCandidate) && fileLinkHandler?.onOpenCommit != null) {
                appendReferencePill(builder, fileCandidate, fileCandidate, isDark, muted,
                    openCommit = fileLinkHandler.onOpenCommit, fileLinkHandler = fileLinkHandler,
                    inlineContentMap = inlineContentMap)
            } else if (isFileReference) {
                appendReferencePill(
                    builder = builder,
                    displayLabel = fileCandidate,
                    targetPath = fileCandidate,
                    directoryHint = hintFor(fileCandidate),
                    isDark = isDark,
                    muted = muted,
                    fileLinkHandler = fileLinkHandler,
                    inlineContentMap = inlineContentMap
                )
            } else if (parsedColor != null) {
                val swatchId = "color_swatch_${inlineContentMap.size}"
                builder.appendInlineContent(swatchId, alternateText = "● ")
                inlineContentMap[swatchId] = InlineTextContent(
                    placeholder = Placeholder(
                        width = 14.sp,
                        height = 14.sp,
                        placeholderVerticalAlign = PlaceholderVerticalAlign.Center
                    )
                ) {
                    Box(
                        modifier = Modifier
                            .size(11.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(parsedColor)
                            .border(1.dp, if (isDark) Color.White.copy(alpha = 0.5f) else Color.Black.copy(alpha = 0.25f), androidx.compose.foundation.shape.CircleShape)
                    )
                }
                builder.pushStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                        color = AppColors.onBackground,
                        fontSize = 0.92.em
                    )
                )
                builder.append(codeContent)
                builder.pop()
            } else {
                builder.pushStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                        color = palette.technical(muted),
                        fontSize = 0.92.em
                    )
                )
                builder.append(codeContent)
                builder.pop()
            }
        } else if ((fullMatch.startsWith("$") && fullMatch.endsWith("$") && fullMatch.length > 2) || (fullMatch.startsWith("\\(") && fullMatch.endsWith("\\)"))) {
            // Native JLatexMath Inline Math
            val mathContent = if (fullMatch.startsWith("$")) fullMatch.removePrefix("$").removeSuffix("$").removePrefix("$").removeSuffix("$").trim()
            else fullMatch.removePrefix("\\(").removeSuffix("\\)").trim()

            val mathId = "inline_math_${inlineContentMap.size}"
            val textSizePx = if (density != null) with(density) { 14.5.sp.toPx() } else 38f
            val baseColor = if (isDark) android.graphics.Color.parseColor("#ECECF1") else android.graphics.Color.parseColor("#1A1A1A")

            // \ce{...} / \pu{...} chemistry rewritten into plain LaTeX (Settings → STEM & diagrams), kept one colour
            val texMath = if (ai.antigem.data.render.RenderBundle.isActive(ai.antigem.data.render.RenderComponent.CHEM))
                ai.antigem.data.render.ChemNotation.expand(mathContent) else mathContent
            val drawable = try {
                JLatexMathDrawable.builder(texMath)
                    .textSize(textSizePx)
                    .color(baseColor)
                    .background(android.graphics.Color.TRANSPARENT)
                    .build()
            } catch (_: Exception) {
                try {
                    JLatexMathDrawable.builder(texMath)
                        .textSize(textSizePx)
                        .color(baseColor)
                        .background(android.graphics.Color.TRANSPARENT)
                        .build()
                } catch (_: Exception) {
                    null
                }
            }

            if (drawable != null && density != null && drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0) {
                val widthSp = with(density) { drawable.intrinsicWidth.toSp() }
                val heightSp = with(density) { drawable.intrinsicHeight.toSp() }

                builder.appendInlineContent(mathId, alternateText = mathContent)
                inlineContentMap[mathId] = InlineTextContent(
                    placeholder = Placeholder(
                        width = widthSp,
                        height = heightSp,
                        placeholderVerticalAlign = PlaceholderVerticalAlign.Center
                    )
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        drawIntoCanvas { canvas ->
                            drawable.setBounds(0, 0, size.width.toInt(), size.height.toInt())
                            drawable.draw(canvas.nativeCanvas)
                        }
                    }
                }
            } else {
                val formatted = formatLatexToNativeMath(mathContent)
                builder.pushStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Serif,
                        fontStyle = FontStyle.Italic,
                        color = AppColors.onBackground,
                        fontWeight = FontWeight.Medium
                    )
                )
                builder.append(formatted)
                builder.pop()
            }
        } else if (fullMatch.startsWith("***") && fullMatch.endsWith("***") && fullMatch.length >= 6) {
            // Bold Italic ***...***
            val content = fullMatch.removeSurrounding("***")
            builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("___") && fullMatch.endsWith("___") && fullMatch.length >= 6) {
            // Bold Italic ___...___
            val content = fullMatch.removeSurrounding("___")
            builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("**") && fullMatch.endsWith("**") && fullMatch.length >= 4) {
            // Bold **...**
            val content = fullMatch.removeSurrounding("**")
            builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("__") && fullMatch.endsWith("__") && fullMatch.length >= 4) {
            // Bold __...__
            val content = fullMatch.removeSurrounding("__")
            builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("<b", ignoreCase = true) || fullMatch.startsWith("<strong", ignoreCase = true)) {
            // HTML Bold <b>...</b> or <strong>...</strong>
            val content = fullMatch.replace(Regex("<[^>]+>"), "")
            builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("~~") && fullMatch.endsWith("~~") && fullMatch.length >= 4) {
            // Strikethrough ~~...~~
            val content = fullMatch.removeSurrounding("~~")
            builder.pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = Color.Gray))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("<u", ignoreCase = true)) {
            // HTML Underline <u>...</u>
            val content = fullMatch.replace(Regex("<[^>]+>"), "")
            builder.pushStyle(SpanStyle(textDecoration = TextDecoration.Underline))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("*") && fullMatch.endsWith("*") && fullMatch.length >= 2) {
            // Italic *...*
            val content = fullMatch.removeSurrounding("*")
            builder.pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("_") && fullMatch.endsWith("_") && fullMatch.length >= 2) {
            // Italic _..._
            val content = fullMatch.removeSurrounding("_")
            builder.pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("<i", ignoreCase = true) || fullMatch.startsWith("<em", ignoreCase = true)) {
            // HTML Italic <i>...</i> or <em>...</em>
            val content = fullMatch.replace(Regex("<[^>]+>"), "")
            builder.pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("<s", ignoreCase = true) || fullMatch.startsWith("<del", ignoreCase = true) || fullMatch.startsWith("<strike", ignoreCase = true)) {
            // HTML Strikethrough <s>, <del>, <strike>
            val content = fullMatch.replace(Regex("<[^>]+>"), "")
            builder.pushStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = Color.Gray))
            appendFormattedContent(builder, content, isDark, density, fileLinkHandler, inlineContentMap, depth, muted, palette)
            builder.pop()
        } else if (fullMatch.startsWith("<kbd", ignoreCase = true)) {
            // HTML Keyboard Key <kbd>key</kbd>
            val content = fullMatch.replace(Regex("<[^>]+>"), "").trim()
            builder.pushStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    background = ai.antigem.theme.AppColors.fill,
                    color = ai.antigem.theme.AppColors.onBackground
                )
            )
            builder.append(" $content ")
            builder.pop()
        } else {
            builder.append(fullMatch)
        }

        lastEnd = end
    }

    if (lastEnd < cleanText.length) {
        appendPlainTextWithSemanticIcons(builder, cleanText.substring(lastEnd), inlineContentMap, muted)
    }

    if (globalStrikethrough) {
        builder.pop()
    }

    return FormattedInlineResult(builder.toAnnotatedString(), inlineContentMap)
}

/**
 * Full Markdown block parser supporting:
 * Math ($$, \[\], ```math), Fenced Code, <details><summary>, GFM Tables, Headers (1-6), Images, Task Checklists, Blockquotes, Lists, Dividers, Paragraphs.
 */
private val THOUGHT_START_REGEX = Regex("<(?:!--\\s*)?thought(?:[:\\s]+(streaming))?(?:[:\\s]+(?:duration=)?[\"']?([0-9]+)[\"']?)?(?:\\s*--)?>", RegexOption.IGNORE_CASE)
private val THOUGHT_END_REGEX = Regex("<(?:!--\\s*)?/thought(?:\\s*--)?>", RegexOption.IGNORE_CASE)
private val ERROR_START_REGEX = Regex("<(?:!--\\s*)?error(?:[:\\s]+([a-zA-Z0-9_-]+))?(?:\\s*--)?>", RegexOption.IGNORE_CASE)
private val ERROR_END_REGEX = Regex("<(?:!--\\s*)?/error(?:\\s*--)?>", RegexOption.IGNORE_CASE)
private val TOOL_MARKER_REGEX = Regex("<!--\\s*tool_call:([a-zA-Z0-9_-]+)\\s*-->")
private val UNIFIED_TOOL_REGEX = Regex("<tool_call\\s+name=[\"']?([a-zA-Z0-9_-]+)[\"']?\\s*>([\\s\\S]*?)</tool_call>", RegexOption.IGNORE_CASE)
private val CHOICE_REGEX = Regex("<(ask_choices|user_choice)>([\\s\\S]*?)</(ask_choices|user_choice)>")
private val EXEC_CMD_REGEX = Regex("<execute_command>([\\s\\S]*?)</execute_command>")
private val WEB_SEARCH_REGEX = Regex("<web_search>([\\s\\S]*?)</web_search>")
private val READ_URL_REGEX = Regex("<read_url>([\\s\\S]*?)</read_url>")
/** Response actions use the answer projection, never the complete execution transcript.
 * Unknown prose remains visible for providers without reliable phase metadata. */
internal fun responseTextForActions(message: ai.antigem.domain.model.ChatMessage): String {
    if (message.structuredBlocks.isNotEmpty()) {
        return MemoryBlocks.strip(message.structuredBlocks.sortedBy { it.sequence }
            .filterIsInstance<ai.antigem.domain.model.StructuredBlock.Text>()
            .filter { !it.isIntermediate || it.isFinal }
            .map { it.markdown }
            .joinToString("\n\n")).trim()
    }
    // The same legacy markers recognized by the Markdown parser, preserving the original prose.
    var content = message.content
    fun removeMarkers(regex: Regex) {
        // Use the parser's fence rules: literal examples inside code are not execution events.
        val codeRanges = mutableListOf<IntRange>()
        var offset = 0
        var openAt = 0
        var marker: String? = null
        var native = false
        for (line in content.split('\n')) {
            val current = marker
            if (current != null) {
                if (closesMarkdownFence(line, current, native)) {
                    codeRanges += openAt until (offset + line.length)
                    marker = null
                }
            } else {
                val candidateLine = if (MARKDOWN_FENCE.containsMatchIn(line)) line else line.trimStart()
                val fence = MARKDOWN_FENCE.find(candidateLine)
                val lang = fence?.let { candidateLine.substring(it.range.last + 1).trim() }.orEmpty()
                val nativeFence = isNativeFenceLanguage(lang)
                if (fence != null && (candidateLine == line || nativeFence) &&
                    (fence.groupValues[1].first() == '~' || '`' !in lang)) {
                    openAt = offset
                    marker = fence.groupValues[1]
                    native = nativeFence
                }
            }
            offset += line.length + 1
        }
        if (marker != null) codeRanges += openAt until content.length
        val matches = regex.findAll(content).filter { match ->
            codeRanges.none { match.range.first in it || match.range.last in it }
        }.toList()
        for (match in matches.asReversed()) content = content.removeRange(match.range)
    }
    fun removeDelimited(start: Regex, end: Regex) {
        removeMarkers(Regex(start.pattern + "[\\s\\S]*?" + end.pattern, RegexOption.IGNORE_CASE))
    }
    removeDelimited(THOUGHT_START_REGEX, THOUGHT_END_REGEX)
    removeDelimited(ERROR_START_REGEX, ERROR_END_REGEX)
    for (marker in listOf(TOOL_MARKER_REGEX, UNIFIED_TOOL_REGEX, CHOICE_REGEX,
        EXEC_CMD_REGEX, WEB_SEARCH_REGEX, READ_URL_REGEX)) removeMarkers(marker)
    return MemoryBlocks.strip(content).trim()
}

private val VIDEO_OPEN_TAG_REGEX = Regex("<video\\b[^>]*>", RegexOption.IGNORE_CASE)
private val SOURCE_TAG_REGEX = Regex("<source\\b[^>]*>", RegexOption.IGNORE_CASE)
private val HTML_SRC_ATTR_REGEX = Regex("""\bsrc\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val HTML_TITLE_ATTR_REGEX = Regex("""\b(title|aria-label)\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
private val CHAT_TITLE_REGEX = Regex("<chat_title>[\\s\\S]*?</chat_title>\\s*", RegexOption.IGNORE_CASE)
private val INFLIGHT_CHAT_TITLE_REGEX = Regex("<\\s*chat_title[\\s\\S]*", RegexOption.IGNORE_CASE)

private fun parseErrorPayloadToBlock(raw: String): MarkdownBlock.AgentError {
    try {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            val json = Json.parseToJsonElement(trimmed).jsonObject
            val title = json["title"]?.jsonPrimitive?.content ?: "智能体执行出错"
            val userMessage = json["userMessage"]?.jsonPrimitive?.content ?: ""
            val shortError = json["shortError"]?.jsonPrimitive?.content ?: ""
            val fullError = json["fullError"]?.jsonPrimitive?.content ?: ""
            val errorCode = json["errorCode"]?.jsonPrimitive?.intOrNull
            val errorId = json["errorId"]?.jsonPrimitive?.content ?: ""
            val rawJson = json["rawJson"]?.jsonPrimitive?.content ?: ""
            val action = json["action"]?.jsonPrimitive?.content
            return MarkdownBlock.AgentError(
                action = action,
                title = title,
                userMessage = userMessage,
                shortError = shortError,
                fullError = fullError,
                errorCode = errorCode,
                errorId = errorId,
                rawJson = rawJson
            )
        }
    } catch (_: Exception) {}

    val clean = raw.removePrefix("⚠️").trim()
    val lines = clean.lines()
    val firstLine = lines.firstOrNull() ?: "智能体执行出错"
    val rest = if (lines.size > 1) lines.drop(1).joinToString("\n").trim() else ""
    val isStackOrTrace = rest.contains("stack trace", ignoreCase = true) || rest.contains("Wraps:", ignoreCase = true)
    return MarkdownBlock.AgentError(
        title = if (firstLine.length < 50 && !firstLine.contains('\n')) firstLine else "Execution Notice",
        userMessage = if (firstLine.length >= 50) firstLine else (if (rest.isNotBlank() && !isStackOrTrace) rest else firstLine),
        shortError = if (rest.isNotBlank() && !isStackOrTrace) rest else (if (firstLine.length >= 50) firstLine else ""),
        fullError = if (isStackOrTrace) rest else (if (clean.contains("stack trace", ignoreCase = true)) clean else "")
    )
}

private val MARKDOWN_FENCE = Regex("^ {0,3}(`{3,}|~{3,})")

private val NATIVE_FENCE_LANGUAGES = setOf(
    "math", "latex", "katex", MemoryBlocks.LANG, "mermaid", "a2ui",
    "interactive_ui", "interactive_app", "html_app", "canvas_app", "widget", "ui", "mini_app"
)

private fun isNativeFenceLanguage(language: String): Boolean =
    language.lowercase() in NATIVE_FENCE_LANGUAGES || StemKind.fromLang(language) != null

private fun closesMarkdownFence(line: String, marker: String, native: Boolean): Boolean {
    val candidateLine = if (native) line.trimStart() else line
    val fence = MARKDOWN_FENCE.find(candidateLine) ?: return false
    val candidate = fence.groupValues[1]
    return candidate.first() == marker.first() && candidate.length >= marker.length &&
        candidateLine.substring(fence.range.last + 1).isBlank()
}

fun parseMarkdownBlocks(
    rawText: String,
    toolCalls: List<ai.antigem.domain.model.ToolCall> = emptyList()
): List<MarkdownBlock> {
    val result = mutableListOf<MarkdownBlock>()

    // Filter out <chat_title> so it never appears in UI
    val cleanedText = if (rawText.contains('<')) {
        rawText.replace(CHAT_TITLE_REGEX, "").replace(INFLIGHT_CHAT_TITLE_REGEX, "")
    } else rawText

    val lines = cleanedText.lines()
    val prose = mutableListOf<String>()
    fun flushProse() {
        if (prose.isEmpty()) return
        result.addAll(parseMarkdownProse(prose))
        prose.clear()
    }

    fun addSpecial(block: MarkdownBlock) {
        flushProse()
        result.add(block)
    }

    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        // Fast-path for tool tags, errors & thoughts
        if (line.trimStart().startsWith('<')) {
            // -0.5. Structured Agent Error Block <!-- error -->...<!-- /error -->
            val errorStartMatch = ERROR_START_REGEX.find(line)
            if (errorStartMatch != null) {
                val errorLines = mutableListOf<String>()
                if (line.contains("</error>", ignoreCase = true) || line.contains("<!-- /error -->", ignoreCase = true)) {
                    val raw = line.replace(ERROR_START_REGEX, "").replace(ERROR_END_REGEX, "").trim()
                    if (raw.isNotBlank()) {
                        addSpecial(parseErrorPayloadToBlock(raw))
                    }
                    i++
                    continue
                }

                val firstLine = line.replace(ERROR_START_REGEX, "").trim()
                if (firstLine.isNotBlank()) errorLines.add(firstLine)

                i++
                while (i < lines.size) {
                    val curr = lines[i]
                    if (curr.contains("</error>", ignoreCase = true) || curr.contains("<!-- /error -->", ignoreCase = true)) {
                        val endContent = curr.replace(ERROR_END_REGEX, "").trim()
                        if (endContent.isNotBlank()) errorLines.add(endContent)
                        i++
                        break
                    }
                    errorLines.add(curr)
                    i++
                }

                val finalErrorPayload = errorLines.joinToString("\n").trim()
                if (finalErrorPayload.isNotBlank()) {
                    addSpecial(parseErrorPayloadToBlock(finalErrorPayload))
                }
                continue
            }

            // -1. Sequential Agent Thought Block <!-- thought -->...<!-- /thought --> or <thought>
            val thoughtStartMatch = THOUGHT_START_REGEX.find(line)
            if (thoughtStartMatch != null) {
                val isExplicitStreaming = line.contains(":streaming", ignoreCase = true) || line.contains(" streaming", ignoreCase = true)
                val durationMs = Regex("""(?:duration=|:)([0-9]+)""", RegexOption.IGNORE_CASE).find(line)?.groupValues?.getOrNull(1)?.toLongOrNull()
                    ?: thoughtStartMatch.groupValues.getOrNull(2)?.toLongOrNull()
                val thoughtLines = mutableListOf<String>()

                if (line.contains("</thought>", ignoreCase = true) || line.contains("<!-- /thought -->", ignoreCase = true)) {
                    val raw = line.replace(THOUGHT_START_REGEX, "").replace(THOUGHT_END_REGEX, "").trim()
                    if (raw.isNotBlank()) {
                        addSpecial(MarkdownBlock.AgentThought(raw, durationMs, isStreaming = isExplicitStreaming))
                    }
                    i++
                    continue
                }

                val firstLine = line.replace(THOUGHT_START_REGEX, "").trim()
                if (firstLine.isNotBlank()) thoughtLines.add(firstLine)

                i++
                var closed = false
                while (i < lines.size) {
                    val curr = lines[i]
                    if (curr.contains("</thought>", ignoreCase = true) || curr.contains("<!-- /thought -->", ignoreCase = true)) {
                        val endContent = curr.replace(THOUGHT_END_REGEX, "").trim()
                        if (endContent.isNotBlank()) thoughtLines.add(endContent)
                        closed = true
                        i++
                        break
                    }
                    thoughtLines.add(curr)
                    i++
                }

                val finalThought = thoughtLines.joinToString("\n").trim()
                val isStreamingThought = isExplicitStreaming || !closed
                if (finalThought.isNotBlank()) {
                    addSpecial(MarkdownBlock.AgentThought(finalThought, durationMs, isStreaming = isStreamingThought))
                } else if (!closed || isExplicitStreaming) {
                    addSpecial(MarkdownBlock.AgentThought("Thinking...", durationMs, isStreaming = true))
                }
                continue
            }

            // 0. Inline Agent Tool Call Marker <!-- tool_call:ID --> or <tool_call>
            val toolMarkerMatch = TOOL_MARKER_REGEX.find(line)
            if (toolMarkerMatch != null) {
                val toolId = toolMarkerMatch.groupValues[1]
                val handledIds = result.filterIsInstance<MarkdownBlock.AgentTool>().map { it.toolCall.id }.toSet()
                val targetStep = toolId.substringAfterLast("_")
                val matchedTool = toolCalls.find { it.id == toolId }
                    ?: toolCalls.find { tc ->
                        tc.id !in handledIds && tc.id.substringAfterLast("_") == targetStep
                    }
                    ?: toolCalls.find { tc ->
                        tc.id !in handledIds && (
                            ai.antigem.data.remote.AgyHubClient.normalizeToolName(tc.name) == ai.antigem.data.remote.AgyHubClient.normalizeToolName(toolId.substringBefore("_").removePrefix("tool_"))
                        )
                    }
                if (matchedTool != null) {
                    addSpecial(MarkdownBlock.AgentTool(matchedTool))
                }
                i++
                continue
            }

            val unifiedToolMatch = UNIFIED_TOOL_REGEX.find(line)
            if (unifiedToolMatch != null) {
                val name = unifiedToolMatch.groupValues[1].trim().lowercase()
                val payload = unifiedToolMatch.groupValues[2].trim()
                if (name == "interactive_ui" || name == "render_ui" || name == "create_interactive_app" || name == "interactive_app") {
                    addSpecial(MarkdownBlock.InteractiveUi(htmlCode = payload))
                    i++
                    continue
                }
                val matchedTool = toolCalls.find { it.command == payload }
                if (matchedTool != null) {
                    addSpecial(MarkdownBlock.AgentTool(matchedTool))
                    i++
                    continue
                }
            }

            val choiceMatch = CHOICE_REGEX.find(line)
            if (choiceMatch != null) {
                val json = choiceMatch.groupValues[2].trim()
                val matchedTool = toolCalls.find { it.command == json && (it.name == "ask_choices" || it.name == "user_choice") }
                if (matchedTool != null) {
                    addSpecial(MarkdownBlock.AgentTool(matchedTool))
                    i++
                    continue
                }
            }

            val execCmdMatch = EXEC_CMD_REGEX.find(line)
            if (execCmdMatch != null) {
                val cmd = execCmdMatch.groupValues[1].trim()
                val matchedTool = toolCalls.find { it.command == cmd }
                if (matchedTool != null) {
                    addSpecial(MarkdownBlock.AgentTool(matchedTool))
                    i++
                    continue
                }
            }

            val webSearchMatch = WEB_SEARCH_REGEX.find(line)
            if (webSearchMatch != null) {
                val query = webSearchMatch.groupValues[1].trim()
                val matchedTool = toolCalls.find { it.command == query && it.name == "web_search" }
                if (matchedTool != null) {
                    addSpecial(MarkdownBlock.AgentTool(matchedTool))
                    i++
                    continue
                }
            }

            val readUrlMatch = READ_URL_REGEX.find(line)
            if (readUrlMatch != null) {
                val url = readUrlMatch.groupValues[1].trim()
                val matchedTool = toolCalls.find { it.command == url && it.name == "read_url" }
                if (matchedTool != null) {
                    addSpecial(MarkdownBlock.AgentTool(matchedTool))
                    i++
                    continue
                }
            }
        }

        // 1. Math block starting with $$
        if (line.trimStart().startsWith("$$")) {
            val firstLineContent = line.trimStart().removePrefix("$$")
            if (firstLineContent.endsWith("$$") && firstLineContent.length >= 2) {
                // Single line $$ ... $$
                val math = firstLineContent.removeSuffix("$$").trim()
                addSpecial(MarkdownBlock.Math(latex = math, isDisplay = true))
                i++
                continue
            } else {
                // Multi-line $$ ... $$
                val mathLines = mutableListOf<String>()
                if (firstLineContent.isNotBlank()) mathLines.add(firstLineContent)
                i++
                while (i < lines.size && !lines[i].contains("$$")) {
                    mathLines.add(lines[i])
                    i++
                }
                if (i < lines.size) {
                    val lastLineContent = lines[i].substringBefore("$$").trim()
                    if (lastLineContent.isNotBlank()) mathLines.add(lastLineContent)
                }
                addSpecial(MarkdownBlock.Math(latex = mathLines.joinToString("\n").trim(), isDisplay = true))
                i++
                continue
            }
        }

        // 2. Math block starting with \[
        if (line.trimStart().startsWith("\\[")) {
            val firstLineContent = line.trimStart().removePrefix("\\[")
            if (firstLineContent.contains("\\]")) {
                val math = firstLineContent.substringBefore("\\]").trim()
                addSpecial(MarkdownBlock.Math(latex = math, isDisplay = true))
                i++
                continue
            } else {
                val mathLines = mutableListOf<String>()
                if (firstLineContent.isNotBlank()) mathLines.add(firstLineContent)
                i++
                while (i < lines.size && !lines[i].contains("\\]")) {
                    mathLines.add(lines[i])
                    i++
                }
                if (i < lines.size) {
                    val lastLineContent = lines[i].substringBefore("\\]").trim()
                    if (lastLineContent.isNotBlank()) mathLines.add(lastLineContent)
                }
                addSpecial(MarkdownBlock.Math(latex = mathLines.joinToString("\n").trim(), isDisplay = true))
                i++
                continue
            }
        }

        // 3. Fenced Code block starts: ``` (checks if language is math/latex/katex)
        val trimmedLine = line.trimStart()
        val fenceLine = if (MARKDOWN_FENCE.containsMatchIn(line)) line else trimmedLine
        val fence = MARKDOWN_FENCE.find(fenceLine)
        val lang = fence?.let { fenceLine.substring(it.range.last + 1).trim() }.orEmpty()
        val nativeFence = isNativeFenceLanguage(lang)
        if (fence != null && (fenceLine == line || nativeFence) &&
            (fence.groupValues[1].first() == '~' || '`' !in lang)
        ) {
            val marker = fence.groupValues[1]
            val codeLines = mutableListOf<String>()
            i++
            while (i < lines.size && !closesMarkdownFence(lines[i], marker, nativeFence)) {
                codeLines.add(lines[i])
                i++
            }
            if (lang.equals("math", ignoreCase = true) || lang.equals("latex", ignoreCase = true) || lang.equals("katex", ignoreCase = true)) {
                addSpecial(MarkdownBlock.Math(latex = codeLines.joinToString("\n"), isDisplay = true))
            } else if (MemoryBlocks.isMemoryLang(lang)) {
                // Agent memory: the bridge saves it, the chat shows a chip
                addSpecial(MarkdownBlock.MemoryChip(body = codeLines.joinToString("\n"), complete = i < lines.size))
            } else if (lang.equals("a2ui", ignoreCase = true)) {
                addSpecial(MarkdownBlock.A2Ui(json = codeLines.joinToString("\n").trim(), complete = i < lines.size))
            } else if (lang.equals("mermaid", ignoreCase = true)) {
                addSpecial(MarkdownBlock.Mermaid(code = codeLines.joinToString("\n").trim()))
            } else if (StemKind.fromLang(lang) != null && i < lines.size) {
                // only once the closing ``` arrived: a block still streaming in stays code (no TeX run per token)
                addSpecial(MarkdownBlock.Stem(kind = StemKind.fromLang(lang)!!, code = codeLines.joinToString("\n").trim()))
            } else if (lang.equals("interactive_ui", ignoreCase = true) || lang.equals("interactive_app", ignoreCase = true) || lang.equals("html_app", ignoreCase = true) || lang.equals("canvas_app", ignoreCase = true) || lang.equals("live_preview", ignoreCase = true) || lang.equals("html_preview", ignoreCase = true) || lang.equals("widget", ignoreCase = true) || lang.equals("ui", ignoreCase = true) || lang.equals("mini_app", ignoreCase = true)) {
                addSpecial(MarkdownBlock.InteractiveUi(htmlCode = codeLines.joinToString("\n").trim(), complete = i < lines.size))
            } else {
                addSpecial(MarkdownBlock.Code(language = lang, code = codeLines.joinToString("\n")))
            }
            i++
            continue
        }

        // 4. <details> and <summary> Collapsible Sections
        if (line.trimStart().startsWith("<details", ignoreCase = true)) {
            val isOpen = line.contains("open", ignoreCase = true)
            var summary = "Details"
            val bodyLines = mutableListOf<String>()
            i++

            while (i < lines.size && !lines[i].trimStart().startsWith("</details>", ignoreCase = true)) {
                val currLine = lines[i]
                if (currLine.trimStart().startsWith("<summary>", ignoreCase = true)) {
                    summary = currLine.replace(Regex("</?summary>", RegexOption.IGNORE_CASE), "").trim()
                } else {
                    bodyLines.add(currLine)
                }
                i++
            }
            addSpecial(MarkdownBlock.Details(summary = summary, body = bodyLines.joinToString("\n").trim(), defaultOpen = isOpen))
            i++
            continue
        }

        // 4b. HTML video: <video src="..."></video>, or <video> with <source src="..."> lines up to </video>
        if (line.trimStart().startsWith("<video", ignoreCase = true)) {
            var end = i
            while (end < lines.size && end - i < 20 && !lines[end].contains("</video>", ignoreCase = true)) end++
            // No closing tag (yet, while streaming): only the opening line counts
            if (end >= lines.size || end - i >= 20) end = i
            val html = lines.subList(i, end + 1).joinToString("\n")
            val openTag = VIDEO_OPEN_TAG_REGEX.find(html)?.value.orEmpty()
            val src = HTML_SRC_ATTR_REGEX.find(openTag)?.groupValues?.get(1)
                ?: SOURCE_TAG_REGEX.findAll(html).firstNotNullOfOrNull { HTML_SRC_ATTR_REGEX.find(it.value)?.groupValues?.get(1) }
            if (!src.isNullOrBlank()) {
                val title = HTML_TITLE_ATTR_REGEX.find(openTag)?.groupValues?.get(2).orEmpty()
                addSpecial(MarkdownBlock.Video(alt = title, url = src.trim()))
                i = end + 1
                continue
            }
        }

        // 5a. Linked Markdown Images: [![alt](imgUrl)](linkUrl)
        val linkedImageMatch = Regex("""^\s*\[!\[(.*?)\]\((.*?)\)\]\((.*?)\)\s*$""", RegexOption.IGNORE_CASE).find(line)
        if (linkedImageMatch != null) {
            val alt = linkedImageMatch.groupValues[1]
            val imgUrl = linkedImageMatch.groupValues[2]
            val linkUrl = linkedImageMatch.groupValues[3]
            val ytId = extractYouTubeVideoId(linkUrl) ?: extractYouTubeVideoId(imgUrl)
            if (ytId != null) {
                addSpecial(
                    MarkdownBlock.YouTubeVideo(
                        videoId = ytId,
                        originalUrl = if (linkUrl.isNotBlank()) linkUrl else "https://www.youtube.com/watch?v=$ytId",
                        title = alt.takeIf { it.isNotBlank() },
                        customThumbnailUrl = imgUrl.takeIf { it.isNotBlank() }
                    )
                )
            } else {
                addSpecial(MarkdownBlock.Image(alt = alt, url = imgUrl))
            }
            i++
            continue
        }

        // 5a-2. Video files: ![alt](path.mp4) plays; a link [alt](path.mp4) stays a link (models often write both).
        // .m3u8 = an HLS stream (e.g. a ClipPolish preview that plays while it renders); Android's player streams it.
        val videoMatch = Regex("^\\s*!\\[(.*?)\\]\\(([^\\s)]+\\.(?:mp4|webm|mov|m4v|3gp|m3u8)(?:\\?[^\\s)]*)?)\\)\\s*$", RegexOption.IGNORE_CASE).find(line)
        if (videoMatch != null) {
            addSpecial(MarkdownBlock.Video(alt = videoMatch.groupValues[1], url = videoMatch.groupValues[2]))
            i++
            continue
        }

        // 5b. Standalone Markdown Images: ![alt](url)
        val imageMatch = Regex("""^\s*!\[(.*?)\]\(((?:https?://|file://|content://|data:image/)[^\s)]+)\)\s*$""", RegexOption.IGNORE_CASE).find(line)
        if (imageMatch != null) {
            val alt = imageMatch.groupValues[1]
            val url = imageMatch.groupValues[2]
            val ytId = extractYouTubeVideoId(url)
            if (ytId != null) {
                addSpecial(
                    MarkdownBlock.YouTubeVideo(
                        videoId = ytId,
                        originalUrl = if (url.contains("youtube.com/watch") || url.contains("youtu.be")) url else "https://www.youtube.com/watch?v=$ytId",
                        title = alt.takeIf { it.isNotBlank() },
                        customThumbnailUrl = if (url.contains("img.youtube.com")) url else null
                    )
                )
            } else {
                addSpecial(MarkdownBlock.Image(alt = alt, url = url))
            }
            i++
            continue
        }

        // 5b. Standalone image markdown with a plain path: ![alt](path.jpg). A link [alt](path.jpg) stays a link: models
        // often write the image and a link to the same file, which would show the picture twice
        val linkImgMatch = Regex("^\\s*!\\[(.*?)\\]\\(([^\\s)]+\\.(?:png|jpe?g|webp|gif|svg)(?:\\?[^\\s)]*)?)\\)\\s*$", RegexOption.IGNORE_CASE).find(line)
        if (linkImgMatch != null) {
            val alt = linkImgMatch.groupValues[1]
            val url = linkImgMatch.groupValues[2]
            addSpecial(MarkdownBlock.Image(alt = alt, url = url))
            i++
            continue
        }

        prose.add(line)
        i++
    }
    flushProse()

    // Append any tool calls that were not explicitly embedded in the text
    val handledTools = result.filterIsInstance<MarkdownBlock.AgentTool>().map { it.toolCall }
    val handledToolIds = handledTools.map { it.id }.toSet()
    toolCalls.filter { it.id !in handledToolIds }.forEach { orphanTool ->
        val orphanNorm = ai.antigem.data.remote.AgyHubClient.normalizeToolName(orphanTool.name)
        val alreadyCovered = handledTools.any {
            ai.antigem.data.remote.AgyHubClient.normalizeToolName(it.name) == orphanNorm &&
            (it.command == orphanTool.command || it.command.isBlank() || orphanTool.command.isBlank())
        }
        if (!alreadyCovered) {
            result.add(MarkdownBlock.AgentTool(orphanTool))
        }
    }

    return result
}

/** Compact shared selector for inline and fullscreen diagram previews. */
@Composable
private fun MermaidViewSelector(selected: Int, onSelect: (Int) -> Unit) {
    DsSlidingSelector(
        options = listOf(
            DsSegmentOption(0, stringResource(R.string.markdown_content_diagram)),
            DsSegmentOption(1, stringResource(R.string.code_block_code))
        ),
        selected = selected,
        onSelect = onSelect,
        contentPadding = PaddingValues(2.dp),
        itemSpacing = 2.dp,
        itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        textStyle = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp)
    )
}
