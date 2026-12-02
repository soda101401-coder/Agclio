package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class GlibcStdioPlanTest {
    @Test fun callerPreloadAndAuditAreRemovedWithoutChangingHomeOrPath() {
        val plan = TermuxProcessEnvironment.GlibcStdioPlan(listOf("/loader", "--library-path", "/lib", "/cli"), null)
        val env = mutableMapOf("HOME" to "/home", "PATH" to "/bin",
            "LD_PRELOAD" to "/bionic/libtermux-exec.so", "LD_AUDIT" to "/unexpected.so")
        plan.sanitize(env)
        assertEquals(mapOf("HOME" to "/home", "PATH" to "/bin"), env)
    }

    @Test fun onlyBundledAuditShimIsPreserved() {
        val plan = TermuxProcessEnvironment.GlibcStdioPlan(listOf("/loader", "/cli"), "/glibc/shim.so")
        val env = mutableMapOf("LD_PRELOAD" to "/wrong.so", "LD_AUDIT" to "/wrong-audit.so")
        plan.sanitize(env)
        assertEquals(mapOf("LD_AUDIT" to "/glibc/shim.so"), env)
    }
}
