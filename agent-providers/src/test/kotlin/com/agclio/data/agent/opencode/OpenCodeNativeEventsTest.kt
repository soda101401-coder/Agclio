package com.agclio.data.agent.opencode

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenCodeNativeEventsTest {
    @Test fun ownerScopedInventoryDoesNotRequireConversation() {
        val frame=buildJsonObject {
            put("id","native-event")
            put("runtimeId","runtime-a")
            put("generation","generation-a")
            put("directory","/root")
            put("field","openCodeSlashChange")
            put("eventType","skill.updated")
        }
        val marker=parseInventoryFrame(frame,"openCodeSlashChange","runtime-a","generation-a","/root")
        assertEquals(OpenCodeInventoryChange("native-event","runtime-a","generation-a","/root","skill.updated","/root"),marker)
        assertNull(parseInventoryFrame(frame,"openCodeCatalogChange","runtime-a","generation-a","/root"))
        assertNull(parseInventoryFrame(frame,"openCodeSlashChange","runtime-b","generation-a","/root"))
        assertNull(parseInventoryFrame(frame,"openCodeSlashChange","runtime-a","generation-b","/root"))
    }

    @Test fun resyncOnlyInvalidatesTheExactRuntimeGeneration() {
        val frame=buildJsonObject {
            put("type","resync")
            put("runtimeId","runtime-a")
            put("generation","generation-a")
        }
        assertEquals("resync",parseInventoryFrame(frame,"openCodeCatalogChange","runtime-a","generation-a","/root")?.eventType)
        assertNull(parseInventoryFrame(frame,"openCodeCatalogChange","runtime-a","generation-b","/root"))
    }
}
