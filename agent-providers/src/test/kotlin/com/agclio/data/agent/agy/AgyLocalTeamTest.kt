package com.agclio.data.agent.agy

import com.agclio.data.agent.extensions.AGCLIO_TEAM_MCP_NAME
import com.agclio.data.agent.extensions.LocalMcpAction
import com.agclio.data.agent.extensions.planLocalMcpAction
import com.agclio.data.agent.extensions.teamMcpConfig
import com.agclio.data.agent.extensions.teamMcpMatches
import com.agclio.data.local.RustPublicServices.TeamMcpEndpoint
import com.agclio.domain.model.AgentKind
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgyLocalTeamTest {
    private val endpoint = TeamMcpEndpoint(
        url = "http://127.0.0.1:38123/api/mcp/team",
        headers = mapOf(
            "X-Agclio-Auth" to "1",
            "X-Agclio-Team-Session" to "sess-agy-1",
            "X-Agclio-Team-Token" to "tok-agy-1",
        ),
    )

    @Test
    fun parseAgyMcpConfigObjectDistinguishesNullEmptyAndCorrupt() {
        assertNull(parseAgyMcpConfigObject(null))
        assertNull(parseAgyMcpConfigObject("{invalid"))
        assertNull(parseAgyMcpConfigObject("""{"mcpServers": []}"""))

        val fromEmpty = parseAgyMcpConfigObject("   ")
        assertNotNull(fromEmpty)
        assertTrue(agyMcpServersOf(fromEmpty!!).isEmpty())

        val valid = parseAgyMcpConfigObject("""{"mcpServers":{"docs":{"serverUrl":"https://docs.example/mcp"}},"extra":true}""")
        assertNotNull(valid)
        assertEquals(JsonPrimitive(true), valid!!["extra"])
        assertTrue("docs" in agyMcpServersOf(valid))
    }

    @Test
    fun upsertAndRemovePreserveSiblingServersAndExtraFields() {
        val original = parseAgyMcpConfigObject(
            """{"mcpServers":{"user-mcp":{"command":"node","args":["srv.js"]}},"custom":42}"""
        )!!
        val teamEntry = teamMcpConfig(endpoint, AgentKind.AGY)

        val updated = withAgyMcpServer(original, AGCLIO_TEAM_MCP_NAME, teamEntry)
        assertEquals(JsonPrimitive(42), updated["custom"])
        val updatedServers = agyMcpServersOf(updated)
        assertTrue("user-mcp" in updatedServers)
        assertEquals(teamEntry, updatedServers[AGCLIO_TEAM_MCP_NAME])

        val cleaned = withoutAgyMcpServer(updated, AGCLIO_TEAM_MCP_NAME)
        assertEquals(JsonPrimitive(42), cleaned["custom"])
        val cleanedServers = agyMcpServersOf(cleaned)
        assertTrue("user-mcp" in cleanedServers)
        assertFalse(AGCLIO_TEAM_MCP_NAME in cleanedServers)
    }

    @Test
    fun agyMcpServerEnabledRespectsDisabledFlag() {
        assertTrue(agyMcpServerEnabled(null))
        assertTrue(agyMcpServerEnabled(buildJsonObject { put("serverUrl", endpoint.url) }))
        assertTrue(agyMcpServerEnabled(buildJsonObject { put("disabled", false) }))
        assertFalse(agyMcpServerEnabled(buildJsonObject { put("disabled", true) }))
    }

    @Test
    fun agyTeamMcpReconciliationProtectsUserEntryAndIsIdempotent() {
        val teamEntry = teamMcpConfig(endpoint, AgentKind.AGY)
        assertEquals(
            LocalMcpAction.Upsert(endpoint, replacing = false),
            planLocalMcpAction<TeamMcpEndpoint>(
                expectedPath = "/api/mcp/team",
                matches = { endpoint, actual -> teamMcpMatches(endpoint, AgentKind.AGY, actual) },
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
                matches = { endpoint, actual -> teamMcpMatches(endpoint, AgentKind.AGY, actual) },
                shouldAttach = true,
                existingPresent = true,
                existingConfig = teamEntry,
                isExistingEnabled = agyMcpServerEnabled(teamEntry),
                resolveEndpoint = { endpoint },
            ),
        )

        val userEntry = buildJsonObject {
            put("serverUrl", "https://custom.example.com/mcp")
        }
        assertEquals(
            LocalMcpAction.NoOp,
            planLocalMcpAction<TeamMcpEndpoint>(
                expectedPath = "/api/mcp/team",
                matches = { endpoint, actual -> teamMcpMatches(endpoint, AgentKind.AGY, actual) },
                shouldAttach = true,
                existingPresent = true,
                existingConfig = userEntry,
                resolveEndpoint = { endpoint },
            ),
        )
        assertEquals(
            LocalMcpAction.Remove,
            planLocalMcpAction<TeamMcpEndpoint>(
                expectedPath = "/api/mcp/team",
                matches = { endpoint, actual -> teamMcpMatches(endpoint, AgentKind.AGY, actual) },
                shouldAttach = false,
                existingPresent = true,
                existingConfig = teamEntry,
                isExistingEnabled = true,
                resolveEndpoint = { null },
            ),
        )
    }
}
