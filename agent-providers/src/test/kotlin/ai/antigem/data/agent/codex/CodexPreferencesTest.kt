package ai.antigem.data.agent.codex

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodexPreferencesTest {
    @Test fun savedChoicesRestoreForANewDraftAndYieldToNativeSessionReadback() {
        val store = preferenceStore()
        with(CodexPreferences(store)) {
            setModel("luna")
            setEffort("high")
            setPermissionMode(CodexPreferences.MODE_READ_ONLY)
        }

        val reopened = CodexPreferences(store)
        assertEquals("luna", reopened.model.value)
        assertEquals(CodexPreferences.MODE_READ_ONLY, reopened.permissionMode.value)
        val offered = listOf("low", "medium", "high")
        val submitted = effectiveCodexEffort("", reopened.effort.value, "medium", offered, useDraftDefault = true)
        assertEquals("high", submitted)
        assertEquals(submitted, codexPreparedTransition(submitted)?.targetId)

        val observed = mergeCodexSessionControls(null, buildJsonObject { put("reasoningEffort", "medium") })
        assertEquals("medium", observed?.effort)
        assertNull(effectiveCodexEffort("", reopened.effort.value, "low", offered, useDraftDefault = false))
    }

    private fun preferenceStore(): SharedPreferences {
        val saved = mutableMapOf<String, String>()
        return proxy(SharedPreferences::class.java) { _, op, args ->
            when (op) {
                "getString" -> saved[args[0] as String] ?: args[1]
                "edit" -> {
                    val pending = mutableMapOf<String, String>()
                    proxy(SharedPreferences.Editor::class.java) { self, method, values ->
                        when (method) {
                            "putString" -> self.also { pending[values[0] as String] = values[1] as String }
                            "apply" -> saved.putAll(pending)
                            else -> error("Unexpected editor call: $method")
                        }
                    }
                }
                else -> error("Unexpected prefs call: $op")
            }
        }
    }

    private fun <T> proxy(type: Class<T>, call: (Any, String, Array<out Any?>) -> Any?): T =
        type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
            call(self, method.name, args.orEmpty())
        })
}
