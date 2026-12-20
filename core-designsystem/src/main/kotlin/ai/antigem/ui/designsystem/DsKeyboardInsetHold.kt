package ai.antigem.ui.designsystem

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity

/**
 * Frozen bottom IME inset (in pixels) provided by [DsKeyboardInsetHold] while an underlying
 * screen or inactive tab is covered by another route or modal sheet. `null` means follow live IME.
 */
val LocalHeldImeBottomPx = staticCompositionLocalOf<Int?> { null }

private class HeldImeHistory(
    var lastShownPx: Int? = null,
    var previousHeldPx: Int? = null,
)

/**
 * Pure state transition matching FlClash/prism_ui's `KeyboardInsetHold`:
 * - If focus is inside the subtree, never hold (always follow live IME).
 * - While inactive and live IME is rising above the last held/shown inset, keep the older smaller inset.
 * - Once the live IME drops back to or below the held value, release the hold.
 */
internal fun resolveHeldImeBottomPx(
    liveBottomPx: Int,
    previousHeldPx: Int?,
    lastShownPx: Int?,
    isActive: Boolean,
    hasFocusInside: Boolean,
): Int? {
    if (hasFocusInside) return null
    val anchor = previousHeldPx ?: if (isActive) null else lastShownPx
    if (anchor == null || liveBottomPx <= anchor) {
        return if (isActive) null else liveBottomPx
    }
    return anchor
}

/**
 * Prevents background pages or inactive tabs from re-laying out on every frame when a foreground
 * route, sheet, or dialog opens the soft keyboard. Descendants opt in via [Modifier.dsHeldImePadding].
 */
@Composable
fun DsKeyboardInsetHold(
    isActive: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val liveBottomPx = WindowInsets.ime.getBottom(density)
    var hasFocusInside by remember { mutableStateOf(false) }
    val history = remember { HeldImeHistory() }

    val heldBottomPx = resolveHeldImeBottomPx(
        liveBottomPx = liveBottomPx,
        previousHeldPx = history.previousHeldPx,
        lastShownPx = history.lastShownPx,
        isActive = isActive,
        hasFocusInside = hasFocusInside,
    )
    SideEffect {
        history.previousHeldPx = heldBottomPx
        history.lastShownPx = heldBottomPx ?: liveBottomPx
    }

    CompositionLocalProvider(LocalHeldImeBottomPx provides heldBottomPx) {
        Box(
            modifier = modifier.onFocusChanged { focusState ->
                hasFocusInside = focusState.hasFocus
            },
            propagateMinConstraints = true,
        ) {
            content()
        }
    }
}

/**
 * Drop-in alternative to `Modifier.imePadding()` that respects an enclosing [DsKeyboardInsetHold]
 * while participating in Compose's consumed-insets chain (never double-counting navigation bars).
 */
@Composable
fun Modifier.dsHeldImePadding(): Modifier {
    val heldPx = LocalHeldImeBottomPx.current
    return if (heldPx == null) {
        imePadding()
    } else {
        windowInsetsPadding(WindowInsets(bottom = heldPx.coerceAtLeast(0)))
    }
}
