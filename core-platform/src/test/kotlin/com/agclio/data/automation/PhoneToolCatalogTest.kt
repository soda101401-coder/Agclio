package com.agclio.data.automation

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneToolCatalogTest {
    @Test fun nativeAndMcpShareActionReadbackSchemas() {
        val mcp = AndroidAutomation.tools()
        val native = AndroidAutomation.phoneTools()
        val extra = (mcp.length() until native.length()).map { native.getJSONObject(it).getString("name") }
        assertEquals(listOf("app_functions_list", "app_functions_execute", "android_display"), extra)
        val display = native.getJSONObject(native.length() - 1).getJSONObject("inputSchema")
        assertEquals("action", display.getJSONArray("required").getString(0))
        val actions = display.getJSONObject("properties").getJSONObject("action").getJSONArray("enum")
        assertEquals(listOf("status", "start", "stop"), (0 until actions.length()).map { actions.getString(it) })
        for (i in 0 until mcp.length()) {
            val spec = mcp.getJSONObject(i)
            val name = spec.getString("name")
            assertFalse(name.startsWith("app_functions_") || name == "android_display")
            val schema = spec.getJSONObject("inputSchema")
            assertEquals(name, native.getJSONObject(i).getString("name"))
            assertEquals(name, schema.toString(), native.getJSONObject(i).getJSONObject("inputSchema").toString())
            val props = schema.getJSONObject("properties")
            if (props.has("expected_text") || name == "android_batch") {
                assertEquals(name, "boolean", props.getJSONObject("include_final_snapshot").getString("type"))
                assertFalse(schema.optJSONArray("required")?.toString()?.contains("include_final_snapshot") == true)
            } else {
                assertFalse(name, props.has("include_final_snapshot"))
            }
        }
    }

    @Test fun badDoubleTapsCannotBecomeSingleTaps() {
        assertEquals(TapMode.SINGLE, tapMode(JSONObject()))
        assertEquals(TapMode.LONG, tapMode(JSONObject().put("long_press", true)))
        val args = JSONObject().put("double_tap", true)
        assertEquals(TapMode.DOUBLE, tapMode(args))
        assertTrue(runCatching { tapMode(args.put("long_press", true)) }.isFailure)
        assertTrue(runCatching { tapMode(JSONObject().put("double_tap", 2)) }.isFailure)
    }

    @Test fun batchDescribesStepArgumentsAndGuards() {
        val tools = AndroidAutomation.tools()
        val batch = (0 until tools.length()).map { tools.getJSONObject(it) }.single { it.getString("name") == "android_batch" }
        val steps = batch.getJSONObject("inputSchema").getJSONObject("properties").getJSONObject("steps")
        val fields = steps.getJSONObject("items").getJSONObject("properties")
        val args = fields.getJSONObject("args").getJSONObject("properties")
        val ids = Regex(args.getJSONObject("element_id").getString("pattern"))
        assertTrue(ids.matches("e12"))
        assertTrue(ids.matches("bg34e12"))
        assertFalse(ids.matches("bge12"))
        assertFalse(ids.matches("bg34e12extra"))
        val guard = fields.getJSONObject("guard").getJSONObject("properties")
        for (key in listOf("element_id", "text", "key", "direction")) {
            assertEquals("string", args.getJSONObject(key).getString("type"))
        }
        for (key in listOf("expect_text", "expect_package")) {
            assertEquals("string", guard.getJSONObject(key).getString("type"))
        }
        for (props in listOf(args, guard)) {
            val timeout = props.getJSONObject("timeout_ms")
            assertEquals(100, timeout.getInt("minimum"))
            assertEquals(5000, timeout.getInt("maximum"))
        }
        assertTrue(batch.getString("description").contains("compact=true"))
    }
}
