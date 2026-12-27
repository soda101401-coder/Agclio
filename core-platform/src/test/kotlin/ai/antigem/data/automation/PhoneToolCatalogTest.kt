package ai.antigem.data.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PhoneToolCatalogTest {
    @Test fun nativeAndMcpShareActionReadbackSchemas() {
        val mcp = AndroidAutomation.tools()
        val native = AndroidAutomation.phoneTools()
        assertEquals(mcp.length(), native.length())
        for (i in 0 until mcp.length()) {
            val spec = mcp.getJSONObject(i)
            val name = spec.getString("name")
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
}
