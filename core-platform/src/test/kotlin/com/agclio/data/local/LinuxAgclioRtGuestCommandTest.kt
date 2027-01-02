package com.agclio.data.local

import org.junit.Assert.assertEquals
import org.junit.Test

class LinuxAgclioRtGuestCommandTest {
    @Test fun relativeCommandUsesShellPathLookupWithNativeUmask() {
        val actual = buildList {
            appendAgclioRtGuestCommand(
                "/workspace/a b",
                linkedMapOf("EMPTY" to "", "PATH" to "/a::/b", "VALUE" to "--", "EQUALS" to "a=b \n中文"),
                listOf("node", "--", "", "x y"),
            )
        }
        assertEquals(listOf("-w", "/workspace/a b", "--umask", "022", "--guest-env",
            "EMPTY=", "PATH=/a::/b", "VALUE=--", "EQUALS=a=b \n中文", "--",
            "/bin/sh", "-c", "exec \"\$@\"", "sh", "node", "--", "", "x y"), actual)
    }

    @Test fun absoluteCommandLaunchesDirectlyWithoutShellWrapper() {
        assertEquals(listOf("-w", "/", "--umask", "022", "--guest-env", "--", "/bin/true"),
            buildList { appendAgclioRtGuestCommand("/", emptyMap(), listOf("/bin/true")) })

        assertEquals(
            listOf("-w", "/workspace", "--umask", "022", "--guest-env", "HOME=/root", "--",
                "/bin/sh", "-c", "echo hi"),
            buildList {
                appendAgclioRtGuestCommand(
                    "/workspace",
                    mapOf("HOME" to "/root"),
                    listOf("/bin/sh", "-c", "echo hi"),
                )
            },
        )
    }
}
