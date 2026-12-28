package com.agclio.data.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayWindowScopeTest {
    private data class Window(val id: Int, val display: Int, val active: Boolean = false, val focused: Boolean = false) {
        var released = 0
        var contentReads = 0
        fun read(): Int { contentReads++; return id }
    }

    @Test fun defaultDisplayDoesNotReadAnActiveExternalWindow() {
        val external = Window(2, 9, active = true)
        val main = Window(1, 0, focused = true)
        val selected = withDisplayWindowScope(listOf(external, main), 0, { it.display }, { it.released++ }) { windows ->
            (windows.firstOrNull { it.active } ?: windows.firstOrNull { it.focused })?.read()
        }
        assertEquals(1, selected)
        assertEquals(0, external.contentReads)
        assertEquals(1, main.contentReads)
        assertEquals(1, external.released)
        assertEquals(1, main.released)
    }

    @Test fun activeWindowOnTheSingleDefaultDisplayIsKept() {
        val main = Window(5, 0, active = true)
        assertEquals(5, withDisplayWindowScope(listOf(main), 0, { it.display }, { it.released++ }) {
            it.singleOrNull()?.read()
        })
        assertEquals(1, main.released)
    }

    @Test fun noDefaultDisplayWindowDoesNotBorrowExternalContent() {
        val external = Window(2, 9, active = true)
        assertNull(withDisplayWindowScope(listOf(external), 0, { it.display }, { it.released++ }) {
            it.firstOrNull()?.read()
        })
        assertEquals(0, external.contentReads)
        assertEquals(1, external.released)
    }

    @Test fun allWindowHandlesAreReleasedOnReadFailure() {
        val windows = listOf(Window(1, 0), Window(2, 9))
        val failure = runCatching {
            withDisplayWindowScope(windows, 0, { it.display }, { it.released++ }) { error("read failed") }
        }
        assertTrue(failure.isFailure)
        assertTrue(windows.all { it.released == 1 })
    }
}
