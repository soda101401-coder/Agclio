package ai.antigem.theme

import com.termux.view.TerminalView
import org.junit.Assert.assertNotNull
import org.junit.Test

class TerminalViewModuleTest {
    @Test
    fun terminalViewModule_exposesTerminalViewAndThemeTerminal() {
        assertNotNull(TerminalView::class.java)
        assertNotNull(ThemeTerminal)
    }
}
