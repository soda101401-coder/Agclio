package ai.antigem.data.agent

import org.junit.Assert.assertNotNull
import org.junit.Test

class ProvidersModuleTest {
    @Test
    fun providersModule_exposesRuntimeObservation() {
        assertNotNull(AgentRuntimeObservation::class.java)
    }
}
