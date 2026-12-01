package ai.antigem.data.local

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class LinuxHttpsProxyTest {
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

    @Test fun proxyDefaultsDoNotReplaceExplicitProxyOrLocalExclusions() {
        val defaults = LinuxHttpsProxy.environment("http://proxy", emptyMap())
        assertEquals("http://proxy", defaults["HTTPS_PROXY"])
        assertEquals(defaults["HTTPS_PROXY"], defaults["https_proxy"])
        assertTrue(defaults.getValue("NO_PROXY").contains("127.0.0.1"))
        assertEquals("1", defaults["NODE_USE_ENV_PROXY"])
        assertEquals("0", LinuxHttpsProxy.environment("http://proxy", mapOf("NODE_USE_ENV_PROXY" to "0"))["NODE_USE_ENV_PROXY"])
        assertTrue(LinuxHttpsProxy.environment("http://proxy", mapOf("https_proxy" to "custom")).isEmpty())
        assertEquals("example.org", LinuxHttpsProxy.environment("http://proxy", mapOf("NO_PROXY" to "example.org"))["no_proxy"])
    }
}
