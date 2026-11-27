package ai.antigem.data.local

import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class LinuxExecutorTest {
    @Test fun bothExecutorsProvisionTheSameContainer() {
        val distro = LinuxTerminalRuntime.UBUNTU
        val proot = distro.launchCommand()
        val crest = distro.launchCommand(LinuxExecutor.CREST, "/native path/libcrest_chroot.so")
        assertTrue(proot.contains(distro.image))
        assertTrue(crest.contains(distro.image))
        assertTrue(crest.contains("/containers/${distro.container}/rootfs"))
        assertTrue(crest.contains("'/native path/libcrest_chroot.so'"))
        assertTrue(crest.contains("--probe"))
        assertTrue(crest.contains("/.l2s"))
        assertFalse(crest.contains("login --isolated"))
        assertFalse(crest.contains("--rewrite"))
        assertFalse(crest.contains("link2symlink"))
    }
}
