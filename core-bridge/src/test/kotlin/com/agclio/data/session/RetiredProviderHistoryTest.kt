package com.agclio.data.session

import com.agclio.data.agent.AgentConnection
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

class RetiredProviderHistoryTest {
    @Test fun legacyHistoryStillDecodesButCannotAdvertiseExecution() {
        val key = SessionRuntimeJson.decodeFromString(SessionKey.serializer(),
            """{"profile":"default","provider":"paseo","conversationId":"old"}""")
        assertEquals(ProviderId.PASEO, key.provider)
        val snapshot = SessionSnapshot(key = key, runState = RunState(phase = RunPhase.RUNNING))
        val controls = snapshot.projectChatControls(AgentConnection.READY, emptyList(), "")
        assertFalse(controls.canQueue)
        assertFalse(controls.canSteer)
        assertFalse(controls.canSend)
        assertEquals(JsonObject(emptyMap()), JsonObject(emptyMap()).withNativeDeliveryId(key.provider, "old-intent"))
    }
}
