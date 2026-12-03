package ai.antigem.data.local

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class LinuxHttpsProxyTest {
    @Test fun launchEndpointIsReusedAndIndependentOfDnsObservation() {
        try {
            val first = LinuxHttpsProxy.processEndpoint()
            // Stopping resolver observation must not destroy the launch transport.
            LinuxGuestDns.stop()
            assertEquals(first, LinuxHttpsProxy.processEndpoint())
            Socket("127.0.0.1", URI(first).port).use { assertTrue(it.isConnected) }
        } finally {
            LinuxHttpsProxy.closeProcessEndpoint()
        }
    }

    @Test fun authenticatedTunnelPreservesBytesAndRejectsUnauthenticatedClients() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { origin ->
            origin.soTimeout = 5000
            val echo = Thread {
                runCatching {
                    origin.accept().use { peer ->
                        peer.soTimeout = 5000
                        val payload = ByteArray(4)
                        java.io.DataInputStream(peer.getInputStream()).readFully(payload)
                        peer.getOutputStream().write(payload)
                    }
                }
            }.apply { isDaemon = true; start() }
            LinuxHttpsProxy.start().use { proxy ->
                val uri = URI(proxy.endpoint)
                fun open() = Socket("127.0.0.1", uri.port).apply { soTimeout = 5000 }
                fun request(socket: Socket, auth: String) {
                    socket.getOutputStream().write(("CONNECT localhost:${origin.localPort} HTTP/1.1\r\n" +
                        auth + "\r\n").toByteArray())
                }
                open().use { denied ->
                    request(denied, "")
                    assertTrue(denied.getInputStream().bufferedReader().readLine().contains("407"))
                }
                open().use { allowed ->
                    val auth = Base64.getEncoder().encodeToString(uri.userInfo.toByteArray())
                    request(allowed, "Proxy-Authorization: Basic $auth\r\n")
                    val input = allowed.getInputStream()
                    val header = java.io.ByteArrayOutputStream()
                    var tail = 0
                    while (tail != 0x0d0a0d0a) {
                        val byte = input.read()
                        assertTrue(byte >= 0)
                        header.write(byte)
                        tail = (tail shl 8) or byte
                    }
                    assertTrue(header.toString().contains("200 Connection Established"))
                    val payload = byteArrayOf(0, 1, 2, -1)
                    allowed.getOutputStream().write(payload)
                    val received = ByteArray(payload.size)
                    java.io.DataInputStream(input).readFully(received)
                    assertArrayEquals(payload, received)
                }
            }
            echo.join(5000)
            assertFalse(echo.isAlive)
        }
    }

    @Test fun authenticatedSocksConnectUsesRemoteNameResolution() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { origin ->
            origin.soTimeout = 5000
            val echo = Thread {
                origin.accept().use { peer ->
                    peer.soTimeout = 5000
                    peer.getOutputStream().write(peer.getInputStream().read())
                }
            }.apply { isDaemon = true; start() }
            LinuxHttpsProxy.start().use { proxy ->
                val uri = URI(proxy.endpoint)
                fun open() = Socket("127.0.0.1", uri.port).apply { soTimeout = 5000 }
                open().use { denied ->
                    denied.getOutputStream().write(byteArrayOf(5, 1, 0))
                    assertEquals(5, denied.getInputStream().read())
                    assertEquals(255, denied.getInputStream().read())
                }
                open().use { allowed ->
                    val input = java.io.DataInputStream(allowed.getInputStream())
                    val output = allowed.getOutputStream()
                    output.write(byteArrayOf(5, 1, 2))
                    assertEquals(5, input.readUnsignedByte())
                    assertEquals(2, input.readUnsignedByte())
                    val user = uri.userInfo.substringBefore(':').toByteArray()
                    val password = uri.userInfo.substringAfter(':').toByteArray()
                    output.write(byteArrayOf(1, user.size.toByte()) + user + byteArrayOf(password.size.toByte()) + password)
                    assertEquals(1, input.readUnsignedByte())
                    assertEquals(0, input.readUnsignedByte())
                    val domain = "localhost".toByteArray()
                    output.write(byteArrayOf(5, 1, 0, 3, domain.size.toByte()) + domain +
                        byteArrayOf((origin.localPort ushr 8).toByte(), origin.localPort.toByte()))
                    val reply = ByteArray(10).also(input::readFully)
                    assertEquals(0, reply[1].toInt())
                    output.write(42)
                    assertEquals(42, input.readUnsignedByte())
                }
            }
            echo.join(5000)
            assertFalse(echo.isAlive)
        }
    }

    @Test fun onlyNonBionicElfRequiresLinuxResolverTransport() {
        assertTrue(TermuxProcessEnvironment.needsLinuxResolver(RuntimeElf("arm64-v8a", null)))
        assertTrue(TermuxProcessEnvironment.needsLinuxResolver(RuntimeElf("arm64-v8a", "/lib/ld-linux-aarch64.so.1")))
        assertFalse(TermuxProcessEnvironment.needsLinuxResolver(RuntimeElf("arm64-v8a", "/system/bin/linker64")))
        assertFalse(TermuxProcessEnvironment.needsLinuxResolver(null))
    }

    @Test fun pacUsesOnlyTheAndroidPublishedLoopbackPort() {
        assertEquals("http://localhost:7890", LinuxHttpsProxy.pacEnvironment(7890, emptyMap())["HTTPS_PROXY"])
        assertTrue(LinuxHttpsProxy.pacEnvironment(-1, emptyMap()).isEmpty())
        assertTrue(LinuxHttpsProxy.pacEnvironment(7890, mapOf("http_proxy" to "custom")).isEmpty())
        assertEquals("http://[2001:db8::1]:7890",
            LinuxHttpsProxy.directEnvironment("2001:db8::1", 7890, emptyList(), emptyMap())["HTTP_PROXY"])
    }

    @Test fun androidDirectProxyTranslatesHostPortAndExclusions() {
        val env = LinuxHttpsProxy.directEnvironment("127.0.0.1", 7890, listOf("*.example.org"), emptyMap())
        assertEquals("http://127.0.0.1:7890", env["HTTP_PROXY"])
        assertEquals(env["HTTP_PROXY"], env["HTTPS_PROXY"])
        assertTrue(env.getValue("NO_PROXY").contains(".example.org"))
        assertTrue(env.getValue("NO_PROXY").contains("127.0.0.1"))
        assertFalse(env.containsKey("AGCLIO_APT_PROXY"))
        assertTrue(LinuxHttpsProxy.directEnvironment("localhost", 7890, emptyList(), mapOf("https_proxy" to "custom")).isEmpty())
        assertTrue(LinuxHttpsProxy.directEnvironment("localhost", -1, emptyList(), emptyMap()).isEmpty())
    }

    @Test fun proxyDefaultsDoNotReplaceExplicitProxyOrLocalExclusions() {
        val defaults = LinuxHttpsProxy.environment("http://proxy", emptyMap())
        assertEquals("http://proxy", defaults["HTTPS_PROXY"])
        assertEquals(defaults["HTTPS_PROXY"], defaults["https_proxy"])
        assertEquals("socks5h://proxy", defaults["AGCLIO_APT_PROXY"])
        assertFalse(defaults.containsKey("ALL_PROXY"))
        assertFalse(defaults.containsKey("all_proxy"))
        assertTrue(defaults.getValue("NO_PROXY").contains("127.0.0.1"))
        assertEquals("1", defaults["NODE_USE_ENV_PROXY"])
        assertEquals("0", LinuxHttpsProxy.environment("http://proxy", mapOf("NODE_USE_ENV_PROXY" to "0"))["NODE_USE_ENV_PROXY"])
        assertTrue(LinuxHttpsProxy.environment("http://proxy", mapOf("https_proxy" to "custom")).isEmpty())
        assertEquals("example.org", LinuxHttpsProxy.environment("http://proxy", mapOf("NO_PROXY" to "example.org"))["no_proxy"])
    }
}
