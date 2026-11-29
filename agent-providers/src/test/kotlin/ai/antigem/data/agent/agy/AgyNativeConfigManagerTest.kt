package ai.antigem.data.agent.agy

import org.junit.Assert.*
import org.junit.Test

class AgyNativeConfigManagerTest {
    @Test
    fun mcpJsoncIsAcceptedWithoutGuessingConnectionState() {
        val config = """
            {
              // native config comment
              "mcpServers": {
                "local": {"command": "node", "args": ["server.js"], "disabled": true},
                "remote": {"serverUrl": "https://example.com/mcp", "oauth": {"clientId": "example"}},
              },
            }
        """.trimIndent()
        val entries = checkNotNull(nativeAgyConfigEntries(AgyNativeConfigKind.MCP, config))
        assertEquals("stdio · 已停用", entries.single { it.name == "local" }.detail)
        assertEquals("HTTP · 配置启用 · 连接状态未知", entries.single { it.name == "remote" }.detail)
        assertFalse(entries.toString().contains("clientId"))
    }

    @Test
    fun settingsProjectionUsesReportedValuesAndDefaultIsNotInvented() {
        val config = """{"toolPermission":"strict","useG1Credits":false,"permissions":{"deny":["write_file(.env)"]}}"""
        val entries = checkNotNull(nativeAgyConfigEntries(AgyNativeConfigKind.SETTINGS, config))
        assertEquals("strict", entries.single { it.name == "工具权限" }.detail)
        assertEquals("false", entries.single { it.name == "AI Credits" }.detail)
        assertEquals("CLI 默认值", entries.single { it.name == "执行模式" }.detail)
        assertEquals("1 条原生规则", entries.single { it.name == "权限 · deny" }.detail)
    }

    @Test
    fun invalidFilesAreNotInterpretedAsEmptyConfiguration() {
        assertNull(nativeAgyConfigEntries(AgyNativeConfigKind.MCP, """{"mcpServers":[]}"""))
        assertNull(nativeAgyConfigEntries(AgyNativeConfigKind.MCP, """{"mcpServers":{"x":"invalid"}}"""))
        assertNull(nativeAgyConfigEntries(AgyNativeConfigKind.SETTINGS, "[1]"))
        assertNotNull(nativeAgyConfigEntries(AgyNativeConfigKind.MCP, "{}"))
    }
}
