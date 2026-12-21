package ai.antigem.data.agent.dsh

import ai.antigem.data.local.RustPublicServices.TeamMcpEndpoint
import ai.antigem.protocol.dsh.DshSettingsNamespace
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DshTeamMcpRemovalTest {
    private val name = "agclio_team_session-"
    private val endpoint = TeamMcpEndpoint(
        url = "http://127.0.0.1:41023/api/mcp/team",
        headers = mapOf("X-Agclio-Team-Session" to "fixture-owner", "X-Agclio-Team-Token" to "fixture-token"),
    )
    private val row = Json.parseToJsonElement("""
        {
          "transport": "streamable-http",
          "url": "http://127.0.0.1:41023/api/mcp/team",
          "headers": { "X-Agclio-Team-Session": "fixture-owner", "X-Agclio-Team-Token": "fixture-token" },
          "enabled": true
        }
    """).jsonObject

    private fun servers(config: JsonObject) = JsonObject(mapOf("servers" to JsonObject(mapOf(name to config))))
    private val settings = DshSettingsNamespace(
        ns = "mcp-manager",
        revision = 23,
        value = servers(JsonObject(row + ("startupTimeoutMs" to JsonPrimitive(12_000)))),
        base = JsonObject(emptyMap()),
        user = servers(row),
    )

    @Test
    fun appliesRemovalAtTheRevisionOfTheExactOwnedOverride() {
        assertEquals(23, dshTeamMcpRemovalRevision(settings, name, endpoint))
    }

    @Test
    fun oldTeardownCannotDeleteAReplacementWithTheSameNameAndAddress() {
        val other = endpoint.copy(headers = endpoint.headers + ("X-Agclio-Team-Token" to "fixture-replacement"))
        assertNull(dshTeamMcpRemovalRevision(settings, name, other))
    }

    @Test
    fun doesNotDeleteManuallyModifiedOrInheritedRows() {
        assertNull(dshTeamMcpRemovalRevision(
            settings.copy(user = servers(JsonObject(row + ("enabled" to JsonPrimitive(false))))), name, endpoint,
        ))
        assertNull(dshTeamMcpRemovalRevision(
            settings.copy(user = servers(JsonObject(row + ("startupTimeoutMs" to JsonPrimitive(4500))))), name, endpoint,
        ))
        assertNull(dshTeamMcpRemovalRevision(settings.copy(base = servers(row)), name, endpoint))
    }

    @Test
    fun doesNotGuessWhenNativeOwnershipOrRevisionIsUnavailable() {
        for (snapshot in listOf(settings.copy(user = null), settings.copy(user = JsonObject(emptyMap())),
            settings.copy(base = null), settings.copy(revision = null), settings.copy(writable = false),
        )) {
            assertNull(dshTeamMcpRemovalRevision(snapshot, name, endpoint))
        }
    }
}
