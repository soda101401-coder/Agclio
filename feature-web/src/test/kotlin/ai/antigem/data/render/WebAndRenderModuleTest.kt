package ai.antigem.data.render

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebAndRenderModuleTest {
    @Test
    fun chemNotation_expandsMhchemFormulas() {
        assertTrue(ChemNotation.hasChem("\\ce{2H2O -> 2H2 + O2}"))
        assertFalse(ChemNotation.hasChem("E = mc^2"))
        val expanded = ChemNotation.expand("\\ce{H2O}")
        assertTrue(expanded.contains("H") && expanded.contains("2") && expanded.contains("O"))
    }
}
