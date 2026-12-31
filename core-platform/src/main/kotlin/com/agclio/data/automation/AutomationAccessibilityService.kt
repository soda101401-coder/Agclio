
package com.agclio.data.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.InputMethod
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.PowerManager
import android.text.InputType
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Unified Android Automation AccessibilityService serving both `android_automation_mcp`
 * and native Android automation drivers.
 *
 * Capabilities:
 * - Android 13+ [InputMethod] native `InputConnection` editing (zero clipboard pollution)
 * - Human touch-interaction yield (`TYPE_TOUCH_INTERACTION_START`)
 * - Window-level security guardrails (blocks password fields, permission/installer dialogs)
 * - Shared [AutomationOverlay] and [AutomationGestureEngine]
 */
class AutomationAccessibilityService : AccessibilityService() {

    /** Active IME binding for editors that expose an InputConnection without a view tree. */
    data class EditorBinding(val windowId: Int, val packageName: String) {
        fun matches(id: Int, pkg: String?, inputType: Int): Boolean =
            windowId == id &&
                packageName.isNotBlank() &&
                packageName == pkg &&
                (inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT &&
                !AutomationEditor.isSensitiveInputType(inputType)
    }

    /** Verified interactive target window snapshot for safe automation dispatch. */
    data class WindowTarget(
        val windowId: Int,
        val packageName: String,
        val keyboardWindowId: Int?,
        val focusedEditor: AccessibilityNodeInfo?,
        val inputBinding: EditorBinding? = null,
    )

    interface SessionObserver {
        fun onHumanTouchInterrupt() {}
        fun onWindowOrInputChanged() {}
        fun onServiceDisconnected() {}
    }

    internal val uiChanges = kotlinx.coroutines.flow.MutableStateFlow(0L)
    // Exact events tagged with the active secondary display id (for low-jitter settle waits).
    internal val secondaryDisplayChanges = kotlinx.coroutines.flow.MutableStateFlow(0L)
    // Secondary display events plus display-less (-1) fallback wakeups for scoped condition checks.
    internal val secondaryUiChanges = kotlinx.coroutines.flow.MutableStateFlow(0L)
    private val observers = CopyOnWriteArraySet<SessionObserver>()

    @Volatile var lastEventAt = 0L
        private set
    @Volatile var foregroundPackage: String? = null
        private set
    @Volatile var foregroundClass: String? = null
        private set
    @Volatile var editorBinding: EditorBinding? = null
        private set
    private val windowGenerationCounter = AtomicLong(0L)
    private val secondaryWindowGenerationCounter = AtomicLong(0L)
    @Volatile private var secondaryForegroundPackage: String? = null
    @Volatile private var secondaryForegroundClass: String? = null

    fun currentWindowGeneration(): Long = windowGenerationCounter.get()

    internal fun bumpWindowGeneration(): Long {
        val next = windowGenerationCounter.incrementAndGet()
        AndroidAutomation.frameGuard.invalidate()
        return next
    }

    fun currentSecondaryWindowGeneration(): Long = secondaryWindowGenerationCounter.get()

    internal fun bumpSecondaryWindowGeneration(): Long {
        val next = secondaryWindowGenerationCounter.incrementAndGet()
        com.agclio.data.automation.background.ExperimentalPhoneAutomation.invalidateFrames()
        return next
    }

    val overlay: AutomationOverlay by lazy { AutomationOverlay(this) }
    val gestureEngine: AutomationGestureEngine by lazy { AutomationGestureEngine(this, overlay) }

    fun addObserver(observer: SessionObserver) {
        observers.add(observer)
    }

    fun removeObserver(observer: SessionObserver) {
        observers.remove(observer)
    }

    fun clearEditorBinding() {
        editorBinding = null
    }

    override fun onServiceConnected() {
        AutomationControl.initialize(this)
        instance = this
        AutomationControl.onAccessibilityServiceRunning(true)
    }

