package com.agclio.data.agent.extensions

import com.agclio.data.local.RustPublicServices.TeamMcpEndpoint
import com.agclio.domain.model.AgentKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamMcpTest {
    private val endpoint = TeamMcpEndpoint(
        url = "http://127.0.0.1:38123/api/mcp/team",
        headers = mapOf(
            "X-Agclio-Auth" to "1",
            "X-Agclio-Team-Session" to "sess-root-1",
            "X-Agclio-Team-Token" to "tok-secret-1",
        ),
    )

    @Test
    fun everyAgentKindProjectionUsesTheSameAuthenticatedEndpoint() {
        val agy = teamMcpConfig(endpoint, AgentKind.AGY)
        val claude = teamMcpConfig(endpoint, AgentKind.CLAUDE)
        val codex = teamMcpConfig(endpoint, AgentKind.CODEX)
        val openCode = teamMcpConfig(endpoint, AgentKind.OPENCODE)
        val dsh = teamMcpConfig(endpoint, AgentKind.DSH)

        assertEquals(endpoint.url, agy["serverUrl"]?.jsonPrimitive?.content)
        assertEquals(JsonPrimitive("http"), claude["type"])
        assertEquals(endpoint.url, claude["url"]?.jsonPrimitive?.content)
        assertEquals(endpoint.url, codex["url"]?.jsonPrimitive?.content)
        assertEquals(JsonPrimitive("remote"), openCode["type"])
        assertEquals(endpoint.url, openCode["url"]?.jsonPrimitive?.content)
        assertEquals(JsonPrimitive("streamable-http"), dsh["transport"])
        assertEquals(endpoint.url, dsh["url"]?.jsonPrimitive?.content)

        for (agent in AgentKind.entries) {
            val projected = teamMcpConfig(endpoint, agent)
            assertTrue("Expected match for $agent", teamMcpMatches(endpoint, agent, projected))
            assertTrue("Expected Agclio loopback detection for $agent", teamMcpLooksLikeAgclio(projected))
        }
    }

    @Test
    fun acpProjectionUsesExpectedNameUrlAndSortedHeaders() {
        val entry = teamMcpAcpEntry(endpoint)
        assertEquals("http", entry["type"]?.jsonPrimitive?.content)
        assertEquals(AGCLIO_TEAM_MCP_NAME, entry["name"]?.jsonPrimitive?.content)
        assertEquals(endpoint.url, entry["url"]?.jsonPrimitive?.content)
        val headerNames = entry["headers"]?.jsonArray?.map {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }
        assertEquals(
            listOf("X-Agclio-Auth", "X-Agclio-Team-Session", "X-Agclio-Team-Token"),
            headerNames,
        )
    }

    @Test
    fun teamMcpLooksLikeAgclioAcceptsOnlyLoopbackTeamEndpoint() {
        assertTrue(teamMcpLooksLikeAgclio(buildJsonObject { put("url", "http://127.0.0.1:41234/api/mcp/team") }))
        assertTrue(teamMcpLooksLikeAgclio(buildJsonObject { put("url", "https://localhost:8443/api/mcp/team/") }))
        assertTrue(teamMcpLooksLikeAgclio(buildJsonObject { put("serverUrl", "http://[::1]:38123/api/mcp/team") }))

        assertFalse(teamMcpLooksLikeAgclio(buildJsonObject { put("url", "http://127.0.0.1:38123/api/mcp/memory") }))
        assertFalse(teamMcpLooksLikeAgclio(buildJsonObject { put("url", "https://example.com/api/mcp/team") }))
        assertFalse(teamMcpLooksLikeAgclio(buildJsonObject { put("url", "ftp://127.0.0.1:38123/api/mcp/team") }))
        assertFalse(teamMcpLooksLikeAgclio(buildJsonObject { put("url", "not a valid uri") }))
    }

    @Test
    fun planLocalMcpActionCoversAttachRefreshConflictAndRemoval() {
        val current = teamMcpConfig(endpoint, AgentKind.CODEX)
        val stale = JsonObject(current + ("url" to JsonPrimitive("http://127.0.0.1:38999/api/mcp/team")))
        val foreign = buildJsonObject { put("url", "https://example.com/mcp") }

        assertEquals(
            LocalMcpAction.Upsert(endpoint, replacing = false),
            planLocalMcpAction<TeamMcpEndpoint>(
                expectedPath = "/api/mcp/team",
                matches = { endpoint, actual -> teamMcpMatches(endpoint, AgentKind.CODEX, actual) },
                shouldAttach = true,
                existingPresent = false,
                existingConfig = null,
                resolveEndpoint = { endpoint },
            ),
        )
        assertEquals(
            LocalMcpAction.NoOp,
            planLocalMcpAction<TeamMcpEndpoint>(
                expectedPath = "/api/mcp/team",
                matches = { endpoint, actual -> teamMcpMatches(endpoint, AgentKind.CODEX, actual) },
                shouldAttach = true,
                existingPresent = true,
                existingConfig = current,
                resolveEndpoint = { endpoint },
            ),
        )
        assertEquals(
            LocalMcpAction.Upsert(endpoint, replacing = true),
            planLocalMcpAction<TeamMcpEndpoint>(
                expectedPath = "/api/mcp/team",
                matches = { endpoint, actual -> teamMcpMatches(endpoint, AgentKind.CODEX, actual) },
                shouldAttach = true,
                existingPresent = true,
                existingConfig = stale,
                resolveEndpoint = { endpoint },
            ),
        )
        assertEquals(
            LocalMcpAction.NoOp,
            planLocalMcpAction<TeamMcpEndpoint>(
                expectedPath = "/api/mcp/team",
                matches = { endpoint, actual -> teamMcpMatches(endpoint, AgentKind.CODEX, actual) },
                shouldAttach = true,
                existingPresent = true,
                existingConfig = foreign,
                resolveEndpoint = { endpoint },
            ),
        )
        assertEquals(
            LocalMcpAction.NoOp,
            planLocalMcpAction<TeamMcpEndpoint>(
                expectedPath = "/api/mcp/team",
                matches = { endpoint, actual -> teamMcpMatches(endpoint, AgentKind.OPENCODE, actual) },
                shouldAttach = true,
                existingPresent = true,
                existingConfig = null,
                resolveEndpoint = { endpoint },
            ),
        )
        assertEquals(
            LocalMcpAction.NoOp,
            planLocalMcpAction<TeamMcpEndpoint>(
                expectedPath = "/api/mcp/team",
                matches = { endpoint, actual -> teamMcpMatches(endpoint, AgentKind.CLAUDE, actual) },
                shouldAttach = true,
                existingPresent = false,
                existingConfig = null,
                resolveEndpoint = { null },
            ),
        )
        assertEquals(
            LocalMcpAction.Remove,
            planLocalMcpAction<TeamMcpEndpoint>(
                expectedPath = "/api/mcp/team",
                matches = { endpoint, actual -> teamMcpMatches(endpoint, AgentKind.CLAUDE, actual) },
                shouldAttach = false,
                existingPresent = true,
                existingConfig = current,
                resolveEndpoint = { endpoint },
            ),
        )
        assertEquals(
            LocalMcpAction.NoOp,
            planLocalMcpAction<TeamMcpEndpoint>(
                expectedPath = "/api/mcp/team",
                matches = { endpoint, actual -> teamMcpMatches(endpoint, AgentKind.DSH, actual) },
                shouldAttach = false,
                existingPresent = true,
                existingConfig = current,
                isExistingEnabled = false,
                resolveEndpoint = { endpoint },
            ),
        )
    }

    @Test
    fun scopedTeamMcpNameIsolatesConcurrentActors() {
        assertEquals("agclio-team-1234abcd", scopedTeamMcpName("1234-abcd-5678"))
        assertEquals("agclio-team-session", scopedTeamMcpName("   ---   "))
    }
}
