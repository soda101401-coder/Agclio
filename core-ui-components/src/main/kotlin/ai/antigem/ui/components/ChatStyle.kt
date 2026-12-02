package ai.antigem.ui.components

import ai.antigem.data.preferences.ChatVisualStyle
import ai.antigem.domain.model.ChatDisplayMode
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class ChatStyle(
    paragraphPadding: Int,
    lineHeight: Int,
    listIndent: Int,
    val quoteFill: Float,
    val codeBorder: Float,
    headingGap: Int,
    val headingScale: Float,
    tableCellPadding: Int,
    val tableHeaderFill: Float,
    val tableStripe: Float,
    val technicalGrid: Boolean = false
) {
    MINIMAL(2, 22, 14, 0f, 0f, -2, 0.95f, 5, 0f, 0f),
    STANDARD(6, 27, 18, 0.32f, 0.10f, 4, 1.08f, 9, 0.40f, 0.08f),
    ENGINEERING(3, 23, 16, 0.20f, 0.22f, 0, 1f, 6, 0.75f, 0.12f, technicalGrid = true);

    val paragraphPadding = paragraphPadding.dp
    val lineHeight = lineHeight.sp
    val listIndent = listIndent.dp
    val headingGap = headingGap.dp
    val tableCellPadding = tableCellPadding.dp
}

val LocalChatVisualStyle = staticCompositionLocalOf<ChatVisualStyle?> { null }
val LocalChatDisplayMode = staticCompositionLocalOf { ChatDisplayMode.STANDARD }

internal fun ChatVisualStyle?.tokens(): ChatStyle? = when (this) {
    ChatVisualStyle.MINIMAL -> ChatStyle.MINIMAL
    ChatVisualStyle.STANDARD -> ChatStyle.STANDARD
    ChatVisualStyle.ENGINEERING -> ChatStyle.ENGINEERING
    null -> null
}
