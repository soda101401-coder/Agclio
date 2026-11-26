package ai.antigem.data.agent.acp

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class AcpPreferencesTest {
    @Test
    fun legacyCustomKeepsItsIdAndLaunchArguments() {
        val old = """{"id":"custom","name":"Legacy","command":["/tmp/agent","acp"]}"""
        val provider = AcpPreferences.decodeProviders(null, old).single()
        assertEquals("custom", provider.id)
        assertEquals(listOf("/tmp/agent", "acp"), provider.command)
        assertEquals(true, provider.enabled)
        assertEquals(emptyList<AcpProvider>(), AcpPreferences.decodeProviders("[]", old))
    }

    @Test
    fun separateRegistrationsPreserveTheirIdsOnReload() {
        val first = AcpProvider(AcpPreferences.newId(), "Agent", listOf("agent", "acp"))
        val second = first.copy(id = AcpPreferences.newId(), enabled = false)
        assertNotEquals(first.id, second.id)
        assertEquals(listOf(first, second), AcpPreferences.decodeProviders(Json.encodeToString(listOf(first, second)), null))
    }
}
