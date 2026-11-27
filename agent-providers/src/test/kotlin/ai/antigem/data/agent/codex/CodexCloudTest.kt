package ai.antigem.data.agent.codex

import org.junit.Assert.*
import org.junit.Test

class CodexCloudTest {
    @Test fun readsCloudTaskPage() {
        val page = CodexCloud.parsePage("""{"tasks":[{"id":"task_1","status":"ready","environment_id":"env_1","attempt_total":2,"extra":true}],"cursor":"next"}""")
        assertEquals("next", page.cursor)
        assertEquals("env_1", page.tasks.single().environmentId)
        assertEquals(2, page.tasks.single().attemptTotal)
    }
}
