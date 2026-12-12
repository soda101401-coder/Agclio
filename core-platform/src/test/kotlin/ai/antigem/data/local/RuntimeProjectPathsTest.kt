package ai.antigem.data.local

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
}
