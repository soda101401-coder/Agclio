package com.agclio.data.local

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class LinuxExecutorSelectionTest {
    @get:Rule val temp = TemporaryFolder()

    private fun availability(crest: Boolean = true, burrow: Boolean = true,
        metadata: String = "CLEAR", installed: Boolean = true, libc: RuntimeLibc = RuntimeLibc.GLIBC,
        root: Boolean = true, agclioRt: Boolean = false) =
        LinuxExecutorAvailability(installed, true, true, crest, burrow, metadata,
            "arm64-v8a", 37, "6.12", 16384L, "image", libc, rootPackaged = root, agclioRtPackaged = agclioRt)

    private fun success(executor: LinuxExecutor) = LinuxExecutorAttempt(executor,
        when (executor) {
            LinuxExecutor.AGCLIO_RT -> LinuxExecutorMode.AGCLIO_RT_NORMAL
            LinuxExecutor.CREST -> LinuxExecutorMode.CREST_NORMAL
            LinuxExecutor.BURROW -> LinuxExecutorMode.BURROW_NORMAL
            LinuxExecutor.ROOT -> LinuxExecutorMode.ROOT_NORMAL
        })

    @Test fun onlyRtAndExplicitRootAreSelectable() {
        val choices = LinuxExecutorSelector.settingsOptions(availability(agclioRt = true), true)
        assertEquals(setOf(LinuxExecutorPreference.AUTO, LinuxExecutorPreference.AGCLIO_RT,
            LinuxExecutorPreference.ROOT), choices.keys)
        assertEquals(LinuxExecutorSettingsOption(true, true, false), choices[LinuxExecutorPreference.AGCLIO_RT])
        for (old in listOf("CREST", "BURROW", "PROOT")) {
            assertEquals(LinuxExecutorPreference.AUTO, LinuxExecutorSelector.savedPreference(old))
        }
        assertEquals(LinuxExecutorPreference.ROOT, LinuxExecutorSelector.savedPreference("ROOT"))
    }

    @Test fun autoNeverLaunchesRetiredOrRootExecutors() {
        val available = availability(agclioRt = true)
        val calls = mutableListOf<LinuxExecutor>()
        val result = LinuxExecutorSelector.select(available, LinuxExecutorPreference.AUTO,
            LinuxExecutorRequirements()) {
            calls += it
            LinuxExecutorAttempt(it, failure = LinuxExecutorFailure.PROBE_FAILED)
        }
        assertNull(result.executor)
        assertEquals(listOf(LinuxExecutor.AGCLIO_RT), calls)
        val missing = LinuxExecutorSelector.select(available.copy(agclioRtPackaged = false),
            LinuxExecutorPreference.AUTO, LinuxExecutorRequirements()) { error("must not fall back") }
        assertEquals(LinuxExecutorFailure.EXECUTOR_MISSING, missing.attempts.single().failure)
        for (old in listOf(LinuxExecutorPreference.CREST, LinuxExecutorPreference.BURROW)) {
            assertNull(LinuxExecutorSelector.select(available, old, LinuxExecutorRequirements()) {
                error("must not probe retired executor")
            }.executor)
        }
    }

    @Test fun preservesRetiredOwnerAndOffersExistingExplicitMigration() {
        for (old in listOf("CREST", "BURROW")) {
            val owned = availability(agclioRt = true, metadata = old).copy(executorOwner = old)
            val choices = LinuxExecutorSelector.settingsOptions(owned, true)
            assertEquals(LinuxExecutorSettingsOption(true, false, true), choices[LinuxExecutorPreference.AGCLIO_RT])
            assertNull(LinuxExecutorSelector.select(owned, LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements()) { error("must not silently claim old filesystem") }.executor)
            val clean = owned.copy(hardlinkMetadata = "CLEAR")
            assertTrue(LinuxExecutorSelector.settingsOptions(clean, true)[LinuxExecutorPreference.AGCLIO_RT]!!.available)
            assertFalse(LinuxExecutorSelector.acceptsLaunch("CLEAR", old, LinuxExecutor.AGCLIO_RT))
        }
        val oldProot = availability(agclioRt = true, metadata = "PROOT").copy(executorOwner = "PROOT")
        assertNull(LinuxExecutorSelector.select(oldProot, LinuxExecutorPreference.AUTO,
            LinuxExecutorRequirements()) { error("must not claim legacy PRoot") }.executor)
        assertFalse(LinuxExecutorSelector.settingsOptions(oldProot, true)[LinuxExecutorPreference.AUTO]!!.available)
    }

    @Test fun rtReadOnlyAndRuntimeRequirementsStillApply() {
        val ready = availability(agclioRt = true)
        assertEquals(LinuxExecutor.AGCLIO_RT, LinuxExecutorSelector.select(ready,
            LinuxExecutorPreference.AUTO, LinuxExecutorRequirements(readOnlyMappings = true), ::success).executor)
        val requirements = listOf(
            LinuxExecutorRequirements(nativeHardlinks = true) to LinuxExecutorFailure.NATIVE_HARDLINKS,
            LinuxExecutorRequirements(sharedTools = setOf(SharedTool.NODE)) to LinuxExecutorFailure.COMPONENT_MAPPING
        )
        for ((need, expectedFailure) in requirements) {
            val result = LinuxExecutorSelector.select(ready.copy(libc = RuntimeLibc.MUSL),
                LinuxExecutorPreference.AUTO, need) { error("must not probe incompatible runtime") }
            assertEquals(expectedFailure, result.attempts.single().failure)
        }
    }

    @Test fun missingRootfsSupervisorOrUncertainCleanupPreventsLaunch() {
        for (state in listOf(availability(installed = false), availability().copy(rustPackaged = false))) {
            assertNull(LinuxExecutorSelector.select(state, LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements()) { error("must not probe") }.executor)
        }
        val result = LinuxExecutorSelector.select(availability(agclioRt = true), LinuxExecutorPreference.AUTO,
            LinuxExecutorRequirements()) {
            LinuxExecutorAttempt(it, failure = LinuxExecutorFailure.PROBE_CLEANUP_UNCERTAIN)
        }
        assertEquals(LinuxExecutorFailure.PROBE_CLEANUP_UNCERTAIN, result.attempts.single().failure)
    }

    @Test fun rootExecutorIsOptInAndSupportsReadOnlyAndNativeHardlinks() {
        val auto = LinuxExecutorSelector.select(
            availability(crest = false, burrow = false, root = true),
            LinuxExecutorPreference.AUTO, LinuxExecutorRequirements(), ::success
        )
        assertNull(auto.executor)

        val explicit = LinuxExecutorSelector.select(
            availability(crest = false, burrow = false, root = true),
            LinuxExecutorPreference.ROOT,
            LinuxExecutorRequirements(readOnlyMappings = true, nativeHardlinks = true),
            ::success
        )
        assertEquals(LinuxExecutor.ROOT, explicit.executor)
        assertEquals(LinuxExecutorMode.ROOT_NORMAL, explicit.selected?.mode)
        assertEquals(LinuxExecPolicy.ROOT, LinuxExecutorSelector.policy(LinuxExecutor.ROOT))
        assertTrue(LinuxExecutorSelector.acceptsFormat("CLEAR", null, LinuxExecutor.ROOT))
        assertFalse(LinuxExecutorSelector.acceptsLaunch("PROOT", "PROOT", LinuxExecutor.ROOT))

        val cmd = buildRootChrootShellCommand(
            executablePath = "/data/app/libagclio_root_chroot.so",
            rootPath = "/data/user/0/ai.antigcn/files/linux-runtimes/agclio-ubuntu-26-04/rootfs",
            cwd = "/opt/agclio/projects",
            environment = mapOf("HOME" to "/root", "MSG" to "a'b"),
            binds = listOf("/host/projects:/opt/agclio/projects", "/host/node:/opt/agclio/tools/node:ro"),
            optionalBinds = listOf("/data/adb:/mnt/android/data-adb", "/data:/mnt/android/data:norec"),
            argv = listOf("/bin/sh", "-c", "echo 'hi'")
        )
        assertTrue(cmd.startsWith("exec '/data/app/libagclio_root_chroot.so'"))
        assertTrue(cmd.contains("'--root' '/data/user/0/ai.antigcn/files/linux-runtimes/agclio-ubuntu-26-04/rootfs'"))
        assertTrue(cmd.contains("'--bind' '/host/node:/opt/agclio/tools/node:ro'"))
        assertTrue(cmd.contains("'--bind-optional' '/data/adb:/mnt/android/data-adb'"))
        assertTrue(cmd.contains("'--bind-optional' '/data:/mnt/android/data:norec'"))
        assertTrue(cmd.contains("'--env' 'MSG=a'\"'\"'b'"))

        val (absProg, absArgs) = suLaunchCommand("/system/bin/su", cmd)
        assertEquals("/system/bin/su", absProg)
        assertEquals(listOf("/system/bin/su", "-c", cmd), absArgs.toList())

        val (relProg, relArgs) = suLaunchCommand("su", cmd)
        assertEquals("/system/bin/env", relProg)
        assertEquals(listOf("/system/bin/env", "su", "-c", cmd), relArgs.toList())
    }

    @Test fun componentSnapshotRejectsWrongExecutorAndMissingRequiredTool() {
        val mount = SharedTools.Binding(listOf(SharedTools.Mount("/host", "/guest")))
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
        assertNull(SharedTools.componentMappingFailure(RuntimeLibc.GLIBC, LinuxExecPolicy.DEFAULT, python))
        val selected = LinuxExecutorSelector.select(availability(agclioRt = true), LinuxExecutorPreference.AGCLIO_RT, python, ::success)
        assertEquals(LinuxExecutor.AGCLIO_RT, selected.executor)
        assertNotNull(SharedTools.componentMappingFailure(RuntimeLibc.MUSL, LinuxExecPolicy.DEFAULT, node))
        assertNull(SharedTools.componentMappingFailure(RuntimeLibc.GLIBC, LinuxExecPolicy.DEFAULT, sdk))
    }

    @Test fun fileStampChangesWhenArtifactReplaced() {
        val file = temp.newFile("loader")
        file.writeText("first")
        val first = LinuxCompatibility.stamp(file)
        file.writeText("different content")
        assertNotEquals(first, LinuxCompatibility.stamp(file))
    }


    @Test fun rootOwnerDoesNotImplicitlyGrantRootInAuto() {
        val state = availability(agclioRt = true).copy(executorOwner = "ROOT")
        assertNull(LinuxExecutorSelector.select(state, LinuxExecutorPreference.AUTO,
            LinuxExecutorRequirements()) { error("must not silently select Root") }.executor)
        assertEquals(LinuxExecutor.ROOT, LinuxExecutorSelector.select(state,
            LinuxExecutorPreference.ROOT, LinuxExecutorRequirements(), ::success).executor)
    }
}
