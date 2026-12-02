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
    val emphasizeTools: Boolean = false,
    val expressiveMotion: Boolean = false
) {
    MINIMAL(2, 22, 14, 0f, 0f),
    STANDARD(5, 26, 18, 0.25f, 0.10f),
    ENGINEERING(3, 23, 16, 0.35f, 0.22f, emphasizeTools = true),
    EXPRESSIVE(5, 25, 17, 0.55f, 0f, expressiveMotion = true);

    val paragraphPadding = paragraphPadding.dp
    val lineHeight = lineHeight.sp
    val listIndent = listIndent.dp
}

val LocalChatVisualStyle = staticCompositionLocalOf<ChatVisualStyle?> { null }
val LocalChatDisplayMode = staticCompositionLocalOf { ChatDisplayMode.STANDARD }

internal fun ChatVisualStyle?.tokens(): ChatStyle? = when (this) {
    ChatVisualStyle.MINIMAL -> ChatStyle.MINIMAL
    ChatVisualStyle.STANDARD -> ChatStyle.STANDARD
    ChatVisualStyle.ENGINEERING -> ChatStyle.ENGINEERING
    ChatVisualStyle.EXPRESSIVE -> ChatStyle.EXPRESSIVE
    null -> null
}
