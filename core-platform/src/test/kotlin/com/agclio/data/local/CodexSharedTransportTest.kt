package com.agclio.data.local

import org.junit.Assert.*
import org.junit.Test

class CodexSharedTransportTest {
    @Test fun nativeSocketTemplateAndSeparateArguments() {
        val path = CodexSharedTransport.socketTemplate("/tmp")
        assertEquals("/tmp/agc-__AGC_SOCKET_ID_/c.sock", path)
        val args = CodexSharedTransport.argv("/bin/sh", "/path with space/codex", path)
        assertEquals(listOf("/path with space/codex", path, "-c", "default_permissions=\":danger-full-access\"",
            "-c", "features.default_mode_request_user_input=true"),
            args.drop(4))
        assertTrue(args[2].contains("\"${'$'}cli\" \"${'$'}@\" app-server --listen"))
        assertFalse(args[2].contains("\"${'$'}cli\" \"${'$'}@\" app-server proxy"))
        assertTrue(args[2].contains("app-server proxy --sock"))
        assertTrue(args[2].contains("umask 077"))
    }
    @Test fun localAppServerDefaultsDoNotOverrideApprovalPolicy() {
        assertEquals(listOf("/path with space/codex", "-c", "default_permissions=\":danger-full-access\"",
            "-c", "features.default_mode_request_user_input=true", "app-server"),
            CodexSharedTransport.localAppServerArgv("/path with space/codex"))
    }

    @Test fun nativeQuestionsDoNotChangeUserSandboxOrCollaborationMode() {
        val features = listOf("-c", "features.default_mode_request_user_input=true")
        assertEquals(listOf("/codex") + features + "app-server",
            CodexSharedTransport.localAppServerArgv("/codex", disableSandbox = false))
        val args = CodexSharedTransport.argv("/bin/sh", "/codex", "/tmp/c.sock", disableSandbox = false)
        assertEquals(listOf("/codex", "/tmp/c.sock") + features, args.drop(4))
        assertFalse(args.any { it == "--strict-config" || it.contains("collaborationMode") || it.contains("approval_policy") })
        assertTrue(args[2].contains("app-server proxy --sock"))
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
}
