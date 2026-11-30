package ai.antigem.data.agent.acp

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AgyNativeTasksTest {
    @Test fun rootRecordsKeepOnlyNativeTaskIdentityAndLifecycle() {
        val root = "root"
        val id = "$root/task-9"
        val start = buildJsonObject {
            put("step_index", 9); put("source", "MODEL"); put("type", "GENERIC"); put("status", "RUNNING")
            put("content", "Created At: t\nTool is running as a background task with task id: $id\nTask Description: secret\nTask logs are available at: private")
        }
        val finish = buildJsonObject {
            put("source", "SYSTEM"); put("type", "SYSTEM_MESSAGE")
            put("content", "[Message] timestamp=t sender=$id priority=HIGH content=Task id \"$id\" was canceled with result:\nsecret output")
        }
        assertEquals(id, projectAgyNativeTasks(root, listOf(start)).single().taskId)
        val result = projectAgyNativeTasks(root, listOf(start, finish)).single()
        assertEquals("原生记录：已取消", result.status)
        assertFalse(result.toString().contains("secret"))
        assertTrue(projectAgyNativeTasks("foreign", listOf(start, finish)).isEmpty())
        assertTrue(projectAgyNativeTasks(root, listOf(JsonObject(start + ("source" to JsonPrimitive("USER"))))).isEmpty())
    }
}
