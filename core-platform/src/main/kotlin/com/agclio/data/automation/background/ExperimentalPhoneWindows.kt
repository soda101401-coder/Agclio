package com.agclio.data.automation.background

import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.agclio.data.automation.AndroidUiTreeRead
import com.agclio.data.automation.AutomationAccessibilityService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Never read default-display or unrelated app content when the independent display is selected. */
internal object ExperimentalPhoneWindows {
    fun hasTarget(service: AutomationAccessibilityService, displayId: Int, targetPackage: String): Boolean {
        val target = root(service, displayId, targetPackage, prefetch = 0) ?: return false
        @Suppress("DEPRECATION")
        target.recycle()
        return true
    }

    suspend fun awaitTarget(displayId: Int, targetPackage: String): Boolean {
        val service = AutomationAccessibilityService.instance ?: return false
        return withTimeoutOrNull(4_000L) {
            service.uiChanges.first {
                if (AutomationAccessibilityService.instance !== service) return@first true
                hasTarget(service, displayId, targetPackage)
            }
            AutomationAccessibilityService.instance === service
        } ?: false
    }

    fun owns(node: AccessibilityNodeInfo, displayId: Int): Boolean {
        val window = node.window ?: return false
        return try {
            displayId != Display.DEFAULT_DISPLAY && window.displayId == displayId && window.id == node.windowId
        } finally {
            @Suppress("DEPRECATION")
            window.recycle()
        }
    }

    /** Android's actual active/focused window on the named display; never one from display 0. */
    fun root(
        service: AutomationAccessibilityService, displayId: Int, targetPackage: String? = null,
        prefetch: Int = AndroidUiTreeRead.PREFETCH,
    ): AccessibilityNodeInfo? = roots(service, displayId, false, prefetch).firstOrNull()?.let { root ->
        if (targetPackage == null || root.packageName?.toString() == targetPackage) root else {
            @Suppress("DEPRECATION")
            root.recycle()
            null
        }
    }

    fun roots(
        service: AutomationAccessibilityService, displayId: Int, allWindows: Boolean,
        prefetch: Int = AndroidUiTreeRead.PREFETCH,
    ): List<AccessibilityNodeInfo> {
        if (displayId == Display.DEFAULT_DISPLAY || displayId < 0) return emptyList()
        val all = service.windowsOnAllDisplays
        try {
            val windows = all.get(displayId)?.filter { it.displayId == displayId }.orEmpty()
            val active = windows.firstOrNull { it.isActive } ?: windows.firstOrNull { it.isFocused }
                ?: windows.firstOrNull() ?: return emptyList()
            fun read(window: AccessibilityWindowInfo): AccessibilityNodeInfo? {
                val root = window.getRoot(prefetch) ?: return null
                val pkg = root.packageName?.toString()
                if (pkg != null && root.windowId == window.id &&
                    AutomationAccessibilityService.isNavigationAllowed(window.type, pkg, root)) return root
                @Suppress("DEPRECATION")
                root.recycle()
                return null
            }
            // Do not inspect behind a protected active window. Additional windows are read only on explicit request.
            val primary = read(active) ?: return emptyList()
            if (!allWindows) return listOf(primary)
            return listOf(primary) + windows.filter { it.id != active.id }.mapNotNull(::read)
        } finally {
            for (i in 0 until all.size()) {
                @Suppress("DEPRECATION")
                all.valueAt(i).forEach { it.recycle() }
            }
        }
    }
}
