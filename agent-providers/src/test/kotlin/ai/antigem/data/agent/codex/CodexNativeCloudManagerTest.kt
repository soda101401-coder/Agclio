package ai.antigem.data.agent.codex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class CodexNativeCloudManagerTest {
    @Test fun decodesNativeCatalogWithoutLegacyTaskIds() {
        val data = Json.parseToJsonElement("""{"account_id":"account_1","environments":[{"id":"env_1","name":"Project","workspace_shared":true}],"threads":{"data":[{"id":"thread_1","name":"Cloud chat","model":"gpt","status":{"type":"idle"}},{"id":"thread_1","preview":"duplicate"}]}}""").jsonObject
        val catalog = CodexNativeCloudManager.parseCatalog(data, 42)
        assertEquals("env_1", catalog.environments.single().id)
        assertTrue(catalog.environments.single().shared)
        assertEquals("thread_1", catalog.threads.single().id)
        assertEquals("idle", catalog.threads.single().status)
    }

    @Test(expected = IllegalStateException::class)
    fun rejectsLegacyTaskPayload() {
        CodexNativeCloudManager.parseCatalog(Json.parseToJsonElement("""{"account_id":"account_1","environments":[],"tasks":[]}""").jsonObject, 42)
    }

    @Test fun parsesNativeHistoryPage() {
        val data = Json.parseToJsonElement("""{"thread_id":"thread_1","data":[{"summary":{"type":"agent_message","text":"Hello"}},{"summary":null}],"next_cursor":"next"}""").jsonObject
        val history = CodexNativeCloudManager.parseHistory(data, "thread_1")
        assertEquals("Hello", history.items.first().text)
        assertEquals("unsupported", history.items.last().kind)
        assertEquals("next", history.nextCursor)
    }

    @Test(expected = IllegalStateException::class)
    fun rejectsHistoryFromAnotherThread() {
        CodexNativeCloudManager.parseHistory(Json.parseToJsonElement("""{"thread_id":"other","data":[]}""").jsonObject, "thread_1")
    }

    @Test fun preservesClientMessageIdentityForReconciliation() {
        val data = Json.parseToJsonElement("""{"thread_id":"thread_1","data":[{"summary":{"type":"user_message","client_id":"message_1","content":[{"type":"text","text":"hello"}]}}]}""").jsonObject
        val history = CodexNativeCloudManager.parseHistory(data, "thread_1")
        assertEquals("message_1", history.items.single().clientId)
        assertEquals("hello", history.items.single().text)
    }

    @Test fun reconcilesActiveTurnFromDurableHistory() {
        val data = Json.parseToJsonElement("""{"thread_id":"thread_1","data":[{"id":"turn_2","status":"in_progress"},{"id":"turn_1","status":"completed"}]}""").jsonObject
        assertEquals("turn_2", CodexNativeCloudManager.parseTurnState(data, "thread_1").activeTurnId)
    }

    @Test fun completedTurnDoesNotRemainActive() {
        val data = Json.parseToJsonElement("""{"thread_id":"thread_1","data":[{"id":"turn_1","status":"completed"}]}""").jsonObject
        assertNull(CodexNativeCloudManager.parseTurnState(data, "thread_1").activeTurnId)
    }
}
