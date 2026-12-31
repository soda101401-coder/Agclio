package com.agclio.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExplicitSideQuestionTest {
    @Test fun onlyExplicitCommandsUseTheSideRequest() {
        assertEquals("why?", explicitSideQuestion("/btw why?"))
        assertEquals("status", explicitSideQuestion(" /SIDE\nstatus "))
        assertEquals("", explicitSideQuestion("/btw"))
        assertNull(explicitSideQuestion("/btwxyz not a question"))
        assertNull(explicitSideQuestion("keep working, /btw why?"))
        assertNull(explicitSideQuestion("please stop"))
    }
}
