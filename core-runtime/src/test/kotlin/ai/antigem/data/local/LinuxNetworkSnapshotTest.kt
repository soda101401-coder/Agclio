package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class LinuxNetworkSnapshotTest {
    private fun ready(id: Long = 1L) = LinuxNetworkSnapshot().available(id)
        .capabilities(id, true, setOf(LinuxNetworkTransport.WIFI))
        .links(id, listOf("192.0.2.1"), LinuxPrivateDns.OFF, "wlan0", null, true, true, 0)
        .blocked(id, false)

    @Test fun handoverRejectsOldNetworkEvents() {
        val next = ready().available(2L)
        assertTrue(next.servers.isEmpty())
        assertEquals(next, next.lost(1L))
        assertEquals(next, next.capabilities(1L, true, setOf(LinuxNetworkTransport.WIFI)))
        assertEquals(next, next.links(1L, listOf("192.0.2.1"), LinuxPrivateDns.OFF, null, null, true, false, 0))
        assertFalse(next.directAllowed)
    }

    @Test fun lossAndRecoveryDoNotEquatePresenceWithValidation() {
        val lost = ready().lost(1L)
        assertEquals(LinuxNetworkStatus.OFFLINE, lost.status)
        assertEquals(listOf("192.0.2.2"), lost.directServers(listOf("192.0.2.2")))
        val next = lost.available(2L).capabilities(2L, false, setOf(LinuxNetworkTransport.CELLULAR))
        assertEquals(LinuxNetworkStatus.UNVALIDATED, next.status)
        assertFalse(next.directAllowed)
        assertEquals(LinuxNetworkStatus.VALIDATED, ready(2L).status)
    }

    @Test fun automaticDnsRespectsKnownPolicyAndManualConfigurationIsPreserved() {
        val state = ready()
        val manual = listOf("198.51.100.53")
        assertEquals(state.servers, state.directServers(null))
        assertEquals(manual, state.directServers(manual))
        for (restricted in listOf(state.copy(privateDns = LinuxPrivateDns.STRICT),
            state.copy(privateDns = LinuxPrivateDns.OPPORTUNISTIC), state.copy(blocked = true))) {
            assertTrue(restricted.directServers(null).isEmpty())
            assertEquals(manual, restricted.directServers(manual))
        }
    }

    @Test fun ipv6NetworkPreservesAssignedDnsAndSearchDomains() {
        val state = LinuxNetworkSnapshot().available(9L).links(9L, listOf("2001:db8::53"),
            LinuxPrivateDns.OFF, "rmnet0", "64:ff9b::/96", false, true, 0, listOf("corp.example"))
        assertEquals(listOf("2001:db8::53"), state.directServers(null))
        assertEquals(listOf("corp.example"), state.searchDomains)
        assertFalse(state.requiresAndroidHttps)
        assertTrue(state.available(10L).searchDomains.isEmpty())
    }

    @Test fun vpnInheritsAssignedDnsWithoutCompatibilityProxy() {
        val state = ready().copy(transports = setOf(LinuxNetworkTransport.VPN), blocked = null)
        assertEquals(state.servers, state.directServers(null))
        assertFalse(state.requiresAndroidHttps)
        assertTrue(state.copy(privateDns = LinuxPrivateDns.STRICT).requiresAndroidHttps)
        assertTrue(state.copy(privateDns = LinuxPrivateDns.OPPORTUNISTIC).requiresAndroidHttps)
        assertTrue(state.copy(servers = emptyList()).requiresAndroidHttps)
        assertFalse(state.copy(blocked = true).requiresAndroidHttps)
        assertFalse(state.lost(1L).requiresAndroidHttps)
    }

    @Test fun authProbesAreEmptyPostRequestsToFixedEndpoints() {
        for (endpoint in LinuxNetworkDiagnostics.AuthEndpoint.entries) {
            val script = LinuxNetworkDiagnostics.authProbeScript(endpoint)
            assertTrue(script.contains(endpoint.url))
            assertTrue(script.contains("--request POST --data ''"))
            assertTrue(script.contains("-o /dev/null"))
            assertTrue(script.contains("--no-insecure"))
            assertTrue(script.contains("curl exit="))
        }
    }

    @Test fun systemResponsesAndGuestMarkersAreDistinct() {
        assertEquals(LinuxNetworkCheck.PASSED, LinuxNetworkDiagnostics.classify(listOf("192.0.2.1"), 0).status)
        assertEquals(LinuxNetworkCheck.NO_DATA, LinuxNetworkDiagnostics.classify(emptyList(), 0).status)
        assertEquals(3, LinuxNetworkDiagnostics.classify(emptyList(), 3).rcode)
        assertEquals(LinuxNetworkCheck.FAILED, LinuxNetworkDiagnostics.classify(emptyList(), 3).status)
        assertEquals(LinuxNetworkCheck.FAILED, LinuxNetworkDiagnostics.guestResult(0, "unrelated").status)
        assertEquals(LinuxNetworkCheck.MISSING, LinuxNetworkDiagnostics.guestResult(127, "agclio-network=missing").status)
        assertEquals(LinuxNetworkCheck.PASSED, LinuxNetworkDiagnostics.guestResult(0, "agclio-network=ready").status)
        assertEquals(LinuxNetworkCheck.FAILED, LinuxNetworkDiagnostics.guestResult(1, "agclio-network=ready").status)
    }
}
