package com.agclio.data.automation.background

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityNodeInfo
import com.agclio.data.automation.AutomationAccessibilityService
import com.agclio.data.automation.AutomationEditor
import com.agclio.data.automation.capturePhoneJpeg
import com.agclio.data.automation.sensitiveScreenshotResult
import org.json.JSONObject

/** Respect the actual display screenshot policy; never substitute a preview of a protected window. */
internal object ExperimentalPhoneCapture {
    suspend fun screenshot(
        service: AutomationAccessibilityService, scope: ExperimentalPhoneSession.Scope,
        args: JSONObject, binary: ((ByteArray) -> Unit)?, checkActive: () -> Unit,
    ): JSONObject {
        var generation = service.currentSecondaryWindowGeneration()
        val image = try {
            capturePhoneJpeg(service, scope.displayId, args) {
                checkActive()
                // Focus can change while waiting for the connection's screenshot slot.
                val focused = ExperimentalPhoneWindows.root(service, scope.displayId, prefetch = 0)
                    ?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused != null && (focused.isPassword || AutomationEditor.isSensitiveInputType(focused.inputType))) {
                    throw ProtectedEditor()
                }
                generation = service.currentSecondaryWindowGeneration()
            }
        } catch (failure: AutomationAccessibilityService.ScreenshotError) {
            if (failure.code != AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) throw failure
            return sensitiveScreenshotResult("Secondary display #${scope.displayId}")
        }
        checkActive()
        val frame = image.record(ExperimentalPhoneAutomation.frameGuard, generation, scope.width, scope.height)
        val note = image.region?.let { "Secondary display #${scope.displayId}: " + it.note(frame) } ?: if (image.width == scope.width && image.height == scope.height) {
            "Frame ${frame.frameId} (Secondary display #${scope.displayId}, ${image.width}x${image.height}); image pixels are display pixels."
        } else {
            "Frame ${frame.frameId} (Secondary display #${scope.displayId}, ${image.width}x${image.height} of ${scope.width}x${scope.height}): " +
                "pass frame_id=\"${frame.frameId}\" with image_coordinates=true, or scale coordinates to display dimensions."
        }
        val content = image.content(scope.displayId, binary)
        content.put(JSONObject().put("type", "text").put("text", note))
        return JSONObject().put("content", content)
    }

    class ProtectedEditor : IllegalStateException("Protected editor; manual takeover required.")
}
