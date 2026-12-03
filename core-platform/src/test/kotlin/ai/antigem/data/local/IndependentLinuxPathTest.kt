package ai.antigem.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IndependentLinuxPathTest {
    @Test fun normalizesArchiveRelativePaths() {
        assertEquals("usr/bin/sh", LinuxEnvironmentManager.archivePath("./usr/bin/sh"))
        assertEquals("usr/lib", LinuxEnvironmentManager.archivePath("usr/lib/"))
        assertEquals("", LinuxEnvironmentManager.archivePath("./"))
    }

    @Test fun rejectsTraversalAndWhiteouts() {
        for (path in listOf("/etc/passwd", "usr/../../host", "../host", "usr/.wh.file", "foo\\bar")) {
            assertTrue(path, runCatching { LinuxEnvironmentManager.archivePath(path) }.isFailure)
        }
    }

    @Test fun requiresFullDigest() {
        assertTrue(LinuxEnvironmentManager.validDigest("sha256:" + "a".repeat(64)))
        assertFalse(LinuxEnvironmentManager.validDigest("sha256:abc"))
    }
}
