package ai.antigem.data.agent.dsh

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DshPermissionConfirmationTest {
    @Test fun nativeEffectiveValueWinsOverEchoedSelection() {
        val response = JsonObject(mapOf(
            "preset" to JsonPrimitive("danger-full-access"),
            "currentValue" to JsonPrimitive("workspace-write"),
        ))
        assertEquals("workspace-write", dshConfirmedPermissionPreset(response))
    }

    @Test fun emptyTransportSuccessOrEchoDoesNotConfirmPermission() {
        assertNull(dshConfirmedPermissionPreset(null))
        assertNull(dshConfirmedPermissionPreset(JsonObject(emptyMap())))
        assertNull(dshConfirmedPermissionPreset(JsonObject(mapOf("preset" to JsonPrimitive("danger-full-access")))))
        assertNull(dshConfirmedPermissionPreset(JsonObject(mapOf("currentValue" to JsonPrimitive(true)))))
        assertNull(dshConfirmedPermissionPreset(JsonObject(mapOf("currentValue" to JsonPrimitive(" ")))))
    }
}
