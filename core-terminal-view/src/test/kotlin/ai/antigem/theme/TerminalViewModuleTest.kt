package ai.antigem.theme

import com.termux.view.TerminalView
import ai.antigem.ui.components.terminalSessionTone
import ai.antigem.ui.designsystem.DsStatusTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class TerminalViewModuleTest {
    @Test
    fun terminalSessionToneDistinguishesExitAndConnection() {
        assertEquals(DsStatusTone.NEUTRAL, terminalSessionTone(true, 0, true, true, false))
        assertEquals(DsStatusTone.DANGER, terminalSessionTone(true, 1, true, true, false))
        assertEquals(DsStatusTone.WARNING, terminalSessionTone(false, null, true, false, false))
        assertEquals(DsStatusTone.WARNING, terminalSessionTone(false, null, true, true, true))
        assertEquals(DsStatusTone.SUCCESS, terminalSessionTone(false, null, true, true, false))
        assertEquals(DsStatusTone.NEUTRAL, terminalSessionTone(false, null, false, true, false))
    }

    @Test
    fun terminalViewModule_exposesTerminalViewAndThemeTerminal() {
        assertNotNull(TerminalView::class.java)
        assertNotNull(ThemeTerminal)
    }
}
