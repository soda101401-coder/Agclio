package ai.antigem.ui.designsystem

import kotlin.math.abs

internal enum class PopupCarryRelease { KeepOpen, Select, Dismiss }

internal fun popupCarryStartsSlide(distance: Float, slop: Float, immediateOpen: Boolean): Boolean =
    distance > slop * if (immediateOpen) 0.75f else 1f

internal fun popupCarryRelease(heldOpen: Boolean, sliding: Boolean, cancelled: Boolean, hitsRow: Boolean): PopupCarryRelease =
    when {
        !cancelled && sliding && hitsRow -> PopupCarryRelease.Select
        heldOpen && (cancelled || sliding) -> PopupCarryRelease.Dismiss
        else -> PopupCarryRelease.KeepOpen
    }

internal fun popupBodyStartsScroll(
    scrollable: Boolean,
    outside: Boolean,
    pulledOutside: Boolean,
    dx: Float,
    dy: Float,
    slop: Float,
): Boolean = scrollable && !outside && !pulledOutside && abs(dy) > slop && abs(dy) >= abs(dx)
