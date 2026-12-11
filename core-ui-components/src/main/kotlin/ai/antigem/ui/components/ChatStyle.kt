package ai.antigem.ui.components

import ai.antigem.data.preferences.ChatVisualStyle
import ai.antigem.domain.model.ChatDisplayMode
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class ChatStyle(
    paragraphPadding: Int,
    lineHeight: Int,
    listIndent: Int,
    val quoteFill: Float,
    quoteBarWidth: Float,
    val codeBorder: Float,
    headingGap: Int,
    val headingScale: Float,
    val headingUnderline: Boolean,
    val headingAccentBar: Boolean,
    tableCellPadding: Int,
    val tableHeaderFill: Float,
    val tableStripe: Float,
    val tableBorderAlpha: Float,
    val technicalGrid: Boolean = false
) {
    MINIMAL(
        paragraphPadding = 2,
        lineHeight = 22,
        listIndent = 12,
        quoteFill = 0f,
        quoteBarWidth = 1.5f,
        codeBorder = 0f,
        headingGap = -2,
        headingScale = 0.94f,
        headingUnderline = false,
        headingAccentBar = false,
        tableCellPadding = 5,
        tableHeaderFill = 0f,
        tableStripe = 0f,
        tableBorderAlpha = 0f,
        technicalGrid = false
    ),
    STANDARD(
        paragraphPadding = 8,
        lineHeight = 28,
        listIndent = 20,
        quoteFill = 0.42f,
        quoteBarWidth = 3f,
        codeBorder = 0.08f,
        headingGap = 8,
        headingScale = 1.14f,
        headingUnderline = true,
        headingAccentBar = false,
        tableCellPadding = 10,
        tableHeaderFill = 0.45f,
        tableStripe = 0.10f,
        tableBorderAlpha = 0.10f,
        technicalGrid = false
    ),
    ENGINEERING(
        paragraphPadding = 3,
        lineHeight = 22,
        listIndent = 16,
        quoteFill = 0.22f,
        quoteBarWidth = 4f,
        codeBorder = 0.30f,
        headingGap = 2,
        headingScale = 1f,
        headingUnderline = false,
        headingAccentBar = true,
        tableCellPadding = 6,
        tableHeaderFill = 0.80f,
        tableStripe = 0.14f,
        tableBorderAlpha = 0.24f,
        technicalGrid = true
    );

    val paragraphPadding = paragraphPadding.dp
    val lineHeight = lineHeight.sp
    val listIndent = listIndent.dp
    val quoteBarWidth = quoteBarWidth.dp
    val headingGap = headingGap.dp
    val tableCellPadding = tableCellPadding.dp
}

val LocalChatVisualStyle = compositionLocalOf<ChatVisualStyle?> { null }
val LocalChatDisplayMode = compositionLocalOf { ChatDisplayMode.STANDARD }

internal fun ChatVisualStyle?.tokens(): ChatStyle? = when (this) {
    ChatVisualStyle.MINIMAL -> ChatStyle.MINIMAL
    ChatVisualStyle.STANDARD -> ChatStyle.STANDARD
    ChatVisualStyle.ENGINEERING -> ChatStyle.ENGINEERING
    null -> null
}
