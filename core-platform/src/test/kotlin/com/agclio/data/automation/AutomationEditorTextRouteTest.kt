package com.agclio.data.automation

import org.junit.Assert.*
import org.junit.Test

class AutomationEditorTextRouteTest {
    @Test fun nodePreferredWithExactUnicodeAndExistingSelection() {
        val old = "前😀后"
        val replacement = editorReplacement(old, "中文", false, 1, 3, false)
        assertEquals("前中文后", replacement)
        assertEquals("完整😀", editorReplacement(old, "完整😀", true, -1, -1, false))
        val writes = mutableListOf<String>()
        assertTrue(dispatchEditorText(replacement, true, { writes += it; true }, { error("IME must not run") }))
        assertEquals(listOf("前中文后"), writes)
    }

    @Test fun rejectedNodeIsNotRetriedThroughIme() {
        var calls = 0
        val accepted = dispatchEditorText("same", true, { calls++; false }, { error("must not replay") })
        assertFalse(accepted)
        assertEquals(1, calls)
    }

    @Test fun ambiguousNodeOutcomeIsNotRetriedThroughIme() {
        val result = runCatching {
            dispatchEditorText("same", true, { error("uncertain result") }, { error("must not replay") })
        }
        assertEquals("uncertain result", result.exceptionOrNull()?.message)
    }

    @Test fun missingNodeCapabilityUsesOnlyExistingImePath() {
        var calls = 0
        assertTrue(dispatchEditorText("字", false, { error("action not supported") }, { calls++; true }))
        assertTrue(dispatchEditorText(null, true, { error("selection cannot be represented") }, { calls++; true }))
        assertEquals(2, calls)
        assertNull(editorReplacement("abc", "字", false, -1, 1, false))
        assertNull(editorReplacement("", "字", false, 0, 1, true))
    }

    @Test fun imeFallbackRequiresExactFocusedEditorNotJustSamePackage() {
        assertTrue(sameEditorConnectionTarget(4, "pkg", 4, "pkg", true, 4))
        assertFalse(sameEditorConnectionTarget(4, "pkg", 5, "pkg", true, 4))
        assertFalse(sameEditorConnectionTarget(4, "pkg", 4, "pkg", false, 4))
        assertFalse(sameEditorConnectionTarget(4, "pkg", 4, "different", true, 4))
        assertFalse(sameEditorConnectionTarget(4, "pkg", 4, "pkg", true, 7))
        val accepted = dispatchEditorText(null, false, { error("no node") }, {
            sameEditorConnectionTarget(4, "pkg", 5, "pkg", true, 4)
        })
        assertFalse(accepted)
    }
}
