package com.agclio.ui.settings
import org.junit.Assert.*
import org.junit.Test
class SharedMcpImportTest {
    @Test fun urlAndFullConfiguration(){
        assertEquals("docs-example-org",parseSharedMcpImport("https://docs.example.org/mcp")!!.single().name)
        val entries=parseSharedMcpImport("""{"mcpServers":{"files":{"command":"npx","args":["-y","name with spaces",""],"env":{"KEY":"token"}},"docs":{"type":"http","url":"https://docs.example.org/mcp","headers":{"Authorization":"Bearer token"}}}}""")!!
        assertEquals(2,entries.size);assertEquals(listOf("npx","-y","name with spaces",""),entries[0].command);assertEquals("token",entries[0].env["KEY"]);assertEquals("Bearer token",entries[1].headers["Authorization"])
        assertEquals("docs",parseSharedMcpImport("""{"context_servers":{"docs":{"url":"https://docs.example.org"}}}""")!!.single().name)
    }
    @Test fun nativeConfigShapes() {
       assertEquals(listOf("npx","cli"),parseSharedMcpImport("""{"mcp":{"a":{"type":"local","command":["npx","cli"],"environment":{"X":"Y"},"enabled":true}}}""")!!.single().command)
       assertEquals("https://docs.example.org/mcp",parseSharedMcpImport("""{"mcpServers":{"a":{"serverUrl":"https://docs.example.org/mcp"}}}""")!!.single().url)
       assertEquals("secret",parseSharedMcpImport("""{"mcp_servers":{"a":{"url":"https://docs.example.org/mcp","http_headers":{"X":"secret"},"disabled":false}}}""")!!.single().headers["X"])
       assertEquals(emptyList<McpImportEntry>(),parseSharedMcpImport("""{"mcp":{"a":{"url":"https://docs.example.org/mcp","enabled":false}}}"""))
    }
    @Test fun metadataDoesNotBecomeCommandOrApproval(){
        val entry=parseSharedMcpImport("""{"mcpServers":{"active":{"command":"npx","args":["tool"],"description":"read docs","timeout":1.5e3,"alwaysAllow":["read","write"],"_meta":{"extra":null},"cwd":null},"disabled":{"disabled":true,"command":"never-run","cwd":"/another/project"}}}""")!!.single()
        assertEquals("active",entry.name)
        assertEquals(listOf("npx","tool"),entry.command)
        assertEquals(emptyMap<String,String>(),entry.env)
        assertEquals(emptyMap<String,String>(),entry.headers)
    }
    @Test fun requirePortableExecutionAndUnambiguousActivation(){
        listOf(
            """{"x":{"command":"npx","cwd":"/another/project"}}""",
            """{"x":{"command":"npx","enabled":true,"disabled":true}}""",
            """{"x":{"command":"npx","enabled":"false"}}""",
            """{"x":{"command":"npx","timeout":01}}""",
            """{"x":{"command":"npx","metadata":{"x":null,"x":1}}}""",
        ).forEach{assertNull(it,parseSharedMcpImport(it))}
    }
    @Test fun rejectDuplicateMixedAndUnsupported(){
        listOf("""{"mcpServers":{"x":{"url":"https://x.org","url":"https://y.org"}}}""", """{"x":{"url":"https://x.org"},"X":{"url":"https://y.org"}}""", """{"x":{"command":"npx","url":"https://x.org"}}""", """{"x":{"url":"https://x.org","headers":{"X":"a","x":"b"}}}""", """{"x":{"command":"npx","args":[12]}}""", """{"x":{"url":"https://x.org","assignments":["codex"]}}""", "https://x.org@other.org", "file:///tmp/a", "https://x.org:65536", "https://x.org#ignored", """{"x":{"url":"https://x.org","headers":{"X":"a\r\nb"}}}""").forEach{assertNull(it,parseSharedMcpImport(it))}
    }
}
