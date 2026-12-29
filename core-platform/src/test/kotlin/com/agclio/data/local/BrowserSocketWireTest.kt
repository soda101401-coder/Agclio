package com.agclio.data.local

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BrowserSocketWireTest {
    private fun request(id: Long, profile: String = "work", kind: String = "androidBrowser",
        runtime: String = "app:linux:other", thread: String = "native-room-123", generation: String = "67",
        turn: String = "turn-native", provider: String = "codex"): String =
        JSONObject().put("id", id).put("request", JSONObject()
            .put("kind", kind).put("profile", profile).put("provider", provider)
            .put("runtimeId", runtime).put("conversationId", thread)
            .put("intent", JSONObject().put("generation", generation).put("turnId", turn)
                .put("tool", "browser_click").put("args", JSONObject().put("x", 32)))).toString()

    private fun BrowserSocketWire.command(id: Long) = read(request(id)) as BrowserSocketWire.Command

    @Test fun actualNativeOwnerAndTurnArePreservedWithoutFocusFallback() {
        val wire = BrowserSocketWire("work", "bridge-A")
        val command = wire.read(request(1, provider = "opencode")) as BrowserSocketWire.Command
        assertEquals(RuntimeBridgeHooks.BrowserSessionOwner(
            "work", "opencode", "app:linux:other", "native-room-123", "67", "bridge-A"), command.owner)
        assertEquals("turn-native", command.turnId)
        assertEquals("browser_click", command.tool)
        assertEquals(32, command.args.getInt("x"))
    }

    @Test fun parallelReceiptsCannotBeReplayedOrRemappedToAnotherRequest() {
        val wire = BrowserSocketWire("work", "bridge-A")
        val first = wire.command(1)
        val second = wire.command(2)
        val registryReceipt = browserUnknownOutcome().put("id", 999)
        val result = JSONObject(wire.reply(second, registryReceipt)!!)
        assertEquals(999L, registryReceipt.getLong("id"))
        assertEquals(2L, result.getLong("id"))
        assertTrue(result.getBoolean("isError"))
        assertEquals(1L, JSONObject(wire.reply(first, browserUnknownOutcome())!!).getLong("id"))
        assertNull(wire.reply(first, browserUnknownOutcome()))
        assertThrows(IllegalStateException::class.java) { wire.command(1) }
        assertThrows(IllegalStateException::class.java) { wire.command(4) }
        assertEquals(3L, wire.command(3).id)
    }

    @Test fun cancelRevokesOnlyExactIdAndTerminalReceiptIsAnError() {
        val wire = BrowserSocketWire("work", "bridge-A")
        val first = wire.command(1)
        val second = wire.read(request(2, thread = "other-room")) as BrowserSocketWire.Command
        assertEquals(BrowserSocketWire.Cancel(1), wire.read("""{"cancel":1}"""))
        val canceled = JSONObject(wire.reply(first, JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "must not publish"))))!!)
        assertTrue(canceled.getBoolean("isError"))
        assertFalse(canceled.toString().contains("must not publish"))
        assertNull(wire.reply(first, browserUnknownOutcome()))
        assertNotNull(wire.reply(second, browserUnknownOutcome()))
        assertEquals(BrowserSocketWire.Cancel(2), wire.read("""{"cancel":2}"""))
        assertThrows(IllegalStateException::class.java) { wire.read("""{"cancel":3}""") }
        assertEquals(3L, wire.command(3).id)
    }

    @Test fun inFlightLimitAndCancellationAreBoundToNativeLink() {
        val wire = BrowserSocketWire("work", "bridge-A")
        (1L..16L).forEach { wire.command(it) }
        assertThrows(IllegalStateException::class.java) { wire.command(17) }
        wire.read("""{"cancel":1}""")
        assertEquals(17L, wire.command(17).id)
    }

    @Test fun profileKindAndNativeOwnershipAreNotOptional() {
        val wire = BrowserSocketWire("work", "bridge-A")
        for (invalid in listOf(
            request(1, profile = "personal"), request(1, kind = "androidPhone"),
            request(1, runtime = ""), request(1, thread = ""), request(1, generation = ""),
            request(1, turn = ""), request(1, provider = ""),
        )) {
            assertThrows(IllegalStateException::class.java) { wire.read(invalid) }
        }
        assertEquals(1L, wire.command(1).id)
    }

    @Test fun browserImageAndErrorReceiptRemainNativeMcpContent() {
        val wire = BrowserSocketWire("work", "bridge-A")
        val command = wire.command(1)
        val image = JSONObject().put("type", "image").put("mimeType", "image/jpeg").put("data", "AA==")
        val text = JSONObject().put("type", "text").put("text", "Rendered tab")
        val result = JSONObject(wire.reply(command, JSONObject().put("content", JSONArray().put(image).put(text)))!!)
        assertEquals("image", result.getJSONArray("content").getJSONObject(0).getString("type"))
        assertEquals("AA==", result.getJSONArray("content").getJSONObject(0).getString("data"))
        assertEquals("Rendered tab", result.getJSONArray("content").getJSONObject(1).getString("text"))
    }
    @Test fun restartedBridgeNeverReusesPriorNativeOwnerGeneration() {
        val previous = BrowserSocketWire("work", "bridge-A").command(1)
        val current = BrowserSocketWire("work", "bridge-B").command(1)
        assertEquals(previous.owner.generation, current.owner.generation)
        assertEquals(previous.owner.conversationId, current.owner.conversationId)
        assertNotEquals(previous.owner, current.owner)
    }

    @Test fun devProjectionUsesOnlyAuthenticatedIntentNotModelArguments() {
        val wire = BrowserSocketWire("work", "bridge-A")
        val modelArgs = JSONObject(request(1))
        modelArgs.getJSONObject("request").getJSONObject("intent").getJSONObject("args")
            .put("devPreview", JSONObject().put("id", "spoof").put("revision", 999))
        val plain = wire.read(modelArgs.toString()) as BrowserSocketWire.Command
        assertNull(plain.devPreview)
        val scoped = JSONObject(request(2))
        scoped.getJSONObject("request").getJSONObject("intent")
            .put("devPreview", JSONObject().put("id", "preview-native").put("revision", 12))
        val dev = wire.read(scoped.toString()) as BrowserSocketWire.Command
        assertEquals(RuntimeBridgeHooks.BrowserDevLease("preview-native", 12), dev.devPreview)
        assertEquals(plain.owner, dev.owner)
    }

    @Test fun malformedDevLeaseDoesNotBecomeBrowserFallback() {
        val wire = BrowserSocketWire("work", "bridge-A")
        for (bad in listOf(
            JSONObject().put("id", "").put("revision", 1),
            JSONObject().put("id", "preview").put("revision", 0),
            JSONObject().put("id", "preview").put("revision", 1.1),
            JSONObject().put("id", "preview").put("revision", "1"),
            JSONObject().put("id", "preview"),
        )) {
            val frame = JSONObject(request(1))
            frame.getJSONObject("request").getJSONObject("intent").put("devPreview", bad)
            assertThrows(IllegalStateException::class.java) { wire.read(frame.toString()) }
        }
        assertEquals(1L, wire.command(1).id)
    }

}
