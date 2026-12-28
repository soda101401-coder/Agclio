package com.agclio.data.session

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaseoHostsClientTest {

    @Test
    fun `decodes paseo hosts list response from rust control plane`() {
        val raw = """
            {
              "hosts": [
                {
                  "id": "paseo_abc123",
                  "label": "MacBook Pro",
                  "endpoint": "relay://relay.paseo.sh/abc",
                  "securityMode": "protected",
                  "phase": "connected",
                  "hostname": "mbp-local",
                  "daemonVersion": "0.14.2",
                  "serverId": "srv_1",
                  "addedAtMs": 1735300000000,
                  "lastConnectedAtMs": 1735300010000
                }
              ]
            }
        """.trimIndent()

        val parsed = SessionRuntimeJson.decodeFromString(PaseoHostsListResponse.serializer(), raw)
        assertEquals(1, parsed.hosts.size)
        val host = parsed.hosts.single()
        assertEquals("paseo_abc123", host.id)
        assertEquals("MacBook Pro", host.label)
        assertEquals(PaseoSecurityMode.PROTECTED, host.securityMode)
        assertEquals(PaseoHostPhase.CONNECTED, host.phase)
        assertEquals("mbp-local", host.hostname)
    }

    @Test
    fun `provider id paseo satisfies policy and delivery wire contracts`() {
        assertEquals("paseo", ProviderId.PASEO.wire)
        assertEquals(RustProviderSessionPolicy.DEFAULT, RustProviderSessionPolicy.forProvider(ProviderId.PASEO))

        val withId = JsonObject(emptyMap()).withNativeDeliveryId(ProviderId.PASEO, "req-42")
        assertEquals(JsonPrimitive("req-42"), withId["requestId"])

        val running = SessionSnapshot(
            key = SessionKey("default", ProviderId.PASEO, "paseo-session-1"),
            runState = RunState(phase = RunPhase.RUNNING),
        )
        assertFalse(running.canSteerNow(null))
        assertTrue(running.canQueueNow(null))
    }
}
