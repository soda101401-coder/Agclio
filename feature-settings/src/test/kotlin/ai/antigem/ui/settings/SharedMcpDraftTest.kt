package ai.antigem.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedMcpDraftTest {
    private fun json(url: String, name: String = "docs") =
        """{"mcpServers":{"$name":{"url":"$url"}}}"""

    @Test fun acceptsOneHttpsServerAsMetadataOnly() {
        val endpoint = "https://docs.example.org:8443/v1/mcp"
        assertEquals(SharedMcpDraft("docs", endpoint), parseSharedMcpDraft(json(endpoint)))
        assertEquals(SharedMcpDraft("docs", endpoint), parseSharedMcpDraft("""
            { "mcpServers": {
                "docs": { "url": "$endpoint" }
            } }
        """))
    }

    @Test fun refusesAmbiguousOrExecutableInput() {
        val url = "https://docs.example.org/mcp"
        val server = """{"url":"$url"}"""
        val raw = json(url)
        listOf(
            "", "not json", raw + raw, json(url, ""), json(url, "bad name"), json(url, "a".repeat(65)),
            """{"mcpServers":{}}""",
            """{"mcpServers":{"a":$server,"b":$server}}""",
            """{"mcpServers":{"docs":$server,"docs":$server}}""",
            """{"mcpServers":{"docs":{"url":"$url","url":"$url"}}}""",
            """{"mcpServers":{"docs":{"command":"node","args":["tool.js"]}}}""",
            raw.replace(server, """{"url":"$url","headers":{}}"""),
            raw.replace(server, """{"url":"$url","transport":"stdio"}"""),
            raw.replace(server, """{"url":"$url","scope":"all","enabled":true}"""),
            raw.dropLast(1) + ""","assignments":["DSH"]}""",
            raw + " ".repeat(4096), raw.replace("docs", "d\\u006fcs")
        ).forEach { assertNull(it, parseSharedMcpDraft(it)) }
    }

    @Test fun rejectsUnsafeOrMisleadingUrls() {
        listOf(
            "http://example.org/mcp", "file:///tmp/x", "https://", "https://localhost/mcp",
            "https://127.0.0.1", "https://[::1]/mcp", "https://host.local", "https://site.localhost",
            "https://one.test@two.test", "https://example.org?key=secret", "https://example.org#fragment",
            "https://example.org:0", "https://example.org:65536", "https://example.org:/mcp",
            "https://bad_name.org", "https://bad.org/..", "https://bad.org/%0a", "https://bad.org/\u202E",
            "https://bad.org/\\x", "https://bad.org/ a", "https://bad.org/" + "a".repeat(2049)
        ).forEach { assertNull(it, parseSharedMcpDraft(json(it))) }
    }
}
