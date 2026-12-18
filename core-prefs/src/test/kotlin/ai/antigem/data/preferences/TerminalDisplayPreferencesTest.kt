package ai.antigem.data.preferences

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalDisplayPreferencesTest {
    @Test fun fontWriteIsVisibleImmediatelyAndSurvivesReopeningWithoutAWindowCoroutine() {
        val storage = Store("terminal_cursor_style" to "BLOCK", "terminal_buffer_size" to 100_000,
            "terminal_theme" to "custom")
        val opened = TerminalDisplayPreferences(storage.prefs)
        opened.setFontSize(24)
        assertEquals(24, opened.current.value.fontSize)
        assertEquals(setOf("terminal_font_size"), storage.lastWrite)
        val reopened = TerminalDisplayPreferences(storage.prefs)
        assertEquals(opened.current.value, reopened.current.value)
        assertEquals("BLOCK", reopened.current.value.cursorStyle)
        assertEquals(100_000, reopened.current.value.bufferSize)
        assertEquals("custom", reopened.current.value.theme)
    }

    @Test fun onlyMissingFieldsAreMigratedAcrossBothLegacyReaders() {
        val storage = Store("terminal_font_size" to 19, "terminal_buffer_size" to 25_000)
        val prefs = TerminalDisplayPreferences(storage.prefs)
        assertTrue(prefs.needsMigration)
        prefs.migrateLegacy(fontSize = 13, cursorStyle = "UNDERLINE", bufferSize = 5_000, theme = "legacy")
        assertEquals(TerminalDisplayValues(19, "UNDERLINE", 25_000, "legacy"), prefs.current.value)
        assertFalse(TerminalDisplayPreferences(storage.prefs).needsMigration)
        prefs.migrateLegacy(8, "BAR", 9_000, "stale")
        assertEquals(TerminalDisplayValues(19, "UNDERLINE", 25_000, "legacy"), prefs.current.value)
    }

    @Test fun lateMigrationAndAnotherSurfaceCannotOverwriteTheFieldJustEdited() {
        val storage = Store()
        val prefs = TerminalDisplayPreferences(storage.prefs)
        prefs.setFontSize(14) // Explicit choice of the default is not a missing value.
        prefs.setBufferSize(75_000)
        prefs.migrateLegacy(21, "BAR", 100_000, "legacy")
        prefs.setCursorStyle("BLOCK")
        assertEquals(setOf("terminal_cursor_style"), storage.lastWrite)
        assertEquals(TerminalDisplayValues(14, "BLOCK", 75_000, "legacy"), prefs.current.value)
    }

    private class Store(vararg initial: Pair<String, Any>) {
        private val values = initial.toMap().toMutableMap()
        var lastWrite = emptySet<String>()
            private set
        val prefs = proxy(SharedPreferences::class.java) { _, name, args ->
            when (name) {
                "getBoolean", "getInt", "getString" -> values[args[0]] ?: args[1]
                "contains" -> args[0] in values
                "edit" -> editor()
                else -> error("Unexpected SharedPreferences call: $name")
            }
        }

        private fun editor(): SharedPreferences.Editor {
            val writes = mutableMapOf<String, Any>()
            return proxy(SharedPreferences.Editor::class.java) { self, name, args ->
                when (name) {
                    "putBoolean", "putInt", "putString" -> self.also { writes[args[0] as String] = args[1]!! }
                    "apply" -> { values.putAll(writes); lastWrite = writes.keys.toSet(); null }
                    else -> error("Unexpected editor call: $name")
                }
            }
        }

        private fun <T : Any> proxy(type: Class<T>, invoke: (Any, String, Array<out Any?>) -> Any?): T =
            checkNotNull(type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
                invoke(self, method.name, args ?: emptyArray())
            }))
    }
}
