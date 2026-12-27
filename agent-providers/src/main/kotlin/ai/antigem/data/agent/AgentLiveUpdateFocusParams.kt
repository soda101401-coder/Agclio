package ai.antigem.data.agent

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Xiaomi focus payloads: the standard template and DIY view share the same island
 * data but use different JSON envelopes. Protocol fields cross-checked against
 * HyperIsland-ToolKit 73010c1 and HyperBridge 50d07a2 (Apache-2.0).
 */
internal object AgentLiveUpdateFocusParams {
    const val STANDARD_KEY = "miui.focus.param"
    const val CUSTOM_KEY = "miui.focus.param.custom"
    const val LIGHT_PIC = "miui.focus.pic_ticker"
    const val DARK_PIC = "miui.focus.pic_ticker_dark"

    data class Payload(val standard: String, val custom: String)

    fun create(
        title: String,
        detail: String,
        chip: String,
        startedAt: Long,
        now: Long,
        firstPost: Boolean,
        frozenChronometer: Boolean = false
    ): Payload {
        val icon = buildJsonObject {
            put("type", 1)
            put("pic", DARK_PIC)
        }
        val island = buildJsonObject {
            put("islandProperty", 1)
            put("islandPriority", 2)
            // Source-owned lifetime: cancellation/terminal state ends the notification.
            put("islandTimeout", if (frozenChronometer) LiveNotificationTerminalWindow.DWELL_MS else 86_400_000L)
            put("needCloseAnimation", true)
            put("smallIslandArea", buildJsonObject { put("picInfo", icon) })
            put("bigIslandArea", buildJsonObject {
                put("imageTextInfoLeft", buildJsonObject {
                    put("type", 1)
                    put("picInfo", icon)
                    put("textInfo", buildJsonObject {
                        put("title", chip)
                        put("showHighlightColor", false)
                    })
                })
                if (!frozenChronometer) {
                    put("sameWidthDigitInfo", buildJsonObject {
                        put("showHighlightColor", false)
                        put("timerInfo", buildJsonObject {
                            put("timerType", 1)
                            put("timerWhen", startedAt)
                            put("timerSystemCurrent", now)
                        })
                    })
                }
            })
        }
        val custom = buildJsonObject {
            put("ticker", title)
            put("tickerPic", LIGHT_PIC)
            put("tickerPicDark", DARK_PIC)
            put("updatable", true)
            put("enableFloat", firstPost)
            put("islandFirstFloat", firstPost)
            put("isShowNotification", true)
            put("reopen", firstPost)
            put("param_island", island)
        }
        val standard = buildJsonObject {
            put("isShowNotification", true)
            put("param_v2", buildJsonObject {
                for ((key, value) in custom) put(key, value)
                put("protocol", 3)
                put("business", "agent_live_update")
                put("chatInfo", buildJsonObject {
                    put("type", 1)
                    put("title", title)
                    put("content", detail)
                    put("picProfile", LIGHT_PIC)
                    put("picProfileDark", DARK_PIC)
                })
            })
        }
        return Payload(standard.toString(), custom.toString())
    }
}
