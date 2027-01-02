package com.agclio.data.automation.background

import android.content.Context
import com.agclio.data.automation.AndroidAutomation
import com.agclio.data.automation.AutomationAccessibilityService
import com.agclio.data.automation.AutomationControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A display command changes the destination only. It never launches an app or replays input. */
internal suspend fun controlAgentDisplay(
    context: Context, args: JSONObject, turns: PhoneDisplayTurnBinding, owner: ExperimentalPhoneOwner,
    expectedMode: Long, live: () -> Boolean,
): JSONObject {
    val action = args.optString("action")
    if (action != "start" && action != "stop" && action != "status") {
        return AndroidAutomation.error("Use android_display with action=start, stop or status.")
    }
    val service = AutomationAccessibilityService.instance
        ?: return AndroidAutomation.error("Accessibility is unavailable. No display change.")
    val session = ExperimentalPhoneSession
    val receipt = AutomationControl.execute(service, "android_display", live) { checkActive, epoch ->
        withContext(Dispatchers.Main.immediate) {
            checkActive()
            if (session.modeGeneration != expectedMode || !turns.bind(owner, expectedMode)) {
                return@withContext AndroidAutomation.error("Display changed outside this turn. Stop and do not replay.")
            }
            val lease = session.agentLease
            if (lease != null && !lease.belongsTo(turns, owner)) {
                return@withContext AndroidAutomation.error("The independent display is in use by another session.")
            }
            if (action != "stop" && AutomationControl.foregroundReadGeneration(service) != epoch) {
                return@withContext AndroidAutomation.error("Unlock the phone before using the independent display.")
            }

            val result = when {
                action == "start" && !session.enabled -> {
                    val created = AgentDisplayLease(turns, owner)
                    val display = session.startAgent(context.applicationContext, created).getOrElse {
                        return@withContext AndroidAutomation.error(
                            "Secondary display unavailable: ${it.message ?: it.javaClass.simpleName}. Do not fall back to main."
                        )
                    }
                    checkActive()
                    if (session.agentLease !== created || !session.isCurrent(display) ||
                        AutomationControl.foregroundReadGeneration(service) != epoch ||
                        !turns.switched(owner, expectedMode, session.modeGeneration)) {
                        if (session.agentLease === created) session.stopAgent(created)
                        return@withContext AndroidAutomation.error("Secondary display changed. Stop and do not replay.")
                    }
                    displayReceipt(display, agent = true)
                }
                action == "stop" && lease != null -> {
                    session.stopAgent(lease)
                    checkActive()
                    if (session.enabled || session.hasUnconfirmedDisplay ||
                        !turns.switched(owner, expectedMode, session.modeGeneration)) {
                        return@withContext AndroidAutomation.error("Display release unconfirmed or selection changed. Stop and do not replay.")
                    }
                    mainReceipt()
                }
                !session.enabled -> {
                    if (session.hasUnconfirmedDisplay) return@withContext AndroidAutomation.error("Display release unconfirmed.")
                    mainReceipt()
                }
                action == "stop" -> AndroidAutomation.error("This display was opened manually. Leave it under user control.")
                else -> {
                    val display = session.current() ?: return@withContext ExperimentalPhoneAutomation.unavailable()
                    displayReceipt(display, agent = lease != null)
                }
            }
            checkActive()
            result
        }
    }
    // A settings/notification stop can win while returning from the main dispatcher.
    return if (receipt.optBoolean("isError") || turns.bind(owner, session.modeGeneration)) receipt
        else AndroidAutomation.error("Display changed before confirmation. Stop and do not replay.")
}

private fun mainReceipt() = AndroidAutomation.text(
    JSONObject().put("mode", "main").put("secondary_active", false).toString()
)

private fun displayReceipt(display: ExperimentalPhoneSession.Scope, agent: Boolean) = AndroidAutomation.text(
    JSONObject().put("mode", "secondary_display").put("display_id", display.displayId)
        .put("width", display.width).put("height", display.height)
        .put("managed_by", if (agent) "agent" else "user")
        .put("needs_launch", display.targetPackage.isBlank()).toString()
)
