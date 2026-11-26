package ai.antigem.ui.components

import android.util.Log
import androidx.compose.runtime.compositionLocalOf
import ai.antigem.AppViewMode

/**
 * Coordinates unified focus and keyboard (IME) handoff across persistent main screens:
 * CHAT, IDE, TERMINAL, BROWSER, NOTES, FILES, and RUN.
 *
 * Distinguishes Compose focus from Android native View hosts (CodeEditor, TerminalView, WebView)
 * so hidden off-screen views never hold a stale InputConnection when switching screens,
 * and handles lazy mount timing when a target screen registers shortly after a transition.
 */
class AppFocusCoordinator {
    private val TAG = "AppFocusCoordinator"

    private data class ScreenEntry(
        val isNativeViewHost: Boolean,
        val onRequestFocus: () -> Boolean,
        val onClearFocus: () -> Unit
    )

    private val screens = mutableMapOf<AppViewMode, ScreenEntry>()
    private var activeMode: AppViewMode? = null
    private var pendingFocusMode: AppViewMode? = null

    fun registerScreen(
        mode: AppViewMode,
        isNativeViewHost: Boolean = false,
        onRequestFocus: () -> Boolean,
        onClearFocus: () -> Unit
    ) {
        screens[mode] = ScreenEntry(
            isNativeViewHost = isNativeViewHost,
            onRequestFocus = onRequestFocus,
            onClearFocus = onClearFocus
        )
        // Deliver deferred focus if this screen mounted after transition() targeted it with keyboard open.
        if (pendingFocusMode == mode && activeMode == mode) {
            val focused = runCatching { onRequestFocus() }.getOrDefault(false)
            if (focused) {
                pendingFocusMode = null
            }
        }
    }

    fun unregisterScreen(mode: AppViewMode) {
        screens.remove(mode)
    }

    /**
     * Atomic cross-screen focus handoff:
     * - When keyboard is closed: clears focus on both leaving and entering screens and cancels pending focus.
     * - When keyboard is open:
     *   - Always detaches focus on native View hosts (IDE/Terminal/Browser) before handoff so Android's
     *     InputMethodManager releases the off-screen InputConnection cleanly.
     *   - Attempts to focus the entering screen using its real focus result; if unregistered or focus fails,
     *     releases the leaving screen so no hidden screen retains IME control.
     *   - If the entering screen is not mounted yet, records a pending focus request fulfilled on mount
     *     (and automatically cancelled if the user switches away first).
     *
     * @return `true` if the entering screen synchronously acquired focus.
     */
    fun transition(
        leavingMode: AppViewMode,
        enteringMode: AppViewMode,
        isKeyboardOpen: Boolean
    ): Boolean {
        if (leavingMode == enteringMode) return false
        Log.d(TAG, "Transition $leavingMode -> $enteringMode (isKeyboardOpen=$isKeyboardOpen)")

        activeMode = enteringMode
        pendingFocusMode = null

        val leaving = screens[leavingMode]
        val entering = screens[enteringMode]

        if (!isKeyboardOpen) {
            leaving?.onClearFocus?.invoke()
            entering?.onClearFocus?.invoke()
            return false
        }

        if (leaving?.isNativeViewHost == true) {
            leaving.onClearFocus.invoke()
        }

        val focused = if (entering != null) {
            runCatching { entering.onRequestFocus.invoke() }.getOrDefault(false)
        } else {
            false
        }

        if (!focused) {
            if (leaving?.isNativeViewHost != true) {
                leaving?.onClearFocus?.invoke()
            }
            if (entering == null) {
                pendingFocusMode = enteringMode
            }
        }
        return focused
    }
}

val LocalAppFocusCoordinator = compositionLocalOf { AppFocusCoordinator() }
