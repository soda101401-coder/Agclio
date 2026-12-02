package ai.antigem.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Semantic chat content palette, independent of chrome, brand accents and display density. */
data class ChatContentColors(
    val activity: Color,
    val link: Color,
    val linkMuted: Color,
    val inlineCode: Color,
    val inlineCodeMuted: Color,
    val success: Color,
    val error: Color,
    val warning: Color,
    val interaction: Color
) {
    fun reference(muted: Boolean) = if (muted) linkMuted else link
    fun technical(muted: Boolean) = if (muted) inlineCodeMuted else inlineCode

    companion object {
        private val Dark = ChatContentColors(
            Color(0xFFE0DDD6), Color(0xFF8AB4F8), Color(0xFFA3B5CF),
            Color(0xFFC9B49A), Color(0xFFB4ADA4), Color(0xFF83C99A),
            Color(0xFFE18B8B), Color(0xFFE0C47C), Color(0xFF7FC5BD)
        )
        private val Light = ChatContentColors(
            Color(0xFF35332F), Color(0xFF306AB7), Color(0xFF526B8A),
            Color(0xFF876743), Color(0xFF776D60), Color(0xFF307D49),
            Color(0xFFB84949), Color(0xFF896419), Color(0xFF247E70)
        )
        fun forTheme(dark: Boolean) = if (dark) Dark else Light
    }
}

@Composable
fun chatContentColors(): ChatContentColors = ChatContentColors.forTheme(isAppInDarkTheme())
