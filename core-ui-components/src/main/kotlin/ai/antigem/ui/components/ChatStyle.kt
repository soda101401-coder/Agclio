package ai.antigem.ui.components

import ai.antigem.data.preferences.ChatVisualStyle
import ai.antigem.domain.model.ChatDisplayMode
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Three flagship reply rendering presets aligned with community typography standards:
 * - [MINIMAL]: GitHub Primer + ChatGPT executive report style (bare hairline tables, clean neutral code, generous proximity gaps).
 * - [STANDARD]: Apple HIG Dynamic Type + Gemini reading style (spacious 16sp/26.5sp rhythm, soft rounded containers).
 * - [ENGINEERING]: Linear + Geist high-density HUD style (compact 14.5sp/22.5sp, accent heading bars, technical grid tables).
 */
internal enum class ChatStyle(
    bodySize: Float,
    paragraphPadding: Int,
    lineHeight: Float,
    listIndent: Int,
    listItemSpacing: Int,
    listMarkerWidth: Int,
    val quoteFill: Float,
    quoteBarWidth: Float,
    val showQuoteCopyButton: Boolean,
    val codeBorder: Float,
    headingGap: Int,
    val headingScale: Float,
    val headingUnderline: Boolean,
    val headingAccentBar: Boolean,
    tableCellPadding: Int,
    val tableHeaderFill: Float,
    val tableStripe: Float,
    val tableBorderAlpha: Float,
    val bareTable: Boolean,
    val technicalGrid: Boolean = false,
) {
    MINIMAL(
        bodySize = 15.5f,
        paragraphPadding = 5,
        lineHeight = 25f,
        listIndent = 16,
        listItemSpacing = 4,
        listMarkerWidth = 20,
        quoteFill = 0f,
        quoteBarWidth = 2.5f,
        showQuoteCopyButton = false,
        codeBorder = 0.08f,
        headingGap = 4,
        headingScale = 1f,
        headingUnderline = false,
        headingAccentBar = false,
        tableCellPadding = 8,
        tableHeaderFill = 0f,
        tableStripe = 0f,
        tableBorderAlpha = 0f,
        bareTable = true,
        technicalGrid = false,
    ),
    STANDARD(
        bodySize = 16f,
        paragraphPadding = 6,
        lineHeight = 26.5f,
        listIndent = 20,
        listItemSpacing = 5,
        listMarkerWidth = 22,
        quoteFill = 0.30f,
        quoteBarWidth = 3f,
        showQuoteCopyButton = false,
        codeBorder = 0.10f,
        headingGap = 6,
        headingScale = 1.04f,
        headingUnderline = false,
        headingAccentBar = false,
        tableCellPadding = 10,
        tableHeaderFill = 0.24f,
        tableStripe = 0f,
        tableBorderAlpha = 0.08f,
        bareTable = false,
        technicalGrid = false,
    ),
    ENGINEERING(
        bodySize = 14.5f,
        paragraphPadding = 3,
        lineHeight = 22.5f,
        listIndent = 16,
        listItemSpacing = 3,
        listMarkerWidth = 18,
        quoteFill = 0.22f,
        quoteBarWidth = 3f,
        showQuoteCopyButton = true,
        codeBorder = 0.28f,
        headingGap = 1,
        headingScale = 0.92f,
        headingUnderline = false,
        headingAccentBar = true,
        tableCellPadding = 7,
        tableHeaderFill = 0.55f,
        tableStripe = 0.12f,
        tableBorderAlpha = 0.22f,
        bareTable = false,
        technicalGrid = true,
    );

    val bodySize = bodySize.sp
    val paragraphPadding = paragraphPadding.dp
    val lineHeight = lineHeight.sp
    val listIndent = listIndent.dp
    val listItemSpacing = listItemSpacing.dp
    val listMarkerWidth = listMarkerWidth.dp
    val quoteBarWidth = quoteBarWidth.dp
    val headingGap = headingGap.dp
    val tableCellPadding = tableCellPadding.dp
}

val LocalChatVisualStyle = compositionLocalOf<ChatVisualStyle?> { null }
val LocalChatDisplayMode = compositionLocalOf { ChatDisplayMode.STANDARD }
val LocalMemoryNamespace = compositionLocalOf { ai.antigem.data.memory.MemoryBridgeClient.DEFAULT_NAMESPACE }

internal fun ChatVisualStyle?.tokens(): ChatStyle? = when (this) {
    ChatVisualStyle.MINIMAL -> ChatStyle.MINIMAL
    ChatVisualStyle.STANDARD -> ChatStyle.STANDARD
    ChatVisualStyle.ENGINEERING -> ChatStyle.ENGINEERING
    null -> null
}
