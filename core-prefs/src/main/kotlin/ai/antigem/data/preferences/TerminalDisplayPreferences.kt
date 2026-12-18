package ai.antigem.data.preferences

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class TerminalDisplayValues(
    val fontSize: Int,
    val cursorStyle: String,
    val bufferSize: Int,
    val theme: String,
)

/** Both UI surfaces read the same persisted terminal appearance values. */
class TerminalDisplayPreferences internal constructor(private val prefs: SharedPreferences) {
    private val state = MutableStateFlow(read())
    val current = state.asStateFlow()

    fun setFontSize(size: Int) = update { putInt(FONT_SIZE, size) }
    fun setCursorStyle(style: String) = update { putString(CURSOR_STYLE, style) }
    fun setBufferSize(size: Int) = update { putInt(BUFFER_SIZE, size) }

    private fun read() = TerminalDisplayValues(
        prefs.getInt(FONT_SIZE, 14),
        prefs.getString(CURSOR_STYLE, "BAR") ?: "BAR",
        prefs.getInt(BUFFER_SIZE, 5000),
        prefs.getString(THEME, "DEFAULT") ?: "DEFAULT",
    )

    @Synchronized
    private fun update(write: SharedPreferences.Editor.() -> Unit) {
        // SharedPreferences applies the in-process value synchronously and owns the disk write.
        prefs.edit().apply(write).apply()
        state.value = read()
    }

    internal val needsMigration: Boolean get() = !prefs.getBoolean(MIGRATED, false)

    @Synchronized
    internal fun migrateLegacy(fontSize: Int?, cursorStyle: String?, bufferSize: Int?, theme: String?) {
        if (!needsMigration) return
        // A mirror value may be a pinch written just before the old terminal window closed.
        // Only import DataStore keys absent here, including any key set while the read was in flight.
        update {
            if (!prefs.contains(FONT_SIZE) && fontSize != null) putInt(FONT_SIZE, fontSize)
            if (!prefs.contains(CURSOR_STYLE) && cursorStyle != null) putString(CURSOR_STYLE, cursorStyle)
            if (!prefs.contains(BUFFER_SIZE) && bufferSize != null) putInt(BUFFER_SIZE, bufferSize)
            if (!prefs.contains(THEME) && theme != null) putString(THEME, theme)
            putBoolean(MIGRATED, true)
        }
    }

    internal companion object {
        const val FONT_SIZE = "terminal_font_size"
        const val CURSOR_STYLE = "terminal_cursor_style"
        const val BUFFER_SIZE = "terminal_buffer_size"
        const val THEME = "terminal_theme"
        private const val MIGRATED = "terminal_display_migrated"
    }
}
