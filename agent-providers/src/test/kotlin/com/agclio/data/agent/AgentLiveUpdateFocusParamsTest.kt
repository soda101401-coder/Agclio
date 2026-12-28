package com.agclio.data.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.long
import org.junit.Assert.*
import org.junit.Test

class AgentLiveUpdateFocusParamsTest {
    @Test
    fun standardAndCustomShareIslandStateAndUseDistinctEnvelopes() {
        val payload = AgentLiveUpdateFocusParams.create("等待模型响应", "Codex · GPT-6.2", "思考",
            1000L, 5000L, true)
        val standard = Json.parseToJsonElement(payload.standard).jsonObject
        val v2 = standard.getValue("param_v2").jsonObject
        val custom = Json.parseToJsonElement(payload.custom).jsonObject
        assertFalse(custom.containsKey("param_v2"))
        assertEquals("3", v2.getValue("protocol").jsonPrimitive.content)
        assertEquals("agent_live_update", v2.getValue("business").jsonPrimitive.content)
        val chat = v2.getValue("chatInfo").jsonObject
        assertEquals("等待模型响应", chat.getValue("title").jsonPrimitive.content)
        assertEquals("Codex · GPT-6.2", chat.getValue("content").jsonPrimitive.content)
        assertEquals(AgentLiveUpdateFocusParams.LIGHT_PIC, chat.getValue("picProfile").jsonPrimitive.content)
        assertEquals(AgentLiveUpdateFocusParams.DARK_PIC, chat.getValue("picProfileDark").jsonPrimitive.content)
        val island = v2.getValue("param_island").jsonObject
        assertEquals(island, custom.getValue("param_island"))
        assertEquals("86400000", island.getValue("islandTimeout").jsonPrimitive.content)
        val small = island.getValue("smallIslandArea").jsonObject.getValue("picInfo").jsonObject
        assertEquals(AgentLiveUpdateFocusParams.DARK_PIC, small.getValue("pic").jsonPrimitive.content)
        val big = island.getValue("bigIslandArea").jsonObject
        val left = big.getValue("imageTextInfoLeft").jsonObject.getValue("textInfo").jsonObject
        assertEquals("思考", left.getValue("title").jsonPrimitive.content)
        val timer = big.getValue("sameWidthDigitInfo").jsonObject.getValue("timerInfo").jsonObject
        assertEquals(1L, timer.getValue("timerType").jsonPrimitive.long)
        assertEquals(1000L, timer.getValue("timerWhen").jsonPrimitive.long)
        assertEquals(5000L, timer.getValue("timerSystemCurrent").jsonPrimitive.long)
        assertFalse(island.containsKey("progressInfo"))
        assertTrue(custom.getValue("enableFloat").jsonPrimitive.boolean)
    }

    @Test
    fun finishedIslandOmitsRunningTimerInBothEnvelopes() {
        val payload = AgentLiveUpdateFocusParams.create(
            "已完成", "任务已完成", "完成", 1000L, 8000L, firstPost = false, frozenChronometer = true
        )
        val standard = Json.parseToJsonElement(payload.standard).jsonObject.getValue("param_v2").jsonObject
        val custom = Json.parseToJsonElement(payload.custom).jsonObject
        for (envelope in listOf(standard, custom)) {
            val big = envelope.getValue("param_island").jsonObject.getValue("bigIslandArea").jsonObject
            assertTrue(big.containsKey("imageTextInfoLeft"))
            assertFalse(big.containsKey("sameWidthDigitInfo"))
            assertEquals(LiveNotificationTerminalWindow.DWELL_MS, envelope.getValue("param_island").jsonObject.getValue("islandTimeout").jsonPrimitive.long)
        }
    }

    @Test
    fun stateUpdatesPreserveStartTimeWithoutRepeatedFloatingOrReopening() {
        val payload = AgentLiveUpdateFocusParams.create("执行中", "Codex · GPT-6.2", "执行",
            1000L, 8000L, false)
        val custom = Json.parseToJsonElement(payload.custom).jsonObject
        assertTrue(custom.getValue("updatable").jsonPrimitive.boolean)
        assertFalse(custom.getValue("enableFloat").jsonPrimitive.boolean)
        assertFalse(custom.getValue("islandFirstFloat").jsonPrimitive.boolean)
        assertFalse(custom.getValue("reopen").jsonPrimitive.boolean)
        val timer = custom.getValue("param_island").jsonObject
            .getValue("bigIslandArea").jsonObject.getValue("sameWidthDigitInfo").jsonObject
            .getValue("timerInfo").jsonObject
        assertEquals(1000L, timer.getValue("timerWhen").jsonPrimitive.long)
        assertEquals(8000L, timer.getValue("timerSystemCurrent").jsonPrimitive.long)
    }

    @Test
    fun oldTerminalClearCannotCancelReplacementActivity() {
        val window = LiveNotificationTerminalWindow()
        val first = window.begin()
        assertTrue(window.invalidate())
        assertFalse(window.consume(first))
        val next = window.begin()
        assertFalse(window.consume(first))
        assertTrue(window.consume(next))
        assertFalse(window.consume(next))
    }

    @Test
    fun nativePromotionIsSkippedWhenXiaomiFocusPayloadIsActive() {
        assertFalse(
            AgentLiveUpdateNotification.shouldRequestNativePromotion(
                islandEnabled = true,
                sdkInt = 37,
                xiaomiFocusActive = true
            )
        )
        assertTrue(
            AgentLiveUpdateNotification.shouldRequestNativePromotion(
                islandEnabled = true,
                sdkInt = 37,
                xiaomiFocusActive = false
            )
        )
        assertFalse(
            AgentLiveUpdateNotification.shouldRequestNativePromotion(
                islandEnabled = false,
                sdkInt = 37,
                xiaomiFocusActive = false
            )
        )
        assertFalse(
            AgentLiveUpdateNotification.shouldRequestNativePromotion(
                islandEnabled = true,
                sdkInt = 35,
                xiaomiFocusActive = false
            )
        )
    }
}
