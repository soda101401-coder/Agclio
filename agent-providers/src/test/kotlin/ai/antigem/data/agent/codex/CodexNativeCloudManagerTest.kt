package ai.antigem.data.agent.codex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class CodexNativeCloudManagerTest {
    @Test fun decodesNativeCatalogWithoutLegacyTaskIds() {
        val data = Json.parseToJsonElement("""{"environments":[{"id":"env_1","name":"Project","workspace_shared":true}],"threads":{"data":[{"id":"thread_1","name":"Cloud chat","model":"gpt","status":{"type":"idle"}},{"id":"thread_1","preview":"duplicate"}]}}""").jsonObject
        val catalog = CodexNativeCloudManager.parseCatalog(data)
        assertEquals("env_1", catalog.environments.single().id)
        assertTrue(catalog.environments.single().shared)
        assertEquals("thread_1", catalog.threads.single().id)
        assertEquals("idle", catalog.threads.single().status)
    }

    @Test(expected = IllegalStateException::class)
    fun rejectsLegacyTaskPayload() {
        CodexNativeCloudManager.parseCatalog(Json.parseToJsonElement("""{"environments":[],"tasks":[]}""").jsonObject)
    }
}
