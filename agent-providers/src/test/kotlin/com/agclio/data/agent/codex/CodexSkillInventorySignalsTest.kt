package com.agclio.data.agent.codex

import com.agclio.data.session.NativeInventorySignal
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodexSkillInventorySignalsTest {
    @Test fun attachmentMustBeNativeRunningAndExactGeneration() {
        fun state(generation: Long, running: Boolean) = CodexSocketEvent.Frame(buildJsonObject {
            put("type","bridge_state"); put("event","attached")
            putJsonObject("state") { put("running",running);put("generation",generation) }
        })
        assertNull(codexSkillInventorySignal(CodexSocketEvent.Opened,4L) {"inventory"})
        assertEquals(NativeInventorySignal.Ready,codexSkillInventorySignal(state(4,true),4L) {"inventory"})
        assertEquals(NativeInventorySignal.Stop,codexSkillInventorySignal(state(3,true),4L) {"inventory"})
        assertEquals(NativeInventorySignal.Stop,codexSkillInventorySignal(state(4,false),4L) {"inventory"})
        assertEquals(NativeInventorySignal.Stop,codexSkillInventorySignal(CodexSocketEvent.Closed(null,disabled=true),4L) {"inventory"})
        assertNull(codexSkillInventorySignal(CodexSocketEvent.Closed("EOF"),4L) {"inventory"})
        val changed=CodexSocketEvent.Frame(buildJsonObject {
            put("type","bridge_line");putJsonObject("data"){put("method","skills/changed")}
        })
        assertEquals(NativeInventorySignal.Invalidated("inventory"),codexSkillInventorySignal(changed,4L) {"inventory"})
    }
}
