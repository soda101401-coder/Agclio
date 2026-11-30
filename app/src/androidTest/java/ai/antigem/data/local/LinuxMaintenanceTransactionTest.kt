package ai.antigem.data.local

import android.content.Context
import android.content.ContextWrapper
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated private directories. Never operate on the real installed distribution. */
@RunWith(AndroidJUnit4::class)
class LinuxMaintenanceTransactionTest {
    private val distro = LinuxTerminalRuntime.UBUNTU

    private fun isolated(block: suspend (Context, File) -> Unit) = runBlocking {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(base.cacheDir, "maintenance-test-" + UUID.randomUUID()).apply { mkdirs() }
        val files = File(dir, "files").apply { mkdir() }
        val noBackup = File(dir, "state").apply { mkdir() }
        val app = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = files
            override fun getNoBackupFilesDir(): File = noBackup
            override fun getCacheDir(): File = dir
        }
        try { block(app, dir) } finally { dir.deleteRecursively() }
    }

    private suspend fun operation(app: Context, op: LinuxMaintenanceOperation, expected: String? = null) {
        LinuxEnvironmentManager.maintain(app, distro, op, expectedIdentity = expected)
        withTimeout(15_000) {
            while (LinuxEnvironmentManager.states.value[distro]?.phase?.busy != false) delay(50)
        }
    }

    @Test fun interruptedResetRestoresOldDirectoryAndPreservesUnrelatedData() = isolated { app, dir ->
        val parent = File(app.filesDir, "linux-runtimes").apply { mkdir() }
        val id = UUID.randomUUID().toString()
        val retired = File(parent, ".retired-$id").apply { mkdir() }
        File(retired, "user-data").writeText("preserved")
        val candidate = File(parent, ".stage-$id").apply { mkdir() }
        File(candidate, "partial").writeText("not activated")
        val shared = File(app.filesDir, "shared-projects").apply { mkdir() }
        File(shared, "keep").writeText("shared")
        fun key(f: File): String = Os.lstat(f.path).let { "${it.st_dev}:${it.st_ino}" }
        val journal = File(app.noBackupFilesDir, "linux-maintenance-v1").apply { mkdir() }
        val record = File(journal, distro.container + ".json")
        record.writeText(JSONObject().put("version", 1).put("environment", distro.container)
            .put("id", id).put("operation", "RESET").put("phase", "READY")
            .put("old", key(retired)).put("candidate", key(candidate)).put("image", distro.image).toString())
        assertEquals("INTERRUPTED", LinuxEnvironmentManager.inspectEnvironment(app, distro).state)
        LinuxEnvironmentManager.recoverInterruptedOnStartup(app)
        withTimeout(15_000) {
            while (record.exists() || LinuxEnvironmentManager.states.value[distro]?.phase?.busy != false) delay(50)
        }
        assertEquals(LinuxInstallPhase.READY, LinuxEnvironmentManager.states.value[distro]?.phase)
        assertEquals("preserved", File(parent, distro.container + "/user-data").readText())
        assertFalse(candidate.exists())
        assertFalse(record.exists())
        assertEquals("shared", File(shared, "keep").readText())
    }

    @Test fun missingMarkerCanBeRepairedOnlyWithBoundProvenance() = isolated { app, _ ->
        val live = File(app.filesDir, "linux-runtimes/${distro.container}")
        val root = File(live, "rootfs")
        for (name in listOf("etc", "root", "usr/bin", "bin", "tmp", "run", "dev/shm"))
            File(root, name).mkdirs()
        // Minimal static ARM64 ELF headers for structural checks only. No code executes.
        val elf = java.nio.ByteBuffer.allocate(120).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        elf.putInt(0, 0x464c457f)
        elf.put(4, 2)
        elf.put(5, 1)
        elf.putShort(18, 183.toShort())
        elf.putLong(32, 64L)
        elf.putShort(54, 56)
        elf.putShort(56, 1)
        elf.putInt(64, 1)
        File(root, "bin/sh").writeBytes(elf.array())
        File(root, "usr/bin/env").writeBytes(elf.array())
        File(root, "root/user-data").writeText("keep")
        val marker = File(live, "image")
        marker.writeText(distro.image + "\n")
        // A legacy valid marker may be retained in a bound provenance record.
        operation(app, LinuxMaintenanceOperation.REPAIR)
        assertEquals(LinuxInstallPhase.READY, LinuxEnvironmentManager.states.value[distro]?.phase)
        assertTrue(File(live, "image-provenance").isFile)
        assertTrue(marker.delete())
        assertNull(LinuxEnvironmentManager.installedImage(app, distro))
        operation(app, LinuxMaintenanceOperation.REPAIR)
        assertEquals(LinuxInstallPhase.READY, LinuxEnvironmentManager.states.value[distro]?.phase)
        assertEquals(distro.image, LinuxEnvironmentManager.installedImage(app, distro))
        assertEquals("keep", File(root, "root/user-data").readText())
        // Provenance cannot be applied to a replacement rootfs.
        assertTrue(root.renameTo(File(live, "unrelated-root")))
        assertTrue(root.mkdir())
        assertNull(LinuxEnvironmentManager.installedImage(app, distro))
    }

    @Test fun changedTargetRejectsDestructiveConfirmation() = isolated { app, _ ->
        val live = File(app.filesDir, "linux-runtimes/${distro.container}").apply { mkdirs() }
        File(live, "rootfs").mkdir()
        val expected = Os.lstat(live.path).let { "${it.st_dev}:${it.st_ino}" }
        val old = File(live.parentFile, "unrelated-old")
        assertTrue(live.renameTo(old))
        File(live, "rootfs").mkdirs()
        File(live, "rootfs/keep").writeText("new environment")
        operation(app, LinuxMaintenanceOperation.DELETE, expected)
        assertEquals(LinuxInstallPhase.FAILED, LinuxEnvironmentManager.states.value[distro]?.phase)
        assertEquals("new environment", File(live, "rootfs/keep").readText())
        assertTrue(old.isDirectory)
    }

    @Test fun deleteCleansOnlySelectedDistroAndKnownCache() = isolated { app, dir ->
        val live = File(app.filesDir, "linux-runtimes/${distro.container}")
        File(live, "rootfs/root").mkdirs()
        File(live, "rootfs/root/keep").writeText("guest")
        val shared = File(app.filesDir, "shared-projects").apply { mkdir() }
        File(shared, "project").writeText("shared")
        java.nio.file.Files.createSymbolicLink(File(live, "rootfs/root/link").toPath(), shared.toPath())
        val scratch = File(dir, "lx/${distro.container}").apply { mkdirs() }
        File(scratch, "temporary").writeText("scratch")
        val other = File(dir, "lx/${LinuxTerminalRuntime.DEBIAN.container}").apply { mkdirs() }
        File(other, "keep").writeText("other")
        val cache = File(dir, "linux-image-cache-v1/${distro.container}").apply { mkdirs() }
        val blob = File(cache, "a".repeat(64) + ".blob")
        blob.writeText("cached")
        val unknown = File(cache, "unrecognized")
        unknown.writeText("keep")
        operation(app, LinuxMaintenanceOperation.DELETE)
        assertEquals(LinuxInstallPhase.READY, LinuxEnvironmentManager.states.value[distro]?.phase)
        assertFalse(live.exists())
        assertFalse(scratch.exists())
        assertFalse(blob.exists())
        assertEquals("keep", unknown.readText())
        assertEquals("other", File(other, "keep").readText())
        assertEquals("shared", File(shared, "project").readText())
    }

    @Test fun unrecordedStageRemainsProtected() = isolated { app, _ ->
        val parent = File(app.filesDir, "linux-runtimes").apply { mkdir() }
        val id = UUID.randomUUID().toString()
        val unknown = File(parent, ".stage-$id").apply { mkdir() }
        File(unknown, "keep").writeText("unknown identity")
        val journal = File(app.noBackupFilesDir, "linux-maintenance-v1").apply { mkdir() }
        val record = File(journal, distro.container + ".json")
        record.writeText(JSONObject().put("version", 1).put("environment", distro.container)
            .put("id", id).put("operation", "INSTALL").put("phase", "PREPARING")
            .put("old", JSONObject.NULL).put("candidate", JSONObject.NULL)
            .put("image", distro.image).toString())
        operation(app, LinuxMaintenanceOperation.RECOVER)
        assertEquals(LinuxInstallPhase.FAILED, LinuxEnvironmentManager.states.value[distro]?.phase)
        assertTrue(record.exists())
        assertEquals("unknown identity", File(unknown, "keep").readText())
    }

    @Test fun unknownTicketBlocksDelete() = isolated { app, _ ->
        val root = File(app.filesDir, "linux-runtimes/${distro.container}/rootfs").apply { mkdirs() }
        File(root, "user-data").writeText("keep")
        val leases = File(app.noBackupFilesDir, "linux-environment-leases-v1/${distro.container}").apply { mkdirs() }
        File(leases, "unknown-ticket").writeText("unknown")
        operation(app, LinuxMaintenanceOperation.DELETE)
        assertEquals(LinuxInstallPhase.FAILED, LinuxEnvironmentManager.states.value[distro]?.phase)
        assertEquals("keep", File(root, "user-data").readText())
    }
}
