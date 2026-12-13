package ai.antigem.ui.settings

import java.net.URI
import java.net.URISyntaxException

/** A candidate address only. No command, credential field or assignment. */
internal data class SharedMcpDraft(val name: String, val url: String)

internal const val MCP_DRAFT_EXAMPLE = """{"mcpServers":{"docs":{"url":"https://example.org/mcp"}}}"""
internal const val MCP_DRAFT_LIMIT = 4096

// Strict JSON subset: exactly one server and one URL field. Reject unknown/duplicate keys,
// including escaped keys, instead of letting a map decoder silently keep the last value.
private val singleServer = Regex(
    """\{\s*"mcpServers"\s*:\s*\{\s*"([A-Za-z0-9][A-Za-z0-9_-]{0,63})"\s*:\s*""" +
        """\{\s*"url"\s*:\s*"(https://[A-Za-z0-9.:-]+(?:/[A-Za-z0-9._~/-]*)?)"\s*\}\s*\}\s*\}"""
)
private val domainSuffix = Regex("[a-z]{2,63}")

internal fun parseSharedMcpDraft(raw: String): SharedMcpDraft? {
    if (raw.length > MCP_DRAFT_LIMIT || raw.any { it.code < 32 && it !in "\n\r\t" }) return null
    val (name, url) = singleServer.matchEntire(raw.trim(' ', '\t', '\r', '\n'))?.destructured ?: return null
    if (url.length > 2048) return null
    val uri = try { URI(url) } catch (_: URISyntaxException) { return null }
    // Syntax only: no DNS lookup, connection, discovery, or claim that a server is trusted.
    val host = uri.host?.lowercase() ?: return null
    val suffix = host.substringAfterLast('.', "")
    if (host.length > 253 || !domainSuffix.matches(suffix) || suffix in setOf("localhost", "local", "internal")) return null
    if (uri.rawAuthority.endsWith(':') || (uri.port != -1 && uri.port !in 1..65535)) return null
    if (uri.path.split('/').any { it == "." || it == ".." }) return null
    return SharedMcpDraft(name, url)
}
