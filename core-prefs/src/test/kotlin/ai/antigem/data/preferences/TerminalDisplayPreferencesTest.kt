package ai.antigem.data.preferences

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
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
