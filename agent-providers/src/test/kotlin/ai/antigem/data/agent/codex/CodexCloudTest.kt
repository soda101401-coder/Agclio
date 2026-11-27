package ai.antigem.data.agent.codex

import org.junit.Assert.*
import org.junit.Test

class CodexCloudTest {
    @Test fun readsCloudTaskPage() {
        val page = CodexCloud.parsePage("""{"tasks":[{"id":"task_1","status":"ready","environment_id":"env_1","attempt_total":2,"summary":{"files_changed":1,"lines_added":2,"lines_removed":0},"extra":true}],"cursor":"next"}""")
        assertEquals("next", page.cursor)
        assertEquals("env_1", page.tasks.single().environmentId)
        assertEquals(2, page.tasks.single().attemptTotal)
        assertEquals("1", page.tasks.single().summary?.get("files_changed").toString())
    }
}
