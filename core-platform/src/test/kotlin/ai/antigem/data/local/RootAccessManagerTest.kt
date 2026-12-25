package ai.antigem.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootAccessManagerTest {

    @Test
    fun parseProbeOutput_grantedFull_whenUidZeroAndChrootProbePasses() {
        val output = """
            AGCLIO_ROOT_PROBE_START
            UID=0
            ID=uid=0(root) gid=0(root) groups=0(root)
            SELINUX_CTX=u:r:ksu:s0
            SELINUX_MODE=Enforcing
            MANAGER=KernelSU 1.0.5
            GLOBAL_NS=1
            DATA_MOUNT=rw,seclabel,nosuid,nodev,noatime
            PHANTOM=max_phantom_processes=32
            CHROOT_RC=0
            CHROOT_OUT=agclio-root-chroot 1.1 (uid=0, mount-ns=ok, global-ns=ok)
            AGCLIO_ROOT_PROBE_END
        """.trimIndent()

        val report = RootAccessManager.parseProbeOutput(
            suBinary = "su",
            exitCode = 0,
            timedOut = false,
            output = output,
            chrootBinaryPath = "/data/app/lib/arm64/libagclio_root_chroot.so",
        )

        assertEquals(RootAccessState.GRANTED_FULL, report.state)
        assertTrue(report.isGrantedFull)
        assertEquals(0, report.uid)
        assertEquals("KernelSU 1.0.5", report.managerHint)
        assertEquals("u:r:ksu:s0", report.selinuxContext)
        assertEquals(true, report.globalMountNs)
        assertTrue(report.chrootProbePassed)
        val copyable = report.toCopyableReport()
        assertTrue(copyable.contains("state=GRANTED_FULL"))
        assertTrue(copyable.contains("manager=KernelSU 1.0.5"))
        assertTrue(copyable.contains("chroot_probe=ok"))
    }

    @Test
    fun parseProbeOutput_grantedRestricted_whenKernelSuProfileUsesNonZeroUid() {
        val output = """
            AGCLIO_ROOT_PROBE_START
            UID=2000
            ID=uid=2000(shell) gid=2000(shell)
            SELINUX_CTX=u:r:shell:s0
            SELINUX_MODE=Enforcing
            MANAGER=KernelSU 1.0.5
            GLOBAL_NS=0
            CHROOT_RC=126
            CHROOT_OUT=agclio-root-chroot: root privileges required (euid=2000)
            AGCLIO_ROOT_PROBE_END
        """.trimIndent()

        val report = RootAccessManager.parseProbeOutput(
            suBinary = "su",
            exitCode = 0,
            timedOut = false,
            output = output,
            chrootBinaryPath = "/data/app/lib/arm64/libagclio_root_chroot.so",
        )

        assertEquals(RootAccessState.GRANTED_RESTRICTED, report.state)
        assertFalse(report.isGrantedFull)
        assertEquals(2000, report.uid)
        assertTrue(report.errorDetail.orEmpty().contains("2000"))
    }

    @Test
    fun parseProbeOutput_grantedRestricted_collectsAvcDenialsWhenChrootProbeFails() {
        val output = """
            AGCLIO_ROOT_PROBE_START
            UID=0
            SELINUX_CTX=u:r:magisk:s0
            SELINUX_MODE=Enforcing
            MANAGER=Magisk 31100
            GLOBAL_NS=1
            CHROOT_RC=126
            CHROOT_OUT=agclio-root-chroot: unshare(CLONE_NEWNS) failed: Permission denied
            AVC=type=1400 audit(0.0:12): avc: denied { sys_admin } for scontext=u:r:magisk:s0
            AGCLIO_ROOT_PROBE_END
        """.trimIndent()

        val report = RootAccessManager.parseProbeOutput(
            suBinary = "/system/bin/su",
            exitCode = 0,
            timedOut = false,
            output = output,
            chrootBinaryPath = "/data/app/lib/arm64/libagclio_root_chroot.so",
        )

        assertEquals(RootAccessState.GRANTED_RESTRICTED, report.state)
        assertFalse(report.chrootProbePassed)
        assertEquals(1, report.recentAvcDenials.size)
        assertTrue(report.toCopyableReport().contains("avc_denials:"))
    }

    @Test
    fun parseProbeOutput_notGrantedOrHidden_whenMarkerMissingOrTimedOut() {
        val denied = RootAccessManager.parseProbeOutput(
            suBinary = "su",
            exitCode = 13,
            timedOut = false,
            output = "Permission denied",
            chrootBinaryPath = "/data/app/lib/arm64/libagclio_root_chroot.so",
        )
        assertEquals(RootAccessState.NOT_GRANTED_OR_HIDDEN, denied.state)

        val timedOut = RootAccessManager.parseProbeOutput(
            suBinary = "su",
            exitCode = -1,
            timedOut = true,
            output = "",
            chrootBinaryPath = "/data/app/lib/arm64/libagclio_root_chroot.so",
        )
        assertEquals(RootAccessState.NOT_GRANTED_OR_HIDDEN, timedOut.state)
        assertTrue(timedOut.timedOut)
    }

    @Test
    fun suCandidates_alwaysIncludeBareSuFallback() {
        val candidates = RootAccessManager.suCandidates()
        assertTrue(candidates.contains("su"))
    }
}
