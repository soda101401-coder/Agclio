package ai.antigem.data.agent.acp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AgyNativeChildHistoryTest {
    private val root = "11111111-1111-1111-1111-111111111111"
    private val child = "22222222-2222-2222-2222-222222222222"
    private val other = "33333333-3333-3333-3333-333333333333"
    private fun record(id: String = child, state: String = "SUBAGENT_STATE_ALIVE") =
        Json.parseToJsonElement("""{"conversationId":"$id","state":"$state","subagentDescriptor":{"typeName":"research","role":"Researcher"}}""") as JsonObject
    private fun launch(sender: String = root, owner: String? = root, id: String = "call_1",
                       name: String = "invoke_subagent", args: String? = null) = buildJsonObject {
        put("sender", sender)
        put("content", "Inspect the repository")
        put("sourceMetadata", buildJsonObject {
            put("tool", buildJsonObject {
                if (owner != null) put("conversationId", owner)
                put("toolCall", buildJsonObject {
                    put("id", id)
                    put("name", name)
                    if (args != null) put("argumentsJson", args)
                })
            })
        })
    }

    @Test fun correlatesNativeParentAndLaunchingToolWithoutInventingRunningState() {
        val observed = correlateAgyNativeChild(root, child, record(), listOf(launch(), launch(name = "send_message")))
        assertNotNull(observed)
        assertEquals(child, observed?.sessionId)
        assertEquals("call_1", observed?.launchToolId)
        assertEquals("Researcher", observed?.role)
        assertEquals("SUBAGENT_STATE_ALIVE", observed?.nativeState)
    }

    @Test fun acceptsNativeLaunchWithMissingOptionalOwnerButNotConflictingOwner() {
        assertNotNull(correlateAgyNativeChild(root, child, record(), listOf(launch(owner = null))))
        assertNull(correlateAgyNativeChild(root, child, record(), listOf(launch(owner = other))))
        assertNull(correlateAgyNativeChild(root, child, record(), listOf(launch(sender = other))))
    }

    @Test fun rejectsWrongRecordRootOrAmbiguousLaunch() {
        assertNull(correlateAgyNativeChild(root, child, record(other), listOf(launch())))
        assertNull(correlateAgyNativeChild(root, root, record(root), listOf(launch())))
        assertNull(correlateAgyNativeChild(root, "../foreign", record(), listOf(launch())))
        assertNull(correlateAgyNativeChild(root, child, record(), listOf(launch(), launch(id = "call_2"))))
        assertNull(correlateAgyNativeChild(root, child, record(), emptyList()))
    }

    @Test fun onlyNativeSwarmAddCreatesAnAssociation() {
        assertNotNull(correlateAgyNativeChild(root, child, record(), listOf(launch(name = "swarm", args = """{"action":"add"}"""))))
        assertNull(correlateAgyNativeChild(root, child, record(), listOf(launch(name = "swarm", args = """{"action":"remove"}"""))))
        assertNull(correlateAgyNativeChild(root, child, record(), listOf(launch(name = "swarm"))))
    }

    @Test fun preservesKilledStateAsReportedByNativeRecord() {
        assertEquals("SUBAGENT_STATE_KILLED", correlateAgyNativeChild(root, child,
            record(state = "SUBAGENT_STATE_KILLED"), listOf(launch()))?.nativeState)
    }
}
