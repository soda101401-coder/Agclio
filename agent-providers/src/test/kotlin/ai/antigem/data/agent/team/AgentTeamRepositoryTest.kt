package ai.antigem.data.agent.team

import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentTeamRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private val reply = """
        {"roles":[{"config":{"id":"docs","displayName":"Docs Writer","agentKind":"AGY",
         "modelId":"native","acpProviderId":"acp-docs","enabled":true},
         "markdown":"# Docs\nFrom the bridge","description":"Native description"}],
         "settings":{"maxDepth":4},"syncedAtMs":12,"draftTemplate":"# {title}\n> {intro}\n","changedId":"docs"}
    """.trimIndent()

    @Test
    fun settingsOnlyProjectsRustRepliesAndNeverCreatesLocalRoleFiles() = runBlocking {
        val calls = mutableListOf<JsonObject>()
        val dir = tmp.newFolder("client").resolve("roles")
        val repo = AgentTeamRepository("work", dir) { request, host ->
            assertNull(host)
            calls += request
            when (request.getValue("action").jsonPrimitive.content) {
                "list" -> json(reply)
                "set_depth" -> json("""{"settings":{"maxDepth":5}}""")
                "enable" -> null
                else -> error("unexpected request")
            }
        }
        val role = repo.syncFromDisk().single()
        assertEquals("work", calls.first().getValue("profile").jsonPrimitive.content)
        assertEquals("list", calls.first().getValue("action").jsonPrimitive.content)
        assertEquals("From the bridge", role.markdownContent.substringAfter('\n'))
        assertEquals(4, repo.teamSettings.value.maxDepth)
        assertFalse(dir.exists())
        assertTrue(runCatching { repo.setRoleEnabled(role, true) }.isFailure)
        assertEquals("# Docs\nFrom the bridge", calls.last().getValue("viewed_markdown").jsonPrimitive.content)
        assertEquals(role, repo.roles.value.single())
        assertEquals(5, repo.updateTeamSettings(8).getOrThrow().maxDepth)
        assertEquals("8", calls.last().getValue("max_depth").jsonPrimitive.content)
        assertFalse(dir.exists())
    }

    @Test
    fun nativeLookupDoesNotSubstituteTheUIProjection() = runBlocking {
        var enabled = true
        val repo = AgentTeamRepository("profile-b", tmp.newFolder("fixture")) { request, _ ->
            assertEquals("profile-b", request.getValue("profile").jsonPrimitive.content)
            when (request["action"]?.jsonPrimitive?.contentOrNull) {
                "list" -> json(reply)
                "lookup" -> if (enabled) json(reply) else
                    json("""{"roles":[],"settings":{"maxDepth":4},"syncedAtMs":13,"draftTemplate":"{title}{intro}"}""")
                else -> error("unexpected request")
            }
        }
        assertEquals("acp-docs", repo.listProfiles(AgentKind.AGY).single().acpProviderId)
        assertTrue(repo.roles.value.isEmpty())
        repo.syncFromDisk()
        enabled = false
        assertTrue(repo.listProfiles(AgentKind.AGY).isEmpty())
        assertTrue(repo.roles.value.single().config.enabled)
    }
}
