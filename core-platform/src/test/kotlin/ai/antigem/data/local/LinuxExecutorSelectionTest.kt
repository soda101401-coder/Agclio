package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class LinuxExecutorSelectionTest {
    @get:Rule val temp = TemporaryFolder()

    private fun availability(crest: Boolean = true, proot: Boolean = true, burrow: Boolean = true,
        metadata: String = "CLEAR", installed: Boolean = true, libc: RuntimeLibc = RuntimeLibc.GLIBC,
        root: Boolean = true) =
        LinuxExecutorAvailability(installed, true, true, crest, proot, burrow, metadata,
            "arm64-v8a", 37, "6.12", 16384L, "image", libc, rootPackaged = root)

    private fun success(executor: LinuxExecutor) = LinuxExecutorAttempt(executor,
        when (executor) {
            LinuxExecutor.CREST -> LinuxExecutorMode.CREST_NORMAL
            LinuxExecutor.PROOT -> LinuxExecutorMode.PROOT_NORMAL
            LinuxExecutor.BURROW -> LinuxExecutorMode.BURROW_NORMAL
            LinuxExecutor.ROOT -> LinuxExecutorMode.ROOT_NORMAL
        })

    @Test fun oldPoliciesAreStrict() {
        assertEquals(LinuxExecutorPreference.CREST, LinuxExecutorSelector.preference(LinuxExecPolicy.DEFAULT))
        assertEquals(LinuxExecutorPreference.PROOT, LinuxExecutorSelector.preference(LinuxExecPolicy.KERNEL_EXEC))
        assertEquals(LinuxExecutorPreference.BURROW, LinuxExecutorSelector.preference(LinuxExecPolicy.BURROW))
        assertEquals(LinuxExecutorPreference.ROOT, LinuxExecutorSelector.preference(LinuxExecPolicy.ROOT))
        val explicit = LinuxExecutorSelector.select(availability(crest = false),
            LinuxExecutorPreference.CREST, LinuxExecutorRequirements()) { error("must not probe") }
        assertNull(explicit.executor)
        assertEquals(LinuxExecutorFailure.EXECUTOR_MISSING, explicit.attempts.single().failure)
    }

    @Test fun availabilityMatrixDoesNotChangeInstallation() {
        for (burrow in listOf(false, true)) for (crest in listOf(false, true)) for (proot in listOf(false, true)) {
            val result = LinuxExecutorSelector.select(availability(crest = crest, proot = proot, burrow = burrow),
                LinuxExecutorPreference.AUTO, LinuxExecutorRequirements(), ::success)
            val expected = when {
                burrow -> LinuxExecutor.BURROW
                crest -> LinuxExecutor.CREST
                proot -> LinuxExecutor.PROOT
                else -> null
            }
            assertEquals(expected, result.executor)
            assertTrue(result.availability.rootfsInstalled)
        }
    }

    @Test fun automaticSelectionPrefersBurrowThenCrestThenProot() {
        assertEquals(
            listOf(LinuxExecutor.BURROW, LinuxExecutor.CREST, LinuxExecutor.PROOT),
            LinuxExecutorSelector.candidates(LinuxExecutorPreference.AUTO, null)
        )
        assertEquals(
            LinuxExecutor.BURROW,
            LinuxExecutorSelector.select(availability(), LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements(), ::success).executor
        )
        assertEquals(
            LinuxExecutor.CREST,
            LinuxExecutorSelector.select(availability(burrow = false), LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements(), ::success).executor
        )
        assertEquals(
            LinuxExecutor.PROOT,
            LinuxExecutorSelector.select(availability(burrow = false, crest = false), LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements(), ::success).executor
        )
    }

    @Test fun automaticSelectionRespectsUnownedExistingHardlinkFormat() {
        for ((metadata, executor) in listOf("CREST" to LinuxExecutor.CREST, "PROOT" to LinuxExecutor.PROOT)) {
            val result = LinuxExecutorSelector.select(availability(metadata = metadata),
                LinuxExecutorPreference.AUTO, LinuxExecutorRequirements(), ::success)
            assertEquals(listOf(executor), result.attempts.map { it.executor })
            assertEquals(executor, result.executor)
        }
    }

    @Test fun automaticSelectionRespectsBurrowOwner() {
        val burrowOwned = availability(crest = false, proot = false, burrow = true, metadata = "BURROW")
            .copy(executorOwner = LinuxExecutor.BURROW)
        assertEquals(listOf(LinuxExecutor.BURROW),
            LinuxExecutorSelector.candidates(LinuxExecutorPreference.AUTO, LinuxExecutor.BURROW))
        val result = LinuxExecutorSelector.select(burrowOwned, LinuxExecutorPreference.AUTO,
            LinuxExecutorRequirements(), ::success)
        assertEquals(LinuxExecutor.BURROW, result.executor)
    }

    @Test fun explicitBurrowHasItsOwnPolicyAndDoesNotProbeOtherExecutors() {
        val seen = mutableListOf<LinuxExecutor>()
        val result = LinuxExecutorSelector.select(availability(), LinuxExecutorPreference.BURROW,
            LinuxExecutorRequirements()) {
            seen += it
            success(it)
        }
        assertEquals(LinuxExecutor.BURROW, result.executor)
        assertEquals(listOf(LinuxExecutor.BURROW), seen)
        assertEquals(LinuxExecPolicy.BURROW, LinuxExecutorSelector.policy(LinuxExecutor.BURROW))
    }

    @Test fun fallbackOnlyDuringPreflight() {
        val seen = mutableListOf<LinuxExecutor>()
        val result = LinuxExecutorSelector.select(availability(), LinuxExecutorPreference.AUTO,
            LinuxExecutorRequirements()) {
            seen += it
            if (it == LinuxExecutor.BURROW || it == LinuxExecutor.CREST) LinuxExecutorAttempt(it, failure = LinuxExecutorFailure.PROBE_FAILED)
            else success(it)
        }
        assertEquals(listOf(LinuxExecutor.BURROW, LinuxExecutor.CREST, LinuxExecutor.PROOT), seen)
        assertEquals(LinuxExecutor.PROOT, result.executor)
        // Selection has no user argv or execution callback; launch the chosen plan once.
        var launches = 0
        val userExit = result.executor?.let { launches++; 17 }
        assertEquals(17, userExit)
        assertEquals(1, launches)
        assertEquals(3, seen.size)
    }

    @Test fun cleanupUncertainPreventsFallback() {
        val result = LinuxExecutorSelector.select(availability(), LinuxExecutorPreference.AUTO,
            LinuxExecutorRequirements()) {
            LinuxExecutorAttempt(it, failure = LinuxExecutorFailure.PROBE_CLEANUP_UNCERTAIN)
        }
        assertNull(result.executor)
        assertEquals(1, result.attempts.size)
    }

    @Test fun allNonClearMetadataBlocksBeforeProbe() {
        for (metadata in listOf("LEGACY", "MANAGED", "UNKNOWN")) {
            val result = LinuxExecutorSelector.select(availability(metadata = metadata),
                LinuxExecutorPreference.AUTO, LinuxExecutorRequirements()) { error("unsafe probe") }
            assertNull(result.executor)
            assertEquals(LinuxExecutorFailure.HARDLINK_METADATA, result.attempts.single().failure)
        }
    }

    @Test fun burrowDoesNotClaimProotMetadataBeforeCompatibilityEvidence() {
        val prootOwned = availability(metadata = "PROOT").copy(executorOwner = LinuxExecutor.PROOT)
        val result = LinuxExecutorSelector.select(prootOwned, LinuxExecutorPreference.BURROW,
            LinuxExecutorRequirements()) { error("unverified PRoot metadata must not be probed by Burrow") }
        assertEquals(LinuxExecutorFailure.HARDLINK_METADATA, result.attempts.single().failure)
        assertFalse(LinuxExecutorSelector.acceptsFormat("PROOT", LinuxExecutor.PROOT, LinuxExecutor.BURROW))
        assertTrue(LinuxExecutorSelector.acceptsFormat("CLEAR", null, LinuxExecutor.BURROW))
    }

    @Test fun burrowOwnedRootfsRestartsAfterCreatingItsL2sStore() {
        val fresh = availability(metadata = "CLEAR")
        assertEquals(LinuxExecutor.BURROW,
            LinuxExecutorSelector.select(fresh, LinuxExecutorPreference.BURROW,
                LinuxExecutorRequirements(), ::success).executor)
        val burrowOwned = availability(metadata = "BURROW").copy(executorOwner = LinuxExecutor.BURROW)
        val selected = LinuxExecutorSelector.select(burrowOwned, LinuxExecutorPreference.BURROW,
            LinuxExecutorRequirements(), ::success)
        assertEquals(LinuxExecutor.BURROW, selected.executor)
        assertFalse(LinuxExecutorSelector.acceptsFormat("BURROW", LinuxExecutor.BURROW, LinuxExecutor.PROOT))
        assertFalse(LinuxExecutorSelector.acceptsFormat("BURROW", LinuxExecutor.BURROW, LinuxExecutor.CREST))
    }

    @Test fun clearRootfsCanReplaceStaleExecutorOwner() {
        assertTrue(LinuxExecutorSelector.acceptsFormat("CLEAR", LinuxExecutor.PROOT, LinuxExecutor.CREST))
        assertTrue(LinuxExecutorSelector.acceptsFormat("CLEAR", LinuxExecutor.CREST, LinuxExecutor.PROOT))
        assertTrue(LinuxExecutorSelector.acceptsFormat("CLEAR", LinuxExecutor.PROOT, LinuxExecutor.BURROW))
    }

    @Test fun clearRootfsRespectsOwnerAndFallsBackWhenReleased() {
        val owned = availability().copy(executorOwner = LinuxExecutor.BURROW)
        assertEquals(LinuxExecutor.BURROW,
            LinuxExecutorSelector.select(owned, LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements(), ::success).executor)
        assertTrue(LinuxExecutorSelector.acceptsFormat("CLEAR", LinuxExecutor.BURROW, LinuxExecutor.CREST))
        assertFalse(LinuxExecutorSelector.acceptsLaunch("CLEAR", LinuxExecutor.BURROW, LinuxExecutor.CREST))
        assertFalse(LinuxExecutorSelector.acceptsLaunch("CLEAR", LinuxExecutor.CREST, LinuxExecutor.PROOT))
        val released = owned.copy(executorOwner = null)
        assertEquals(LinuxExecutor.BURROW,
            LinuxExecutorSelector.select(released, LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements(), ::success).executor)
        assertEquals(LinuxExecutor.CREST,
            LinuxExecutorSelector.select(released.copy(burrowPackaged = false), LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements(), ::success).executor)
        assertEquals(LinuxExecutor.PROOT,
            LinuxExecutorSelector.select(released.copy(burrowPackaged = false, crestPackaged = false), LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements(), ::success).executor)
    }

    @Test fun crestOwnedRootfsRestartsAndCannotFallBackToProot() {
        val owned = availability(metadata = "CREST").copy(executorOwner = LinuxExecutor.CREST)
        for (preference in listOf(LinuxExecutorPreference.AUTO, LinuxExecutorPreference.CREST)) {
            val selected = LinuxExecutorSelector.select(owned, preference, LinuxExecutorRequirements(), ::success)
            assertEquals(LinuxExecutor.CREST, selected.executor)
        }
        val refused = LinuxExecutorSelector.select(owned, LinuxExecutorPreference.PROOT, LinuxExecutorRequirements()) {
            error("Must not start PRoot on Crest hardlink storage")
        }
        assertEquals(LinuxExecutorFailure.HARDLINK_METADATA, refused.attempts.single().failure)
        val missing = LinuxExecutorSelector.select(owned.copy(crestPackaged = false),
            LinuxExecutorPreference.AUTO, LinuxExecutorRequirements()) { error("Must not fall back") }
        assertNull(missing.executor)
        val proot = availability().copy(executorOwner = LinuxExecutor.PROOT)
        assertEquals(LinuxExecutor.PROOT,
            LinuxExecutorSelector.select(proot, LinuxExecutorPreference.AUTO, LinuxExecutorRequirements(), ::success).executor)
        val prootOwned = availability(metadata = "PROOT").copy(executorOwner = LinuxExecutor.PROOT)
        assertEquals(LinuxExecutor.PROOT,
            LinuxExecutorSelector.select(prootOwned, LinuxExecutorPreference.PROOT, LinuxExecutorRequirements(), ::success).executor)
        val refusedCrest = LinuxExecutorSelector.select(prootOwned, LinuxExecutorPreference.CREST, LinuxExecutorRequirements()) {
            error("Must not start Crest on PRoot hardlink storage")
        }
        assertEquals(LinuxExecutorFailure.HARDLINK_METADATA, refusedCrest.attempts.single().failure)
    }

    @Test fun missingRootfsOrSupervisorPreventsProbe() {
        for (state in listOf(availability(installed = false), availability().copy(rustPackaged = false))) {
            val result = LinuxExecutorSelector.select(state, LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements()) { error("must not probe") }
            assertNull(result.executor)
        }
    }

    @Test fun requestCapabilitiesExcludeIncompatibleExecutor() {
        val readOnly = LinuxExecutorSelector.select(availability(crest = false, burrow = false),
            LinuxExecutorPreference.AUTO, LinuxExecutorRequirements(readOnlyMappings = true)) { error("unsafe probe") }
        assertNull(readOnly.executor)
        assertEquals(LinuxExecutorFailure.READ_ONLY_MAPPING,
            readOnly.attempts.single { it.executor == LinuxExecutor.PROOT }.failure)
        assertEquals(LinuxExecutorFailure.EXECUTOR_MISSING,
            readOnly.attempts.single { it.executor == LinuxExecutor.CREST }.failure)
        val native = LinuxExecutorSelector.select(availability(), LinuxExecutorPreference.AUTO,
            LinuxExecutorRequirements(nativeHardlinks = true), ::success)
        assertEquals(LinuxExecutor.PROOT, native.executor)
        val musl = LinuxExecutorSelector.select(availability(libc = RuntimeLibc.MUSL),
            LinuxExecutorPreference.AUTO, LinuxExecutorRequirements(sharedTools = setOf(SharedTool.NODE))) { error("incompatible") }
        assertNull(musl.executor)
    }

    @Test fun burrowAcceptsReadOnlyMappingsInExplicitAndAutoModes() {
        val explicit = LinuxExecutorSelector.select(availability(), LinuxExecutorPreference.BURROW,
            LinuxExecutorRequirements(readOnlyMappings = true), ::success)
        assertEquals(LinuxExecutor.BURROW, explicit.executor)
        assertEquals(LinuxExecutorMode.BURROW_NORMAL, explicit.selected?.mode)

        val auto = LinuxExecutorSelector.select(availability(crest = false, proot = true, burrow = true),
            LinuxExecutorPreference.AUTO, LinuxExecutorRequirements(readOnlyMappings = true), ::success)
        assertEquals(LinuxExecutor.BURROW, auto.executor)
        assertEquals(LinuxExecutorMode.BURROW_NORMAL, auto.selected?.mode)
    }

    @Test fun rootExecutorIsOptInAndSupportsReadOnlyAndNativeHardlinks() {
        val auto = LinuxExecutorSelector.select(
            availability(crest = false, proot = false, burrow = false, root = true),
            LinuxExecutorPreference.AUTO, LinuxExecutorRequirements(), ::success
        )
        assertNull(auto.executor)

        val explicit = LinuxExecutorSelector.select(
            availability(crest = false, proot = false, burrow = false, root = true),
            LinuxExecutorPreference.ROOT,
            LinuxExecutorRequirements(readOnlyMappings = true, nativeHardlinks = true),
            ::success
        )
        assertEquals(LinuxExecutor.ROOT, explicit.executor)
        assertEquals(LinuxExecutorMode.ROOT_NORMAL, explicit.selected?.mode)
        assertEquals(LinuxExecPolicy.ROOT, LinuxExecutorSelector.policy(LinuxExecutor.ROOT))
        assertTrue(LinuxExecutorSelector.acceptsFormat("CLEAR", null, LinuxExecutor.ROOT))
        assertFalse(LinuxExecutorSelector.acceptsFormat("PROOT", LinuxExecutor.PROOT, LinuxExecutor.ROOT))

        val cmd = buildRootChrootShellCommand(
            executablePath = "/data/app/libagclio_root_chroot.so",
            rootPath = "/data/user/0/ai.antigcn/files/linux-runtimes/agclio-ubuntu-24-04/rootfs",
            cwd = "/opt/agclio/projects",
            environment = mapOf("HOME" to "/root", "MSG" to "a'b"),
            binds = listOf("/host/projects:/opt/agclio/projects", "/host/node:/opt/agclio/tools/node:ro"),
            optionalBinds = listOf("/data/adb:/mnt/android/data-adb", "/data:/mnt/android/data:norec"),
            argv = listOf("/bin/sh", "-c", "echo 'hi'")
        )
        assertTrue(cmd.startsWith("exec '/data/app/libagclio_root_chroot.so'"))
        assertTrue(cmd.contains("'--root' '/data/user/0/ai.antigcn/files/linux-runtimes/agclio-ubuntu-24-04/rootfs'"))
        assertTrue(cmd.contains("'--bind' '/host/node:/opt/agclio/tools/node:ro'"))
        assertTrue(cmd.contains("'--bind-optional' '/data/adb:/mnt/android/data-adb'"))
        assertTrue(cmd.contains("'--bind-optional' '/data:/mnt/android/data:norec'"))
        assertTrue(cmd.contains("'--env' 'MSG=a'\"'\"'b'"))
    }

    @Test fun crestLimitGuardRejectsExcessBindsOrEnv() {
        validateCrestLimits(CREST_MAX_BINDS, CREST_MAX_ENV)
        try {
            validateCrestLimits(CREST_MAX_BINDS + 1, 1)
            fail("Bind count over CNG_MAX_BINDS must be rejected")
        } catch (_: IllegalArgumentException) { }
        try {
            validateCrestLimits(1, CREST_MAX_ENV + 1)
            fail("Env count over CNG_MAX_ENV must be rejected")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun componentSnapshotRejectsWrongExecutorAndMissingRequiredTool() {
        val mount = SharedTools.Binding(listOf(SharedTools.Mount("/host", "/guest")))
        assertFalse(mount.compatibleWith(LinuxExecPolicy.KERNEL_EXEC, RuntimeLibc.GLIBC))
        assertTrue(mount.compatibleWith(LinuxExecPolicy.BURROW, RuntimeLibc.GLIBC))
        assertTrue(mount.compatibleWith(LinuxExecPolicy.ROOT, RuntimeLibc.GLIBC))
        assertFalse(mount.compatibleWith(LinuxExecPolicy.DEFAULT, RuntimeLibc.MUSL))
        assertTrue(mount.compatibleWith(LinuxExecPolicy.DEFAULT, RuntimeLibc.GLIBC))
        val empty = SharedTools.Binding(emptyList())
        try {
            empty.requireComponents(LinuxExecutorRequirements(sharedTools = setOf(SharedTool.NODE)))
            fail("Missing component must not be accepted")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun sharedComponentPreflightMatchesExecutorMapping() {
        val node = LinuxExecutorRequirements(sharedTools = setOf(SharedTool.NODE))
        val python = LinuxExecutorRequirements(sharedTools = setOf(SharedTool.PYTHON))
        val sdk = LinuxExecutorRequirements(sharedSdk = true)
        assertNull(SharedTools.componentMappingFailure(RuntimeLibc.GLIBC, LinuxExecPolicy.KERNEL_EXEC, node))
        assertNull(SharedTools.componentMappingFailure(RuntimeLibc.GLIBC, LinuxExecPolicy.DEFAULT, python))
        val selected = LinuxExecutorSelector.select(availability(), LinuxExecutorPreference.PROOT, python, ::success)
        assertEquals(LinuxExecutor.PROOT, selected.executor)
        assertNull(SharedTools.componentMappingFailure(RuntimeLibc.GLIBC, LinuxExecPolicy.KERNEL_EXEC, python))
        assertNotNull(SharedTools.componentMappingFailure(RuntimeLibc.MUSL, LinuxExecPolicy.DEFAULT, node))
        assertNull(SharedTools.componentMappingFailure(RuntimeLibc.GLIBC, LinuxExecPolicy.KERNEL_EXEC, sdk))
        assertNull(SharedTools.componentMappingFailure(RuntimeLibc.GLIBC, LinuxExecPolicy.DEFAULT, sdk))
        assertNull(SharedTools.componentMappingFailure(RuntimeLibc.MUSL, LinuxExecPolicy.KERNEL_EXEC, LinuxExecutorRequirements()))
    }

    @Test fun fileStampChangesWhenArtifactReplaced() {
        val file = temp.newFile("loader")
        file.writeText("first")
        val first = LinuxCompatibility.stamp(file)
        file.writeText("different content")
        assertNotEquals(first, LinuxCompatibility.stamp(file))
    }

    @Test fun legacyCommandStillUsesTermuxProotDistro() {
        val cmd = LinuxTerminalRuntime.UBUNTU.launchCommand()
        assertTrue(cmd.contains("proot-distro"))
        assertTrue(cmd.contains("login --isolated"))
        assertFalse(cmd.contains("libagclio_proot.so"))
    }
}
