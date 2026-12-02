package ai.antigem.data.memory

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class MemoryInventoryTest {
    private fun decode(source: String) = MemoryBridgeClient.decodeInventory(Json.parseToJsonElement(source).jsonObject)
    @Test fun acceptsExplicitEmptyInventory() {
        assertTrue(decode("""{"root":"/home/.antigem/memory","memories":[]}""").second.isEmpty())
    }
    @Test fun rejectsUnknownOrMalformedInventoryRatherThanReturningEmpty() {
        for (source in listOf(
            """{"root":"/home/.antigem/memory"}""",
            """{"root":"/home/.antigem/memory","memories":null}""",
            """{"root":"/home/.antigem/memory","memories":[{}]}""",
            """{"memories":[]}"""
        )) assertTrue(runCatching { decode(source) }.isFailure)
    }
    @Test fun rejectsDuplicateRecordIdentity() {
        val note = """{"id":"global/note.md","file":"note.md","scope":"global","text":"x"}"""
        assertEquals(1, decode("""{"root":"/home/.antigem/memory","memories":[$note]}""").second.size)
        assertTrue(runCatching { decode("""{"root":"/home/.antigem/memory","memories":[$note,$note]}""") }.isFailure)
    }
}
