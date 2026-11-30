package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class CodexSharedTransportTest {
    private val id = "01234567-89ab-cdef-0123-456789abcdef"
    @Test fun shortPrivateSocketAndSeparateArguments() {
        val path = CodexSharedTransport.socketPath("/tmp", id)
        assertEquals("/tmp/agc-0123456789abcdef/c.sock", path)
        val args = CodexSharedTransport.argv("/bin/sh", "/path with space/codex", path)
        assertEquals(listOf("/path with space/codex", path), args.takeLast(2))
        assertTrue(args[2].contains("app-server proxy --sock"))
        assertTrue(args[2].contains("umask 077"))
    }
    @Test fun socketLimitAppliesToTranslatedHostPathAndUtf8Bytes() {
        CodexSharedTransport.requireSocketPath("/" + "x".repeat(106))
        for (path in listOf("/" + "x".repeat(107), "/" + "界".repeat(36), "/tmp/a\u0000b")) {
            try {
                CodexSharedTransport.requireSocketPath(path)
                fail("Expected rejection of invalid or overlong socket path")
            } catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun unsupportedVersionDoesNotSelectSharedMode() {
        val server = LocalCommandResult(0, "--listen unix://", 0)
        val proxy = LocalCommandResult(0, "--sock", 0)
        val tui = LocalCommandResult(0, "--remote", 0)
        assertTrue(CodexSharedTransport.supported(server, proxy, tui))
        assertFalse(CodexSharedTransport.supported(server, proxy.copy(exitCode = 1), tui))
        assertFalse(CodexSharedTransport.supported(server, proxy, tui.copy(output = "")))
    }
}
