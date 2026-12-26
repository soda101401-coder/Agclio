package ai.antigem.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Owns one tool's menu and any action that must wait for its actual landing. */
internal class SharedToolMenuState<T : Any> {
    private var openTool by mutableStateOf<T?>(null)
    private var pendingTool by mutableStateOf<T?>(null)
    private var pendingAction: (() -> Unit)? = null

    fun isExpanded(tool: T): Boolean = openTool == tool
    fun hasOwner(tool: T): Boolean = openTool == tool || pendingTool == tool

    fun open(tool: T) {
        if (pendingTool != null) return
        openTool = tool
    }

    fun dismiss(tool: T) {
        if (openTool == tool) openTool = null
    }

    fun select(tool: T, action: () -> Unit) {
        if (openTool != tool || pendingTool != null) return
        pendingTool = tool
        pendingAction = action
        openTool = null
    }

    fun closed(tool: T): (() -> Unit)? {
        if (pendingTool != tool || openTool == tool) return null
        val action = pendingAction
        pendingAction = null
        pendingTool = null
        return action
    }

    fun invalidate(tool: T) {
        dismiss(tool)
        if (pendingTool == tool) pendingAction = null
    }

    fun abandon(tool: T) {
        dismiss(tool)
        if (pendingTool == tool) {
            pendingAction = null
            pendingTool = null
        }
    }
}

internal fun sharedToolMenuHasEarlierRows(
    reinstall: Boolean, versions: Boolean, nativePackage: Boolean, cache: Boolean,
): Boolean = reinstall || versions || nativePackage || cache
