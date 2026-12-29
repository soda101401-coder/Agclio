package com.agclio.data.session

import com.agclio.domain.model.SupplementDelivery
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlinx.serialization.json.*

class AgySupplementReceiptTest {
    private val key = SessionKey("default", ProviderId.AGY, "cascade")
    private fun snapshot(queued: String? = null, terminal: String? = null, clear: Boolean = false,
                         complete: Boolean = true, generation: Int = 9): SessionSnapshot {
        val ext = buildJsonObject {
            put("agyHub", buildJsonObject { put("runtimeId", "app:linux"); put("generation", generation) })
            put("agyQueueObservedEpoch", 1L); put("agyQueueComplete", complete)
            put("agyQueuedSlots", buildJsonArray {
                if (queued != null) add(buildJsonObject { put("clientMessageId", queued) })
            })
            if (terminal != null) {
                put("teamTurnReceipt", buildJsonObject {
                    put("turnId", terminal); put("runtimeId", "app:linux"); put("generation", generation); put("status","COMPLETED")
                })
                if (clear) put("agySupplementTerminalUnqueued", buildJsonObject {
                    put("turnId", terminal); put("runtimeId", "app:linux"); put("generation", generation)
                })
            }
        }
        return SessionSnapshot(key, bridgeEpoch = 1, nativeExt = ext)
    }

    @Test fun terminalMustMatchSupplementAndQueueObservation() {
        val owner = snapshot().agySupplementOwner()!!
        fun delivery(s: SessionSnapshot, before: SupplementDelivery = SupplementDelivery.WAITING_FOR_AGENT) =
            s.agySupplementDelivery(owner, "extra", before)
        assertEquals(SupplementDelivery.WAITING_FOR_AGENT, delivery(snapshot(terminal = "previous", clear = true)))
        assertEquals(SupplementDelivery.WAITING_FOR_AGENT, delivery(snapshot(terminal = "extra")))
        assertEquals(SupplementDelivery.WAITING_FOR_AGENT, delivery(snapshot(terminal = "extra", clear = true, complete = false)))
        assertEquals(SupplementDelivery.QUEUED, delivery(snapshot(queued = "extra", terminal = "extra", clear = true)))
        assertEquals(SupplementDelivery.UNCONFIRMED, delivery(snapshot(terminal = "extra", clear = true)))
        assertEquals(SupplementDelivery.WAITING_FOR_AGENT, delivery(snapshot(terminal = "extra", clear = true, generation = 10)))
        val echoed = snapshot(terminal = "extra", clear = true).copy(messages = listOf(
            SessionMessage(id = "step:1", role = "user", text = "echo", meta = buildJsonObject { put("clientMessageId","extra") })
        ))
        assertEquals(SupplementDelivery.WAITING_FOR_AGENT, delivery(echoed))
    }
}
