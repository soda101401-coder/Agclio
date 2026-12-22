package ai.antigem.theme

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb

/**
 * Puts the theme's terminal colors (terminal_bg, terminal_fg, terminal_cursor, ansi_0…ansi_15) into the terminal
 * emulator: its shared color scheme is what every session starts from, and running sessions are reset to it so they
 * repaint in the new colors at once. [version] changes after each update, so terminal views know to redraw.
 */
object ThemeTerminal {
    @Volatile private var applied: ThemeColors? = null
    var version by mutableIntStateOf(0)
        private set

    private val rgbHex = java.util.HexFormat.of().withUpperCase()
    private fun hex(argb: Int) = "#${rgbHex.toHexDigits(argb.toLong(), 6)}"

    fun apply(c: ThemeColors) {
        if (applied === c) return
        applied = c
        runCatching {
            val p = java.util.Properties()
            p["foreground"] = hex(c.terminalFg.toArgb())
            p["background"] = hex(c.terminalBg.toArgb())
            p["cursor"] = hex(c.terminalCursor.toArgb())
            c.ansi.forEachIndexed { i, v -> p["color$i"] = hex(v) }
            com.termux.terminal.TerminalColors.COLOR_SCHEME.updateWith(p)
            ai.antigem.data.local.LocalTerminalManager.sessions.value.forEach { s ->
                runCatching { s.terminalSession.emulator?.mColors?.reset() }
            }
        }
        version++
    }
}
