package ai.antigem.data.local

import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class LinuxExecutorTest {
    @Test fun legacyExecutorsOnlyOpenExistingContainer() {
        val distro = LinuxTerminalRuntime.UBUNTU
        val proot = distro.launchCommand()
        val crest = distro.launchCommand(LinuxExecutor.CREST, "/native path/libcrest_chroot.so")
        assertTrue(proot.contains("/containers/${distro.container}/rootfs"))
        assertFalse(proot.contains("pkg install"))
        assertFalse(crest.contains("pkg install"))
        assertFalse(proot.contains("install --name"))
        assertFalse(crest.contains("install --name"))
        assertTrue(crest.contains("/containers/${distro.container}/rootfs"))
        assertTrue(crest.contains("'/native path/libcrest_chroot.so'"))
        assertTrue(crest.contains("--probe"))
        assertTrue(crest.contains("/.l2s"))
        assertFalse(crest.contains("login --isolated"))
        assertFalse(crest.contains("--rewrite"))
        assertFalse(crest.contains("link2symlink"))
    }

    @Test fun crestLaunchArgsOmitRewriteFlagByDefault() {
        val normalArgs = buildCrestLaunchArgs(
            executablePath = "/native/libcrest_chroot.so",
            rootPath = "/data/rootfs",
            mode = LinuxExecutorMode.CREST_NORMAL,
            cwd = "/root",
            environment = mapOf("HOME" to "/root"),
            binds = listOf("/host:/guest"),
            argv = listOf("/bin/sh", "-l")
        )
        assertFalse(normalArgs.contains("-R"))
        assertFalse(normalArgs.contains("--rewrite"))
        assertFalse(normalArgs.contains("--file-backed"))
        assertTrue(normalArgs.contains("--fake-id=0:0"))
        assertTrue(normalArgs.contains("--link2symlink"))
        assertTrue(normalArgs.contains("--shared-proc"))

        val fileBackedArgs = buildCrestLaunchArgs(
            executablePath = "/native/libcrest_chroot.so",
            rootPath = "/data/rootfs",
            mode = LinuxExecutorMode.CREST_FILE_BACKED,
            cwd = "/root",
            environment = mapOf("HOME" to "/root"),
            binds = listOf("/host:/guest"),
            argv = listOf("/bin/sh", "-l"),
            useRewrite = true
        )
        assertTrue(fileBackedArgs.contains("--file-backed"))
        assertFalse(fileBackedArgs.contains("-R"))
        assertFalse(fileBackedArgs.contains("--rewrite"))
    }
}
