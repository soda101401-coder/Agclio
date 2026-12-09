package ai.antigem.data.preferences

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthPreferencesUrlTest {
    @Test
    fun configureBuildPorts_updatesDefaultLocalUrls() {
        AuthPreferences.configureBuildPorts(bridgePort = 1240, hubPort = 1241)
        assertEquals("http://127.0.0.1:1241", AuthPreferences.defaultLocalHubUrl(chroot = false))
        assertEquals("http://127.0.0.1:1240", AuthPreferences.defaultLocalBridgeUrl(chroot = false))
        assertEquals("http://127.0.0.1:1341", AuthPreferences.defaultLocalHubUrl(chroot = true))
        assertEquals("http://127.0.0.1:1340", AuthPreferences.defaultLocalBridgeUrl(chroot = true))
    }

    @Test
    fun urlHelpers_handleLoopbackAndWsConversion() {
        assertTrue(AuthPreferences.isLoopbackHost("127.0.0.1"))
        assertTrue(AuthPreferences.isLoopbackHost("localhost"))
        assertFalse(AuthPreferences.isLoopbackHost("192.168.1.50"))
        assertEquals("ws://127.0.0.1:1240", AuthPreferences.toWsUrl("http://127.0.0.1:1240"))
        assertEquals("wss://example.com", AuthPreferences.toWsUrl("https://example.com"))
    }

    @Test
    fun memoryEndpointEligibilityMatchesRemoteModeAndBothHosts() {
        val bridge = "http://127.0.0.1:1240"
        val hub = "http://[::1]:1241"
        assertFalse(AuthPreferences.isRemoteEndpoint(false, bridge, hub))
        assertTrue(AuthPreferences.isRemoteEndpoint(true, bridge, hub))
        assertTrue(AuthPreferences.isRemoteEndpoint(false, "https://bridge.example", hub))
        assertTrue(AuthPreferences.isRemoteEndpoint(false, bridge, "https://hub.example"))
        assertTrue(AuthPreferences.isRemoteEndpoint(false, "", hub))
    }

    @Test
    fun securityToken_andEdgeHeaderValidation() {
        val token = AuthPreferences.generateRandomToken()
        assertEquals(AuthPreferences.TOKEN_LENGTH, token.length)
        assertTrue(AuthPreferences.isValidEdgeName("X-AntiGem-Edge"))
        assertFalse(AuthPreferences.isValidEdgeName("Bad Header\n"))
    }
}
