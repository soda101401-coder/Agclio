package ai.antigem.ui.designsystem

import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp

@Composable
internal fun Modifier.dsLiquidSwitchKeyboard(enabled: Boolean, activate: () -> Unit): Modifier {
    val pressed = remember(enabled) { mutableSetOf<Key>() }
    return dsLiquidKeyboardFocus(enabled, onBlur = { pressed.clear() }) { event ->
        when (event.key) {
            Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.Spacebar -> when (event.type) {
                KeyEventType.KeyDown -> pressed.add(event.key)
                KeyEventType.KeyUp -> pressed.remove(event.key).also { if (it) activate() }
                else -> false
            }
            else -> false
        }
    }
}

@Composable
internal fun Modifier.dsLiquidSliderKeyboard(
    enabled: Boolean,
    rtl: Boolean,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    value: () -> Float,
    change: (Float) -> Unit,
    finish: () -> Unit,
): Modifier = dsLiquidKeyboardFocus(enabled) { event ->
    val increments = if (steps > 0) steps + 1 else 100
    val delta = (range.endInclusive - range.start) / increments
    val page = delta * (increments / 10).coerceIn(1, 10)
    val next = when (event.key) {
        Key.DirectionRight, Key.NumPadDirectionRight -> value() + if (rtl) -delta else delta
        Key.DirectionLeft, Key.NumPadDirectionLeft -> value() + if (rtl) delta else -delta
        Key.MoveHome, Key.NumPadMoveHome -> range.start
        Key.MoveEnd, Key.NumPadMoveEnd -> range.endInclusive
        Key.PageUp, Key.NumPadPageUp -> value() + page
        Key.PageDown, Key.NumPadPageDown -> value() - page
        else -> return@dsLiquidKeyboardFocus false
    }
    when (event.type) {
        KeyEventType.KeyDown -> {
            change(next.coerceIn(range))
            true
        }
        KeyEventType.KeyUp -> {
            finish()
            true
        }
        else -> false
    }
}

@Composable
private fun Modifier.dsLiquidKeyboardFocus(
    enabled: Boolean,
    onBlur: () -> Unit = {},
    onKey: (KeyEvent) -> Boolean,
): Modifier {
    if (!enabled) return this
    var focused by remember { mutableStateOf(false) }
    val ring = if (focused) dsKeyboardFocusBorder() else Color.Transparent
    return onFocusChanged {
        focused = it.isFocused
        if (!it.isFocused) onBlur()
    }.onKeyEvent(onKey).focusable()
        .then(if (ring == Color.Transparent) Modifier else Modifier.border(2.dp, ring, CircleShape))
}
