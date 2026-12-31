package com.agclio.ui.components

import org.junit.Assert.*
import org.junit.Test

class WebViewRendererLifecycleTest {
    @Test fun rendererExitInvalidatesCallbacksBeforeCleanupAndReportsOnlyOnce() {
        val lifetime = WebViewRendererLifecycle()
        val effects = mutableListOf<String>()
        assertTrue(lifetime.onRendererExit({
            assertFalse(lifetime.isActive)
            effects += "detach and destroy"
        }, {
            assertFalse(lifetime.isActive)
            effects += "report loss"
        }))
        assertTrue(lifetime.onRendererExit({ fail("already destroyed") }, { fail("duplicate notification") }))
        assertEquals(listOf("detach and destroy", "report loss"), effects)
    }

    @Test fun releasedViewCannotReportLossIntoReplacement() {
        val old = WebViewRendererLifecycle()
        val replacement = WebViewRendererLifecycle()
        old.retire()
        assertTrue(old.onRendererExit({ fail("already released") }, { fail("late callback") }))
        assertFalse(old.isActive)
        assertTrue(replacement.isActive)
    }
}
