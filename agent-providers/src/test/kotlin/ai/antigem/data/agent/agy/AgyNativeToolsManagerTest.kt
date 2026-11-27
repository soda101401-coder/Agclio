package ai.antigem.data.agent.agy

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class AgyNativeToolsManagerTest {
    @Test fun readsNativeInitWithoutConfusingLaterEvents() {
        val stream = """
            unrelated startup text
            {"event":"init","init":{"tools":["run_command","view_file","run_command"]}}
            {"event":"result","tools":["fake"]}
        """.trimIndent()
        assertEquals(listOf("run_command", "view_file"), AgyNativeToolsManager.parseCatalog(stream))
        assertNull(AgyNativeToolsManager.parseCatalog("""{"event":"init","init":{"tools":["ok",7]}}"""))
        assertNull(AgyNativeToolsManager.parseCatalog("""{"event":"result","tools":["fake"]}"""))
    }

    @Test fun usesNativeVendorMetadataAndExplicitEmptyFilter() {
        assertEquals(Json.parseToJsonElement("""{"antigravity":{"disabledTools":["read_file","run_command"]}}"""),
            AgyNativeToolsManager.sessionMetadata(listOf("run_command","read_file","run_command")))
        assertEquals(Json.parseToJsonElement("""{"antigravity":{"disabledTools":[]}}"""),
            AgyNativeToolsManager.sessionMetadata(emptyList()))
    }
}