    override fun onCreateInputMethod(): InputMethod = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            val focusedWindow = windows.firstOrNull { it.isFocused }
            // Clear stale cached accessibility subtree on fresh IME attachment (Joyride SkydiveWindows parity).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runCatching { focusedWindow?.root?.let { clearCachedSubtree(it) } }
            }
            editorBinding = if (focusedWindow != null && focusedWindow.isActive && attribute.packageName != null) {
                EditorBinding(focusedWindow.id, attribute.packageName)
            } else {
                null
            }
            notifyWindowChanged()
        }

        override fun onFinishInput() {
            super.onFinishInput()
            editorBinding = null
            notifyWindowChanged()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        lastEventAt = System.currentTimeMillis()
        uiChanges.value++
        val secondaryId = com.agclio.data.automation.background.ExperimentalPhoneSession.activeDisplayId
        if (secondaryId != Display.INVALID_DISPLAY && secondaryId != Display.DEFAULT_DISPLAY) {
            if (event.displayId == secondaryId) {
                secondaryDisplayChanges.value++
                secondaryUiChanges.value++
                if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                    val nextPkg = event.packageName?.toString()
                    val nextClass = event.className?.toString()
                    val switched = (nextPkg != null && nextPkg != secondaryForegroundPackage) ||
                        (nextClass != null && nextClass != secondaryForegroundClass)
                    if (nextPkg != null) secondaryForegroundPackage = nextPkg
                    if (nextClass != null) secondaryForegroundClass = nextClass
                    if (switched) bumpSecondaryWindowGeneration()
                }
            } else if (event.displayId == Display.INVALID_DISPLAY) {
                secondaryUiChanges.value++
            }
        } else if (event.displayId != Display.DEFAULT_DISPLAY) {
            secondaryUiChanges.value++
        }
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) {
            if (secondaryId != Display.INVALID_DISPLAY && secondaryId != Display.DEFAULT_DISPLAY &&
                event.displayId == secondaryId) {
                bumpSecondaryWindowGeneration()
                com.agclio.data.automation.background.ExperimentalPhoneAutomation.cancelSecondaryGesture()
            } else {
                bumpWindowGeneration()
                gestureEngine.cancel()
            }
            observers.forEach { it.onHumanTouchInterrupt() }
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && event.displayId == Display.DEFAULT_DISPLAY) {
            val nextPkg = event.packageName?.toString()
            val nextClass = event.className?.toString()
            val windowSwitched = (nextPkg != null && nextPkg != foregroundPackage) ||
                (nextClass != null && nextClass != foregroundClass)
            com.agclio.data.automation.background.ExperimentalPhoneSession.onMainForegroundChanged(nextPkg.orEmpty())
            if (nextPkg != null) foregroundPackage = nextPkg
            if (nextClass != null) foregroundClass = nextClass
            if (windowSwitched) bumpWindowGeneration()
        }
        notifyWindowChanged()
    }

    override fun onInterrupt() {
        bumpWindowGeneration()
        bumpSecondaryWindowGeneration()
        gestureEngine.cancel()
        com.agclio.data.automation.background.ExperimentalPhoneAutomation.cancelSecondaryGesture()
        observers.forEach { it.onServiceDisconnected() }
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        teardown()
        return super.onUnbind(intent)
    }

    private fun teardown() {
        bumpWindowGeneration()
        bumpSecondaryWindowGeneration()
        secondaryForegroundPackage = null
        secondaryForegroundClass = null
        editorBinding = null
        gestureEngine.cancel()
        com.agclio.data.automation.background.ExperimentalPhoneAutomation.cancelSecondaryGesture()
        overlay.close()
        observers.forEach { it.onServiceDisconnected() }
        if (instance === this) {
            instance = null
            AutomationControl.onAccessibilityServiceRunning(false)
            AutomationControl.disconnect(this)
        }
    }

    private fun notifyWindowChanged() {
        observers.forEach { it.onWindowOrInputChanged() }
    }

    /**
     * Resolves the currently focused, safe interactive target window.
     * Returns null if the screen is locked/off, on a password field, on a restricted
     * system dialog (permission controller / package installer / non-navigation SystemUI),
     * or on Agclio itself when [allowSelfPackage] is false.
     */
    fun resolveSafeTarget(allowSelfPackage: Boolean = false): WindowTarget? {
        if (instance !== this) return null
        if (getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false) return null
        if (getSystemService(PowerManager::class.java)?.isInteractive != true) return null
        val allWindows = windows
        val focused = allWindows.firstOrNull { it.isFocused } ?: return null
        if (focused.displayId != Display.DEFAULT_DISPLAY) return null
        if (editorBinding?.windowId != focused.id) editorBinding = null
        val root = focused.root
        if (focused.type != AccessibilityWindowInfo.TYPE_APPLICATION && root == null) return null
        val binding = if (root == null) {
            val current = editorBinding ?: return null
            val ime = inputMethod ?: return null
            val info = ime.currentInputEditorInfo ?: return null
            if (!focused.isActive || !ime.currentInputStarted || ime.currentInputConnection == null ||
                !current.matches(focused.id, info.packageName, info.inputType)
            ) return null
            current
        } else null
        val pkg = root?.packageName?.toString() ?: binding?.packageName ?: return null
        if (!allowSelfPackage && pkg == packageName) return null
        if (!isNavigationAllowed(focused.type, pkg, root)) return null
        val focusedField = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focusedField != null &&
            (focusedField.isPassword || AutomationEditor.isSensitiveInputType(focusedField.inputType))
        ) return null
        val keyboardId = allWindows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.id
        return WindowTarget(
            windowId = focused.id,
            packageName = pkg,
            keyboardWindowId = keyboardId,
            focusedEditor = focusedField?.takeIf { it.isEditable },
            inputBinding = binding,
        )
    }

    suspend fun gesture(path: Path, durationMs: Long): Boolean = suspendCancellableCoroutine { cont ->
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(1, 60_000))
        val dispatched = dispatchGesture(
            GestureDescription.Builder().setDisplayId(Display.DEFAULT_DISPLAY).addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            },
            null,
        )
        if (!dispatched && cont.isActive) cont.resume(false)
    }

    /** Event-driven settle wait: returns fast when no animation runs, or right after [quietMs] of quiet. */
    suspend fun awaitIdle(quietMs: Long = 160, maxMs: Long = 1_500) {
        val start = System.currentTimeMillis()
        awaitUiIdle(
            signals = uiChanges,
            quietMs = quietMs,
            initialWaitMs = quietMs.coerceAtMost(300L),
            maxMs = maxMs,
        )
        android.util.Log.d("AndroidPhoneHost", "idleMs=${System.currentTimeMillis() - start}")
    }

    @RequiresApi(Build.VERSION_CODES.R)
    suspend fun screenshot(): Result<Bitmap> {
        repeat(3) { attempt ->
            val result = suspendCancellableCoroutine<Result<Bitmap>> { cont ->
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        val bitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                        buffer.close()
                        if (cont.isActive) cont.resume(bitmap?.let { Result.success(it) } ?: Result.failure(IllegalStateException("empty screenshot")))
                    }
                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(Result.failure(ScreenshotError(errorCode)))
                    }
                })
            }
            // Android allows about one screenshot a second
            val error = result.exceptionOrNull()
            if (error is ScreenshotError && error.code == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && attempt < 2) delay(1_100)
            else return result
        }
        return Result.failure(IllegalStateException("screenshot failed"))
    }

    class ScreenshotError(val code: Int) : Exception(
        when (code) {
            AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "the app on screen blocks screenshots (secure window)"
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "screenshots taken too fast"
            AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "no screenshot access"
            else -> "screenshot error $code"
        }
    )

    companion object {
        @Volatile var instance: AutomationAccessibilityService? = null
            private set

        private val SYSTEM_NAV_PANEL_IDS = listOf(
            "notification_stack_scroller",
            "qs_panel",
            "quick_settings_panel",
            "volume_panel_expand_view_contents",
        )

        private fun AccessibilityNodeInfo.isSystemNavigationPanel(): Boolean {
            if (SYSTEM_NAV_PANEL_IDS.any {
                    findAccessibilityNodeInfosByViewId("com.android.systemui:id/$it").isNotEmpty()
                }
            ) return true
            // Compose exposes VolumePanel as a virtual node near the root.
            val pending = ArrayDeque<AccessibilityNodeInfo>()
            pending.add(this)
            var remaining = 24
            while (pending.isNotEmpty()) {
                val node = pending.removeFirst()
                if (node.viewIdResourceName == "com.android.systemui:id/VolumePanel") return true
                for (i in 0 until minOf(node.childCount, remaining)) {
                    remaining--
                    node.getChild(i)?.let(pending::addLast)
                }
            }
            return false
        }

        internal fun isNavigationAllowed(
            windowType: Int,
            packageName: String,
            root: AccessibilityNodeInfo?,
        ): Boolean {
            if (windowType != AccessibilityWindowInfo.TYPE_APPLICATION &&
                windowType != AccessibilityWindowInfo.TYPE_SYSTEM
            ) return false
            return when (packageName) {
                "com.android.systemui" -> root?.isSystemNavigationPanel() == true
                "com.android.permissioncontroller",
                "com.google.android.permissioncontroller",
                "com.android.packageinstaller",
                "com.google.android.packageinstaller",
                -> false
                else -> windowType == AccessibilityWindowInfo.TYPE_APPLICATION
            }
        }
    }
}
