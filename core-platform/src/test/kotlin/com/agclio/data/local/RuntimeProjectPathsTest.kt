package com.agclio.data.local

import org.junit.Assert.assertEquals
import org.junit.Test

class RuntimeProjectPathsTest {
    @Test fun sharedPathsRoundTripWithoutRewritingPrivatePaths() {
        val host = "/data/user/0/example/files/home/projects"
        val guest = LinuxEnvironmentManager.GUEST_PROJECTS
        assertEquals(guest, RuntimeProjectPaths.translate(host, host, true))
        assertEquals("$guest/repo/src", RuntimeProjectPaths.translate("$host/repo/src", host, true))
        assertEquals("$host/repo/src", RuntimeProjectPaths.translate("$guest/repo/src", host, false))
        assertEquals("$host-other/repo", RuntimeProjectPaths.translate("$host-other/repo", host, true))
        assertEquals("$host/../credentials", RuntimeProjectPaths.translate("$host/../credentials", host, true))
        assertEquals("/root/private", RuntimeProjectPaths.translate("/root/private", host, false))
        assertEquals("repo", RuntimeProjectPaths.translate("repo", host, true))
        val alias = "/data/data/example/files/home/projects"
        assertEquals("$guest/repo", RuntimeProjectPaths.translate("$alias/repo", host, true, alias))
        assertEquals("$alias-other/repo", RuntimeProjectPaths.translate("$alias-other/repo", host, true, alias))
        assertEquals("$host/repo", RuntimeProjectPaths.translate("$alias/repo", host, false, alias))
        assertEquals("$host/repo", RuntimeProjectPaths.translate("$guest/repo", host, false, alias))
    }
    @org.junit.Test fun identityDoesNotConflateSharedMountWithPrivateGuest() {
        val host = "/data/user/0/ai.antigcn/files/home/projects"
        val alias = "/data/data/ai.antigcn/files/home/projects"
        assertEquals("/opt/agclio/projects/repo", RuntimeProjectPaths.identity("$host/repo", host, alias))
        assertEquals("/opt/agclio/projects/repo", RuntimeProjectPaths.identity("$alias/repo", host, alias))
        assertEquals("/root/repo", RuntimeProjectPaths.identity("/root/repo", host, alias))
        assertEquals("/data/user/0/other/files/home/projects/repo", RuntimeProjectPaths.identity("/data/user/0/other/files/home/projects/repo", host, alias))
        val owner = "/@agclio-guest/agclio-debian/1:2/root"
        assertEquals("/root/repo", RuntimeProjectPaths.guestPrivateCwd("$owner/repo", owner))
        assertEquals(null, RuntimeProjectPaths.guestPrivateCwd("/@agclio-guest/agclio-ubuntu/1:2/root/repo", owner))
        assertEquals(null, RuntimeProjectPaths.guestPrivateCwd("$owner/../other", owner))
    }

}
