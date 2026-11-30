package ai.antigem.data.local

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class LinuxPlatformErrorTest {
    @Test fun onlyObservedErrnoAndLinkerTextAreClassified() {
        assertEquals("EACCES", LinuxCompatibility.observedError("exec failed: error=13, Permission denied"))
        assertEquals("EPERM", LinuxCompatibility.observedError("mmap errno=1"))
        assertEquals("ENOEXEC", LinuxCompatibility.observedError("exec: os error 8"))
        assertEquals("ENOENT", LinuxCompatibility.observedError("error=2"))
        assertNull(LinuxCompatibility.observedError("exit=127"))
        assertNull(LinuxCompatibility.observedError("permission denied"))
        assertTrue(LinuxCompatibility.observedError(
            "CANNOT LINK EXECUTABLE: library \"libx.so\" not found")!!.contains("dynamic dependency"))
    }

    @Test fun stageAndOriginalCauseSurvive() {
        val message = LinuxCompatibility.failureDetail("Guest preflight", IOException("exec error=13"))
        assertTrue(message.contains("Guest preflight"))
        assertTrue(message.contains("EACCES"))
        assertTrue(message.contains("exec error=13"))
        assertFalse(message.contains("SELinux"))
    }
}
