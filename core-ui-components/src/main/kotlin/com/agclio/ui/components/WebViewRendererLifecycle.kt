package com.agclio.ui.components

/**
 * A renderer's callbacks belong to one WebView lifetime, even if a Compose host replaces its child.
 * Retirement and renderer exit are main-thread operations; request interception may read the flag
 * from WebView's worker thread.
 */
internal class WebViewRendererLifecycle {
    @Volatile
    var isActive: Boolean = true
        private set

    fun retire() { isActive = false }

    fun onRendererExit(dispose: () -> Unit, report: () -> Unit): Boolean {
        if (!isActive) return true
        retire()
        dispose()
        report()
        return true
    }
}
