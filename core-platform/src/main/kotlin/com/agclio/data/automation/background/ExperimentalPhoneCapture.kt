package com.agclio.data.automation.background

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityNodeInfo
import com.agclio.data.automation.AutomationAccessibilityService
import com.agclio.data.automation.AutomationEditor
import com.agclio.data.automation.PhoneJpeg
import com.agclio.data.automation.capturePhoneJpeg
import com.agclio.data.automation.encodeScreenshot
import com.agclio.data.automation.sensitiveScreenshotResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Respect the actual display screenshot policy; never substitute a preview of a protected window. */
internal object ExperimentalPhoneCapture {
    private fun verifyUnprotectedEditor(service: AutomationAccessibilityService, displayId: Int) {
        val focused = ExperimentalPhoneWindows.root(service, displayId, prefetch = 0)
            ?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && (focused.isPassword || AutomationEditor.isSensitiveInputType(focused.inputType))) {
            throw ProtectedEditor()
        }
    }

    /**
     * Fast path via the non-secure VirtualDisplay's live ImageReader.
     * SurfaceFlinger blacks out FLAG_SECURE surfaces on non-secure displays, so any uniform/black
     * frame (or window-generation change) falls back to AccessibilityService.takeScreenshot to
     * surface the authoritative ERROR_TAKE_SCREENSHOT_SECURE_WINDOW signal.
     */
    private suspend fun tryDirectFrameJpeg(
        service: AutomationAccessibilityService, scope: ExperimentalPhoneSession.Scope,
        args: JSONObject, generation: Long, checkActive: () -> Unit,
    ): PhoneJpeg? {
        checkActive()
        verifyUnprotectedEditor(service, scope.displayId)
        val bitmap = ExperimentalPhoneSession.captureFrameBitmap(scope, generation) ?: return null
        return withContext(Dispatchers.Default) {
            val start = System.nanoTime()
            if (generation != service.currentSecondaryWindowGeneration() ||
                !BackgroundPhoneFrameReader.hasPresentationContent(bitmap)) {
                bitmap.recycle()
                return@withContext null
            }
            try {
                checkActive()
            } catch (t: Throwable) {
                bitmap.recycle()
                throw t
            }
            encodeScreenshot(bitmap, args, scope.displayId, start)
        }
    }

    suspend fun screenshot(
        service: AutomationAccessibilityService, scope: ExperimentalPhoneSession.Scope,
        args: JSONObject, binary: ((ByteArray) -> Unit)?, checkActive: () -> Unit,
    ): JSONObject {
        var generation = service.currentSecondaryWindowGeneration()
        val direct = tryDirectFrameJpeg(service, scope, args, generation, checkActive)
        val image = direct ?: try {
            capturePhoneJpeg(service, scope.displayId, args) {
                checkActive()
                // Focus can change while waiting for the connection's screenshot slot.
                verifyUnprotectedEditor(service, scope.displayId)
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
