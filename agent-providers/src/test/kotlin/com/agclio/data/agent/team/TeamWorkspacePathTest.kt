package com.agclio.data.agent.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TeamWorkspacePathTest {
    private val hostProject = "/data/user/0/com.agclio/files/home/projects/Agclio"
    private val guestProject = "/opt/agclio/projects/Agclio"

    private fun linuxPath(path: String): String =
        if (path == hostProject || path.startsWith("$hostProject/"))
            guestProject + path.removePrefix(hostProject)
        else path

    @Test fun sharedChildReceivesNativeCwdRegardlessOfHostOrGuestSpelling() {
        // The Codex parent carries both its host-facing workspace identity and
        // real guest cwd. Every child provider receives the same guest path.
        for (path in listOf("$hostProject/sub", "$guestProject/sub")) {
            assertEquals("$guestProject/sub", resolveValidatedTeamCwd(
                guestProject, "file://$hostProject", path, ::linuxPath))
        }
    }

    @Test fun hostSpelledParentCanUseItsOwnGuestAlias() {
        assertEquals("$guestProject/sub", resolveValidatedTeamCwd(
            hostProject, hostProject, "$guestProject/sub", ::linuxPath))
        assertEquals(guestProject, resolveValidatedTeamCwd(
            hostProject, hostProject, null, ::linuxPath))
    }

    @Test fun alreadyNativePrivatePathsRemainUnchanged() {
        assertEquals("/root/private/sub", resolveValidatedTeamCwd(
            "/root/private", "/root/private", "/root/private/sub", ::linuxPath))
    }

    @Test fun noRemoteAliasMappingAndExistingOutsideWorkspaceRejectionRemain() {
        assertEquals("$hostProject/sub", resolveValidatedTeamCwd(hostProject, hostProject, "$hostProject/sub") { it })
        assertThrows(TeamDispatchRefused::class.java) {
            resolveValidatedTeamCwd(guestProject, hostProject, "$hostProject/../Other", ::linuxPath)
        }
        assertThrows(TeamDispatchRefused::class.java) {
            resolveValidatedTeamCwd(guestProject, hostProject, "$hostProject\u0000", ::linuxPath)
        }
    }
}
