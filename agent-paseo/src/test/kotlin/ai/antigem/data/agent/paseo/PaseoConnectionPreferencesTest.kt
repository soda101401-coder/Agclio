package ai.antigem.data.agent.paseo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PaseoConnectionPreferencesTest {
    @Test
    fun defaultConfigUsesAutomaticDiscoveryAndTheDocumentedLoopbackSuggestion() {
        val config = PaseoConnectionConfig.default()

        assertEquals(PaseoConnectionMode.AUTO, config.mode)
        assertEquals("ws://127.0.0.1:6767/ws", config.endpoint)
        assertEquals(PaseoAuthMode.LOCAL_CREDENTIAL, config.authMode)
        assertTrue(config.dataDirectory.isBlank())
    }

    @Test
    fun redactedDescriptionNeverContainsPasswordOrCredential() {
        val config = PaseoConnectionConfig(
            mode = PaseoConnectionMode.MANUAL,
            endpoint = "ws://127.0.0.1:6767/ws",
            authMode = PaseoAuthMode.PASSWORD,
            dataDirectory = "/data/user/0/example/.paseo",
            password = "super-secret",
            localCredential = "local-secret"
        )

        val description = config.redactedDescription()

        assertFalse(description.contains("super-secret"))
        assertFalse(description.contains("local-secret"))
        assertTrue(description.contains("MANUAL"))
        assertTrue(description.contains("127.0.0.1:6767"))
    }

    @Test
    fun noAuthIsExplicitAndOnlyAllowedForLoopbackTargets() {
        val loopback = PaseoConnectionConfig(
            mode = PaseoConnectionMode.MANUAL,
            endpoint = "ws://127.0.0.1:6767/ws",
            authMode = PaseoAuthMode.NONE
        )
        val remote = loopback.copy(endpoint = "ws://daemon.example/ws")

        assertTrue(loopback.allowsExplicitNoAuth())
        assertFalse(remote.allowsExplicitNoAuth())
    }
}
