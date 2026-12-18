package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshModelSelection
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class DshSessionControlProjectionTest {
    private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test fun projectsForwardAndReverseFromNativePendingAndActive() {
        val p = DshSessionControlProjection()
        assertTrue(p.acceptBaseline(obj("""{"kind":"sequenced","asOfSeq":1,"values":{"plan":{"active":false,"pending":false}}}""")))
        assertTrue(p.acceptChange(obj("""{"seq":2,"changes":[{"key":"plan","val":{"active":false,"pending":true}}]}""")))
        assertEquals(DshPlanMode(false, true), p.plan)
        assertTrue(p.plan!!.target)
        assertTrue(p.acceptChange(obj("""{"seq":3,"changes":[{"key":"plan","val":{"active":true,"pending":false}}]}""")))
        assertTrue(p.plan!!.active)
        assertTrue(p.acceptChange(obj("""{"seq":4,"changes":[{"key":"plan","val":{"active":true,"pending":true}}]}""")))
        assertFalse(p.plan!!.target)
        assertTrue(p.plan!!.active)
        assertTrue(p.acceptChange(obj("""{"seq":5,"changes":[{"key":"plan","val":{"active":false,"pending":false}}]}""")))
        assertFalse(p.plan!!.active)
    }

    @Test fun newestProjectionWinsOverBacklogAndOldRuntimeFrames() {
        val p = DshSessionControlProjection()
        assertTrue(p.acceptBaseline(obj("""{"kind":"sequenced","asOfSeq":12,"values":{"plan":{"active":true,"pending":false}}}""")))
        assertFalse(p.acceptChange(obj("""{"seq":11,"changes":[{"key":"plan","val":{"active":false,"pending":true}}]}""")))
        assertTrue(p.acceptChange(obj("""{"seq":14,"changes":[{"key":"plan","val":{"active":true,"pending":true}}]}""")))
        assertFalse(p.acceptChange(obj("""{"seq":13,"changes":[{"key":"plan","val":{"active":true,"pending":false}}]}""")))
        assertFalse(p.acceptBaseline(obj("""{"kind":"sequenced","asOfSeq":12,"values":{}}""")))
        p.acceptLegacyEvent("plan/mode", obj("""{"active":false}"""), false)
        assertEquals(DshPlanMode(true, true), p.plan)
        val other = DshSessionControlProjection()
        assertFalse(other.acceptChange(obj("""{"seq":99,"changes":[{"key":"plan","val":{"active":true}}]}""")))
        assertNull(other.plan)
    }

    @Test fun doesNotInterpretUnverifiedOrMalformedState() {
        val p = DshSessionControlProjection()
        assertFalse(p.acceptBaseline(obj("""{"kind":"migration-required","asOfSeq":4,"values":{"plan":{"active":true}}}""")))
        assertNull(p.plan)
        assertTrue(p.acceptBaseline(obj("""{"kind":"sequenced","asOfSeq":4,"values":{"plan":{"active":"true"}}}""")))
        assertNull(p.plan)
    }

    @Test fun followSnapshotWinsOverItsOwnHistoryWithoutLiveProjection() {
        val p = DshSessionControlProjection()
        p.acceptOpening(obj("""{"values":{"plan":{"active":false,"pending":false},"permissions":{"currentValue":"workspace-write"}}}"""))
        p.acceptLegacyEvent("plan/mode", obj("""{"active":true}"""), true)
        p.acceptLegacyEvent("permission/preset", obj("""{"preset":"read-only"}"""), true)
        assertFalse(p.plan!!.active)
        assertEquals("workspace-write", p.permission)
        p.acceptLegacyEvent("plan/mode", obj("""{"active":true}"""), false)
        assertTrue(p.plan!!.active)
        val q = DshSessionControlProjection()
        q.acceptLegacyEvent("plan/mode", obj("""{"active":true}"""), true)
        q.acceptLegacyEvent("plan/mode", obj("""{"active":false}"""), true)
        assertFalse(q.plan!!.active)
    }

    @Test fun alignsCurrentPermissionAndNextModelButNeverUsesLastUsed() {
        val p = DshSessionControlProjection()
        p.acceptBaseline(obj("""{"kind":"sequenced","asOfSeq":1,"values":{"permissions":{"currentValue":"workspace-write"},"modelSelection":{"next":null,"lastUsed":{"provider":"p","model":"old"}}}}"""))
        assertEquals("workspace-write", p.permission)
        assertTrue(p.modelKnown)
        assertNull(p.model)
        assertTrue(p.acceptChange(obj("""{"seq":2,"changes":[{"key":"modelSelection","val":{"next":{"provider":"p","model":"new","reasoningEffort":"high"}}},{"key":"permissions","val":{"currentValue":"auto"}},{"key":"agentPreset","val":"minimal"},{"key":"agentPresetSelectable","val":false}]}""")))
        assertEquals(DshModelSelection("p", "new", "high"), p.model)
        assertEquals("auto", p.permission)
        assertEquals("minimal", p.agentPreset)
        assertEquals(false, p.agentPresetSelectable)
    }

    @Test fun latePresetAcknowledgementCannotOverwriteNativePreset() {
        val p = DshSessionControlProjection()
        assertTrue(p.acceptLegacyPresetAcknowledgement("legacy"))
        assertEquals("legacy", p.agentPreset)
        assertTrue(p.acceptBaseline(obj("""{"kind":"sequenced","asOfSeq":1,"values":{"agentPreset":"standard"}}""")))
        assertTrue(p.acceptChange(obj("""{"seq":2,"changes":[{"key":"agentPreset","val":"minimal"}]}""")))
        assertFalse(p.acceptLegacyPresetAcknowledgement("standard"))
        assertEquals("minimal", p.agentPreset)
    }

    @Test fun reasoningCanOnlyTargetTheModelItWasShownFor() {
        assertEquals("p:B", dshModelForWrite("p:B", null, "p:A"))
        assertEquals("p:B", dshModelForWrite("p:B", "p:B", "p:B"))
        assertThrows(IllegalStateException::class.java) { dshModelForWrite("p:A", "p:A", "p:B") }
        assertThrows(IllegalStateException::class.java) { dshModelForWrite("p:A", "p:A", null) }
        assertNull(dshModelForWrite("", "", ""))
    }

    @Test fun liveSelectionNeverUsesAnUnrelatedDraftOrDefaultWithoutConfirmation() {
        val default = DshModelSelection("p", "default", "medium")
        assertNull(DshSessionControlState("s", null, null, false).displayedModel("s", default))
        assertNull(DshSessionControlState("a", null, default, true).displayedModel("b", default))
        assertEquals(default, DshSessionControlState("s", null, null, true).displayedModel("s", default))
        val p = DshSessionControlProjection()
        assertTrue(p.acceptLegacyModelAcknowledgement(default))
        assertTrue(p.acceptBaseline(obj("""{"kind":"sequenced","asOfSeq":3,"values":{"modelSelection":{"next":{"provider":"p","model":"native"}}}}""")))
        assertFalse(p.acceptLegacyModelAcknowledgement(default))
        assertEquals("p:native", p.model?.compositeId)
    }

    @Test fun slashClassificationPreservesNativePlanAndPermissionText() {
        listOf("/plan", "/plan off", "/plan full prompt", "  /plan\nmore", "/permission read-only").forEach {
            assertTrue(isDshSessionControlCommand(it))
        }
        listOf("/planning", "/permission-list", "/compact", "some /plan").forEach {
            assertFalse(isDshSessionControlCommand(it))
        }
    }

    @Test fun queuedCommandCannotMoveToAnotherSessionOrRpc() = runBlocking<Unit> {
        class Target(val session: String, val rpc: String)
        val a = Target("same-session", "original-rpc")
        var current: Target? = a
        assertEquals("same-session", executeDshBound(a, { current }) { it.session })
        current = Target("same-session", "replacement-rpc")
        assertThrows(IllegalStateException::class.java) { runBlocking {
            executeDshBound(a, { current }) { error("must not write") }
        } }
        current = null
        assertThrows(IllegalStateException::class.java) { runBlocking {
            executeDshBound(a, { current }) { error("must not write") }
        } }
    }
}
