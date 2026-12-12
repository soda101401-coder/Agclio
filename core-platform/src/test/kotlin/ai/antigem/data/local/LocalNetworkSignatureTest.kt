package ai.antigem.data.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworkSignatureTest {

    private val baseline = LocalNetworkSignature(
        proxyHost = "127.0.0.1",
        proxyPort = 7890,
        pacUrl = "",
        networkHandle = 1001L,
        hasVpn = true,
        privateDnsActive = false,
    )

    @Test
    fun `initial seed or offline state does not trigger refresh`() {
        assertFalse(LocalNetworkSignature.requiresDaemonRefresh(null, baseline))
        assertFalse(LocalNetworkSignature.requiresDaemonRefresh(baseline, null))
        assertFalse(LocalNetworkSignature.requiresDaemonRefresh(null, null))
    }

    @Test
    fun `identical signature does not trigger refresh`() {
        assertFalse(LocalNetworkSignature.requiresDaemonRefresh(baseline, baseline.copy()))
    }

    @Test
    fun `disabling or changing proxy triggers refresh`() {
        val proxyOff = baseline.copy(proxyHost = "", proxyPort = -1)
        val portChanged = baseline.copy(proxyPort = 7891)
        val pacChanged = baseline.copy(pacUrl = "http://127.0.0.1:8080/pac")
        assertTrue(LocalNetworkSignature.requiresDaemonRefresh(baseline, proxyOff))
        assertTrue(LocalNetworkSignature.requiresDaemonRefresh(baseline, portChanged))
        assertTrue(LocalNetworkSignature.requiresDaemonRefresh(baseline, pacChanged))
    }

    @Test
    fun `toggling vpn or switching network triggers refresh`() {
        val vpnOff = baseline.copy(hasVpn = false)
        val switchedToCellular = baseline.copy(networkHandle = 2002L)
        val privateDnsOn = baseline.copy(privateDnsActive = true)
        assertTrue(LocalNetworkSignature.requiresDaemonRefresh(baseline, vpnOff))
        assertTrue(LocalNetworkSignature.requiresDaemonRefresh(baseline, switchedToCellular))
        assertTrue(LocalNetworkSignature.requiresDaemonRefresh(baseline, privateDnsOn))
    }
}
