package com.agclio.ui.team

import com.agclio.domain.model.AgentKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamDotVoiceCallOwnerTest {
    private val call = TeamDotVoiceCallOwner("call-1", "room-a", AgentKind.CODEX, "fast", "Fast",
        "profile-a", "runtime-a", DotWorkProfile.WORK)

    @Test fun callNeverReusesTextOrOtherCallSlot() {
        assertEquals("solo:codex", dotSoloMemberId(AgentKind.CODEX, null))
        assertNotEquals(dotSoloMemberId(AgentKind.CODEX, null), dotSoloMemberId(AgentKind.CODEX, call))
        val nextCall = call.copy(id = "call-2", slotId = "call-2")
        assertNotEquals(call.memberId, nextCall.memberId)
    }

    @Test fun bargeInRotatesSlotWithoutChangingRoomOrCallOwner() {
        val next = call.copy(slotId = "new-turn-slot")
        assertEquals(call.id, next.id)
        assertEquals("room-a", next.roomId)
        assertEquals("fast", next.modelId)
        assertNotEquals(call.memberId, next.memberId)
    }

    @Test fun originalRoomAndNativeProfileAreValidated() {
        assertTrue(call.matches("profile-a", "runtime-a", roomExists = true))
        assertFalse(call.matches("profile-b", "runtime-a", roomExists = true))
        assertFalse(call.matches("profile-a", "runtime-b", roomExists = true))
        assertFalse(call.matches("profile-a", "runtime-a", roomExists = false))
    }

    @Test fun voiceNativeReceiptDoesNotReplaceTextRotationReceipt() {
        assertTrue(dotSoloReceiptMatchesCall(null, null))
        assertTrue(dotSoloReceiptMatchesCall("", null))
        assertTrue(dotSoloReceiptMatchesCall("call-1", "call-1"))
        assertFalse(dotSoloReceiptMatchesCall("call-1", null))
        assertFalse(dotSoloReceiptMatchesCall(null, "call-1"))
        assertFalse(dotSoloReceiptMatchesCall("call-1", "call-2"))
    }
}
