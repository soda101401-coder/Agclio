package com.agclio.data.local

import org.junit.Assert.assertEquals
import org.junit.Test

class LinuxAgclioRtGuestCommandTest {
    @Test fun explicitEnvironmentRetainsGuestShellAndLiteralArgv() {
        val actual = buildList {
            appendAgclioRtGuestCommand(
                "/workspace/a b",
                linkedMapOf("EMPTY" to "", "PATH" to "/a::/b", "VALUE" to "--", "EQUALS" to "a=b \n中文"),
                listOf("node", "--", "", "x y"),
            )
        }
        assertEquals(listOf("-w", "/workspace/a b", "--guest-env", "EMPTY=", "PATH=/a::/b",
            "VALUE=--", "EQUALS=a=b \n中文", "--", "/bin/sh", "-c", "umask 022; exec \"\$@\"", "sh",
            "node", "--", "", "x y"), actual)
    }

    @Test fun emptyEnvironmentUsesExplicitSeparator() {
        assertEquals(listOf("-w", "/", "--guest-env", "--", "/bin/sh", "-c",
            "umask 022; exec \"\$@\"", "sh", "/bin/true"),
            buildList { appendAgclioRtGuestCommand("/", emptyMap(), listOf("/bin/true")) })
    }
}
