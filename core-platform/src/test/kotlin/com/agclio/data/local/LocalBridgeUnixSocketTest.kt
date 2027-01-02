package com.agclio.data.local

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalBridgeUnixSocketTest {
    @After
    fun tearDown() {
        LocalBridgeUnixSockets.clearForTests()
    }

    @Test
    fun registersOnlyLoopbackBridgeUrlsAndUnregistersMatchingSocketSafely() {
        LocalBridgeUnixSockets.register("http://127.0.0.1:41234", "/data/cache/agclio-bridge-a.sock")
        assertEquals("/data/cache/agclio-bridge-a.sock", LocalBridgeUnixSockets.socketPathForPort(41234))

        // Remote or HTTPS URLs must never register into the local UDS table.
        LocalBridgeUnixSockets.register("https://example.com:443", "/data/cache/remote.sock")
        assertNull(LocalBridgeUnixSockets.socketPathForPort(443))

        // Unregistering with a stale socket path must not clobber a newer session on the same port.
        LocalBridgeUnixSockets.register("http://127.0.0.1:41234", "/data/cache/agclio-bridge-b.sock")
        LocalBridgeUnixSockets.unregister("http://127.0.0.1:41234", "/data/cache/agclio-bridge-a.sock")
        assertEquals("/data/cache/agclio-bridge-b.sock", LocalBridgeUnixSockets.socketPathForPort(41234))

        LocalBridgeUnixSockets.unregister("http://127.0.0.1:41234", "/data/cache/agclio-bridge-b.sock")
        assertNull(LocalBridgeUnixSockets.socketPathForPort(41234))
    }
}
