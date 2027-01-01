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

    @Test fun settingsProjectionDistinguishesPackagedSelectionAndMigration() {
        val crest = availability(agclioRt = true, metadata = "CREST")
            .copy(executorOwner = LinuxExecutor.CREST.name)
        val choices = LinuxExecutorSelector.settingsOptions(crest, installed = true)
        assertEquals(LinuxExecutorSettingsOption(true, true, false), choices[LinuxExecutorPreference.AUTO])
        assertEquals(LinuxExecutorSettingsOption(true, true, false), choices[LinuxExecutorPreference.CREST])
        assertEquals(LinuxExecutorSettingsOption(true, false, true), choices[LinuxExecutorPreference.AGCLIO_RT])

        val rt = LinuxExecutorSelector.settingsOptions(
            crest.copy(hardlinkMetadata = "AGCLIO_RT", executorOwner = LinuxExecutor.AGCLIO_RT.name),
            installed = true
        )
        assertEquals(LinuxExecutorSettingsOption(true, true, false), rt[LinuxExecutorPreference.AGCLIO_RT])
        // The current migration backend cannot convert RT metadata to Crest.
        assertEquals(LinuxExecutorSettingsOption(true, false, false), rt[LinuxExecutorPreference.CREST])

        val retired = LinuxExecutorSelector.settingsOptions(
            crest.copy(hardlinkMetadata = "CLEAR", executorOwner = "PROOT"), installed = true
        )
        assertEquals(LinuxExecutorSettingsOption(true, false, false), retired[LinuxExecutorPreference.AUTO])
        val unavailable = LinuxExecutorSelector.settingsOptions(
            crest.copy(agclioRtPackaged = false), installed = false
        )
        assertEquals(LinuxExecutorSettingsOption(false, false, false), unavailable[LinuxExecutorPreference.AGCLIO_RT])
        assertEquals(LinuxExecutorSettingsOption(true, true, false), unavailable[LinuxExecutorPreference.CREST])
    }

    @Test fun oldPoliciesAreStrict() {
        assertEquals(LinuxExecutorPreference.CREST, LinuxExecutorSelector.preference(LinuxExecPolicy.DEFAULT))
        assertEquals(LinuxExecutorPreference.AGCLIO_RT, LinuxExecutorSelector.preference(LinuxExecPolicy.AGCLIO_RT))
        assertEquals(LinuxExecutorPreference.BURROW, LinuxExecutorSelector.preference(LinuxExecPolicy.BURROW))
        assertEquals(LinuxExecutorPreference.ROOT, LinuxExecutorSelector.preference(LinuxExecPolicy.ROOT))
        val explicit = LinuxExecutorSelector.select(availability(crest = false),
            LinuxExecutorPreference.CREST, LinuxExecutorRequirements()) { error("must not probe") }
        assertNull(explicit.executor)
        assertEquals(LinuxExecutorFailure.EXECUTOR_MISSING, explicit.attempts.single().failure)
    }

    @Test fun availabilityMatrixDoesNotChangeInstallation() {
        for (burrow in listOf(false, true)) for (crest in listOf(false, true)) {
            val result = LinuxExecutorSelector.select(availability(crest = crest, burrow = burrow),
                LinuxExecutorPreference.AUTO, LinuxExecutorRequirements(), ::success)
            val expected = when {
                burrow -> LinuxExecutor.BURROW
                crest -> LinuxExecutor.CREST
                else -> null
            }
            assertEquals(expected, result.executor)
            assertTrue(result.availability.rootfsInstalled)
        }
    }

    @Test fun automaticSelectionRespectsUnownedExistingHardlinkFormat() {
        for ((metadata, executor) in listOf("CREST" to LinuxExecutor.CREST)) {
            val result = LinuxExecutorSelector.select(availability(metadata = metadata),
                LinuxExecutorPreference.AUTO, LinuxExecutorRequirements(), ::success)
            assertEquals(listOf(executor), result.attempts.map { it.executor })
            assertEquals(executor, result.executor)
        }
    }

    @Test fun automaticSelectionRespectsBurrowOwner() {
        val burrowOwned = availability(crest = false, burrow = true, metadata = "BURROW")
            .copy(executorOwner = LinuxExecutor.BURROW.name)
        assertEquals(listOf(LinuxExecutor.BURROW),
            LinuxExecutorSelector.candidates(LinuxExecutorPreference.AUTO, LinuxExecutor.BURROW.name))
        val result = LinuxExecutorSelector.select(burrowOwned, LinuxExecutorPreference.AUTO,
            LinuxExecutorRequirements(), ::success)
        assertEquals(LinuxExecutor.BURROW, result.executor)
    }

    @Test fun autoPrefersAgclioRtWhenPackagedAndFallsBackToBurrowThenCrest() {
        val allPackaged = availability(agclioRt = true)
        val auto = LinuxExecutorSelector.select(allPackaged, LinuxExecutorPreference.AUTO,
            LinuxExecutorRequirements(), ::success)
        assertEquals(LinuxExecutor.AGCLIO_RT, auto.executor)
        assertEquals(LinuxExecutorMode.AGCLIO_RT_NORMAL, auto.selected?.mode)
        assertEquals(LinuxExecPolicy.AGCLIO_RT, LinuxExecutorSelector.policy(LinuxExecutor.AGCLIO_RT))

        val seen = mutableListOf<LinuxExecutor>()
        val fallback = LinuxExecutorSelector.select(allPackaged, LinuxExecutorPreference.AUTO,
            LinuxExecutorRequirements()) {
            seen += it
            if (it == LinuxExecutor.AGCLIO_RT) LinuxExecutorAttempt(it, failure = LinuxExecutorFailure.PROBE_FAILED)
            else success(it)
        }
        assertEquals(listOf(LinuxExecutor.AGCLIO_RT, LinuxExecutor.BURROW), seen)
        assertEquals(LinuxExecutor.BURROW, fallback.executor)

        val isolated = LinuxExecutorSelector.select(availability(agclioRt = true, metadata = "AGCLIO_RT"),
            LinuxExecutorPreference.BURROW, LinuxExecutorRequirements()) { error("unsafe probe") }
        assertNull(isolated.executor)
        assertEquals(LinuxExecutorFailure.HARDLINK_METADATA, isolated.attempts.single().failure)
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
            if (it == LinuxExecutor.BURROW) LinuxExecutorAttempt(it, failure = LinuxExecutorFailure.PROBE_FAILED)
            else success(it)
        }
        assertEquals(listOf(LinuxExecutor.BURROW, LinuxExecutor.CREST), seen)
        assertEquals(LinuxExecutor.CREST, result.executor)
        // Selection has no user argv or execution callback; launch the chosen plan once.
        var launches = 0
        val userExit = result.executor?.let { launches++; 17 }
        assertEquals(17, userExit)
        assertEquals(1, launches)
        assertEquals(2, seen.size)
    }

    @Test fun cleanupUncertainPreventsFallback() {
        for (rtPackaged in listOf(true, false)) {
            val probed = mutableListOf<LinuxExecutor>()
            val result = LinuxExecutorSelector.select(availability(agclioRt = rtPackaged),
                LinuxExecutorPreference.AUTO, LinuxExecutorRequirements()) {
                probed += it
                LinuxExecutorAttempt(it, failure = LinuxExecutorFailure.PROBE_CLEANUP_UNCERTAIN)
            }
            val firstAvailable = if (rtPackaged) LinuxExecutor.AGCLIO_RT else LinuxExecutor.BURROW
            assertNull(result.executor)
            assertEquals(listOf(firstAvailable), probed)
            val expected = if (rtPackaged) listOf(
                LinuxExecutor.AGCLIO_RT to LinuxExecutorFailure.PROBE_CLEANUP_UNCERTAIN,
            ) else listOf(
                LinuxExecutor.AGCLIO_RT to LinuxExecutorFailure.EXECUTOR_MISSING,
                LinuxExecutor.BURROW to LinuxExecutorFailure.PROBE_CLEANUP_UNCERTAIN,
            )
            // An unpackaged candidate isn't a real preflight; uncertain cleanup must stop all later candidates.
            assertEquals(expected, result.attempts.map { it.executor to it.failure })
        }
    }

    @Test fun crossExecutorMetadataConflictBlocksBeforeProbe() {
        val burrowResult = LinuxExecutorSelector.select(availability(metadata = "CREST"),
            LinuxExecutorPreference.BURROW, LinuxExecutorRequirements()) { error("unsafe probe") }
        assertNull(burrowResult.executor)
        assertEquals(LinuxExecutorFailure.HARDLINK_METADATA, burrowResult.attempts.single().failure)

        val crestResult = LinuxExecutorSelector.select(availability(metadata = "BURROW"),
            LinuxExecutorPreference.CREST, LinuxExecutorRequirements()) { error("unsafe probe") }
        assertNull(crestResult.executor)
        assertEquals(LinuxExecutorFailure.HARDLINK_METADATA, crestResult.attempts.single().failure)

        for (metadata in listOf("CREST", "BURROW")) {
            val rootResult = LinuxExecutorSelector.select(availability(metadata = metadata),
                LinuxExecutorPreference.ROOT, LinuxExecutorRequirements()) { error("unsafe probe") }
            assertNull(rootResult.executor)
            assertEquals(LinuxExecutorFailure.HARDLINK_METADATA, rootResult.attempts.single().failure)
        }
    }

    @Test fun burrowOwnedRootfsRestartsAfterCreatingItsL2sStore() {
        val fresh = availability(metadata = "CLEAR")
        assertEquals(LinuxExecutor.BURROW,
            LinuxExecutorSelector.select(fresh, LinuxExecutorPreference.BURROW,
                LinuxExecutorRequirements(), ::success).executor)
        val burrowOwned = availability(metadata = "BURROW").copy(executorOwner = LinuxExecutor.BURROW.name)
        val selected = LinuxExecutorSelector.select(burrowOwned, LinuxExecutorPreference.BURROW,
            LinuxExecutorRequirements(), ::success)
        assertEquals(LinuxExecutor.BURROW, selected.executor)
        assertFalse(LinuxExecutorSelector.acceptsFormat("BURROW", LinuxExecutor.BURROW.name, LinuxExecutor.CREST))
    }

    @Test fun clearRootfsRespectsOwnerAndFallsBackWhenReleased() {
        val owned = availability().copy(executorOwner = LinuxExecutor.BURROW.name)
        assertEquals(LinuxExecutor.BURROW,
            LinuxExecutorSelector.select(owned, LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements(), ::success).executor)
        assertTrue(LinuxExecutorSelector.acceptsFormat("CLEAR", LinuxExecutor.BURROW.name, LinuxExecutor.CREST))
        assertFalse(LinuxExecutorSelector.acceptsLaunch("CLEAR", LinuxExecutor.BURROW.name, LinuxExecutor.CREST))
        val released = owned.copy(executorOwner = null)
        assertEquals(LinuxExecutor.BURROW,
            LinuxExecutorSelector.select(released, LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements(), ::success).executor)
        assertEquals(LinuxExecutor.CREST,
            LinuxExecutorSelector.select(released.copy(burrowPackaged = false), LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements(), ::success).executor)
        assertNull(LinuxExecutorSelector.select(released.copy(burrowPackaged = false, crestPackaged = false),
            LinuxExecutorPreference.AUTO, LinuxExecutorRequirements()) { error("No packaged executor") }.executor)
    }

    @Test fun missingRootfsOrSupervisorPreventsProbe() {
        for (state in listOf(availability(installed = false), availability().copy(rustPackaged = false))) {
            val result = LinuxExecutorSelector.select(state, LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements()) { error("must not probe") }
            assertNull(result.executor)
        }
    }

    @Test fun requestCapabilitiesExcludeIncompatibleExecutor() {
        val autoOrder = listOf(LinuxExecutor.AGCLIO_RT, LinuxExecutor.BURROW, LinuxExecutor.CREST)
        val readOnly = LinuxExecutorSelector.select(availability(crest = false, burrow = false),
            LinuxExecutorPreference.AUTO, LinuxExecutorRequirements(readOnlyMappings = true)) { error("unsafe probe") }
        assertNull(readOnly.executor)
        assertEquals(autoOrder.map { it to LinuxExecutorFailure.EXECUTOR_MISSING },
            readOnly.attempts.map { it.executor to it.failure })
        for (rtPackaged in listOf(true, false)) {
            val native = LinuxExecutorSelector.select(availability(agclioRt = rtPackaged), LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements(nativeHardlinks = true)) { error("native hardlink requirement forbids preflight") }
            assertNull(native.executor)
            assertEquals(autoOrder.map {
                it to (if (it == LinuxExecutor.AGCLIO_RT && !rtPackaged) LinuxExecutorFailure.EXECUTOR_MISSING
                else LinuxExecutorFailure.NATIVE_HARDLINKS)
            }, native.attempts.map { it.executor to it.failure })
        }
        val musl = LinuxExecutorSelector.select(availability(libc = RuntimeLibc.MUSL, agclioRt = true),
            LinuxExecutorPreference.AUTO, LinuxExecutorRequirements(sharedTools = setOf(SharedTool.NODE))) { error("incompatible") }
        assertNull(musl.executor)
        assertEquals(autoOrder.map { it to LinuxExecutorFailure.COMPONENT_MAPPING },
            musl.attempts.map { it.executor to it.failure })
    }

    @Test fun burrowAcceptsReadOnlyMappingsInExplicitAndAutoModes() {
        val explicit = LinuxExecutorSelector.select(availability(), LinuxExecutorPreference.BURROW,
            LinuxExecutorRequirements(readOnlyMappings = true), ::success)
        assertEquals(LinuxExecutor.BURROW, explicit.executor)
        assertEquals(LinuxExecutorMode.BURROW_NORMAL, explicit.selected?.mode)

        val auto = LinuxExecutorSelector.select(availability(crest = false, burrow = true),
            LinuxExecutorPreference.AUTO, LinuxExecutorRequirements(readOnlyMappings = true), ::success)
        assertEquals(LinuxExecutor.BURROW, auto.executor)
        assertEquals(LinuxExecutorMode.BURROW_NORMAL, auto.selected?.mode)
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
        val selected = LinuxExecutorSelector.select(availability(), LinuxExecutorPreference.BURROW, python, ::success)
        assertEquals(LinuxExecutor.BURROW, selected.executor)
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


    @Test fun retiredPreferenceUsesAutoWithoutClaimingRetiredOwnedFilesystem() {
        val preference = LinuxExecutorSelector.savedPreference("PROOT")
        assertEquals(LinuxExecutorPreference.AUTO, preference)
        assertEquals(LinuxExecutorPreference.CREST, LinuxExecutorSelector.savedPreference("CREST"))
        assertEquals(LinuxExecutor.BURROW,
            LinuxExecutorSelector.select(availability(), preference, LinuxExecutorRequirements(), ::success).executor)
        for (metadata in listOf("CLEAR", "PROOT")) {
            val retired = availability(metadata = metadata).copy(executorOwner = "PROOT")
            for (candidate in listOf(preference, LinuxExecutorPreference.CREST, LinuxExecutorPreference.BURROW)) {
                val refused = LinuxExecutorSelector.select(retired, candidate, LinuxExecutorRequirements()) {
                    error("Must not probe or claim a retired executor's environment")
                }
                assertNull(refused.executor)
                assertEquals(LinuxExecutorFailure.HARDLINK_METADATA, refused.attempts.single().failure)
                assertTrue(refused.reason.contains("has not been changed"))
            }
        }
    }

    @Test fun currentOwnersNeverFallBackToAnotherEngine() {
        for (executor in listOf(LinuxExecutor.CREST, LinuxExecutor.BURROW)) {
            val owned = availability(metadata = executor.name).copy(executorOwner = executor.name)
            assertEquals(executor, LinuxExecutorSelector.select(owned, LinuxExecutorPreference.AUTO,
                LinuxExecutorRequirements(), ::success).executor)
            val wrong = if (executor == LinuxExecutor.CREST) LinuxExecutorPreference.BURROW else LinuxExecutorPreference.CREST
            assertNull(LinuxExecutorSelector.select(owned, wrong, LinuxExecutorRequirements()) {
                error("Must not probe the wrong filesystem format")
            }.executor)
        }
    }
}
