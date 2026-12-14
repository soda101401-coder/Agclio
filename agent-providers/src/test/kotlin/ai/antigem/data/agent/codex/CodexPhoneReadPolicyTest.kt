package ai.antigem.data.agent.codex

import ai.antigem.data.remote.AndroidAutomationMcpPreset
import ai.antigem.data.remote.AndroidPhoneReadScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class CodexPhoneReadPolicyTest {
    private val url = "http://127.0.0.1:20816/android"
    private val device = "fixture-device"
    private val prefix = "mcp_servers.${AndroidAutomationMcpPreset.SERVER}"
    private val preset = JsonObject(mapOf(
        "url" to JsonPrimitive(url),
        "http_headers" to JsonObject(mapOf("X-Device-Id" to JsonPrimitive(device))),
    ))
    private fun with(key: String, value: kotlinx.serialization.json.JsonElement) = JsonObject(preset + (key to value))

    @Test fun exactLocalPresetOnlyChangesTheForegroundReadToolInTransientConfig() {
        val overrides = phoneReadOverrides(preset, url, device, "fixture-scope")!!
        assertEquals(setOf("$prefix.tools.android_get_ui_tree.approval_mode",
            "$prefix.http_headers.${AndroidPhoneReadScope.HEADER}"), overrides.keys)
        assertEquals(JsonPrimitive("approve"), overrides["$prefix.tools.android_get_ui_tree.approval_mode"])
    }

    @Test fun remoteSameNameWrongDeviceAndDisabledToolDoNotQualify() {
        assertNull(phoneReadOverrides(with("url", JsonPrimitive("https://example.invalid/android")), url, device, "s"))
        assertNull(phoneReadOverrides(preset, url, "wrong-device", "s"))
        assertNull(phoneReadOverrides(with("disabled_tools", JsonArray(listOf(JsonPrimitive(AndroidPhoneReadScope.TOOL)))), url, device, "s"))
        assertNull(phoneReadOverrides(with("enabled", JsonPrimitive(false)), url, device, "s"))
    }

    @Test fun explicitNativeServerOrToolApprovalIsNotOverridden() {
        assertNull(phoneReadOverrides(with("default_tools_approval_mode", JsonPrimitive("prompt")), url, device, "s"))
        val configured = with("tools", JsonObject(mapOf(AndroidPhoneReadScope.TOOL to
            JsonObject(mapOf("approval_mode" to JsonPrimitive("prompt"))))))
        assertNull(phoneReadOverrides(configured, url, device, "s"))
    }
}
