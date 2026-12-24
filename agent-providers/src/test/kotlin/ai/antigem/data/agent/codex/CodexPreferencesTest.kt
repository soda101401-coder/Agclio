package ai.antigem.data.agent.codex

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodexPreferencesTest {
    @Test fun defaultsOnlyPublishFromRustReceipt() = kotlinx.coroutines.runBlocking {
        val prefs=CodexPreferences(preferenceStore())
        assertEquals("",prefs.model.value)
        val receipt=buildJsonObject{put("model","luna");put("effort","high");put("legacyImported",true)}
        prefs.refresh("work:native",receipt,false,{ _,_->error("unexpected request") },{true})
        assertEquals("luna",prefs.model.value)
        val offered=listOf("low","medium","high")
        assertEquals("high",effectiveCodexEffort("",prefs.effort.value,"medium",offered,useDraftDefault=true))
        assertNull(effectiveCodexEffort("",prefs.effort.value,"low",offered,useDraftDefault=false))
        runCatching { prefs.write("work:native","effort","low",{_,_->Result.failure(IllegalStateException("failed"))},{true}) }
        assertEquals("high",prefs.effort.value)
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
