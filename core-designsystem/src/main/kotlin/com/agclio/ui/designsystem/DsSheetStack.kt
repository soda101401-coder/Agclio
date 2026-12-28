package com.agclio.ui.designsystem

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

@Stable
internal class DsSheetStackEntry(
    val presentation: () -> Float,
    val reach: () -> Float,
)

@Stable
internal class DsSheetStackController {
    val entries = mutableStateListOf<DsSheetStackEntry>()

    fun register(entry: DsSheetStackEntry) {
        if (!entries.contains(entry)) entries.add(entry)
    }

    fun unregister(entry: DsSheetStackEntry) {
        entries.remove(entry)
    }
}

private val DefaultDsSheetStack = DsSheetStackController()
internal val LocalDsSheetStack = staticCompositionLocalOf { DefaultDsSheetStack }

/** Normal sheets keep their detents; a notice can fit measured content. */
enum class DsSheetHeightPolicy { STANDARD, CONTENT_FIT }
