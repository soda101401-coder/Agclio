package ai.antigem.data.local

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Paths
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith

/** All fixtures are isolated app-private directories; no real guest is used. */
@RunWith(AndroidJUnit4::class)
class LinuxEnvironmentBackupTest {
    private val distro = LinuxTerminalRuntime.UBUNTU

    private fun isolated(block: suspend (Context, File) -> Unit) = runBlocking {
        Assume.assumeTrue(LinuxEnvironmentManager.canInstall())
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(base.cacheDir, "linux-backup-test-" + UUID.randomUUID()).apply { mkdirs() }.canonicalFile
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

    private fun fixture(app: Context): File {
        val env = File(app.filesDir, "linux-runtimes/${distro.container}")
        val root = File(env, "rootfs")
        listOf("etc", "root", "usr/bin", "bin", "tmp", "var/lib/dpkg", "opt/agclio/kernel-cli")
            .forEach { File(root, it).mkdirs() }
        val elf = ByteBuffer.allocate(120).order(ByteOrder.LITTLE_ENDIAN)
        elf.putInt(0, 0x464c457f)
        elf.put(4, 2)
        elf.put(5, 1)
        elf.putShort(18, 183.toShort())
        elf.putLong(32, 64)
        elf.putShort(54, 56)
        elf.putShort(56, 1)
        elf.putInt(64, 1)
        File(root, "bin/sh").writeBytes(elf.array())
        File(root, "usr/bin/env").writeBytes(elf.array())
        File(root, "bin/sh").setExecutable(true)
        File(root, "usr/bin/env").setExecutable(true)
        File(env, "image").writeText(distro.image + "\n")
        File(env, "android-resolver-policy").writeText("192.0.2.53")
        val resolver = "# Agclio managed resolver\nnameserver 192.0.2.53\n"
        File(root, "etc/resolv.conf").writeText(resolver)
        File(env, "android-resolver-owner").writeText(resolver)
        val original = java.util.Base64.getEncoder().encodeToString("nameserver 192.0.2.1\n".toByteArray())
        File(env, "android-resolver-original").writeText("file:rw-r--r--:$original")
        File(root, "var/lib/dpkg/status").writeText("Package: example\n")
        File(root, "root/user").writeText("user home")
        File(root, "opt/agclio/kernel-cli/projected").writeText("regenerable")
        val name = "文件-" + "long".repeat(35)
        File(root, "root/$name").writeText("UTF-8 and PAX")
        Files.createSymbolicLink(File(root, "root/symbolic").toPath(), Paths.get("/root/user"))
        return root
    }

    private fun archive(app: Context, id: String) = File(app.noBackupFilesDir, "linux-backups-v1/$id.agclio-linux")

    @Test fun nativeRoundTripExportImportAndRestore() = isolated { app, dir ->
        val root = fixture(app)
        val shared = File(app.filesDir, "shared-projects").apply { mkdirs() }
        File(shared, "keep").writeText("shared")
        val sparse = File(root, "root/sparse")
        RandomAccessFile(sparse, "rw").use { it.setLength(2L * 1024 * 1024); it.seek(it.length() - 1); it.write(7) }
        val info = LinuxEnvironmentBackups.create(app, distro) {}
        assertEquals(distro, info.distro)
        assertTrue(info.entries > 0)
        val export = File(dir, "export.agclio-linux")
        LinuxEnvironmentBackups.export(app, info.id, Uri.fromFile(export)) {}
        val imported = LinuxEnvironmentBackups.importBackup(app, Uri.fromFile(export)) {}
        assertEquals(info.sha256, imported.sha256)
        val identity = LinuxEnvironmentManager.inspectEnvironment(app, distro).identity
        assertNotNull(identity)
        File(root, "root/user").writeText("after backup")
        LinuxEnvironmentBackups.restore(app, imported.id, distro, identity) {}
        assertEquals("user home", File(root, "root/user").readText())
        assertEquals("Package: example\n", File(root, "var/lib/dpkg/status").readText())
        val resolver = "# Agclio managed resolver\nnameserver 192.0.2.53\n"
        assertEquals(resolver, File(root, "etc/resolv.conf").readText())
        assertEquals(resolver, File(root.parentFile, "android-resolver-owner").readText())
        assertTrue(File(root.parentFile, "android-resolver-original").readText().startsWith("file:rw-r--r--:"))
        assertEquals("192.0.2.53", File(root.parentFile, "android-resolver-policy").readText())
        assertTrue(File(root, "bin/sh").canExecute())
        assertEquals("/root/user", Files.readSymbolicLink(File(root, "root/symbolic").toPath()).toString())
        assertEquals("UTF-8 and PAX", File(root, "root/文件-" + "long".repeat(35)).readText())
        assertEquals(2L * 1024 * 1024, sparse.length())
        RandomAccessFile(sparse, "r").use { it.seek(it.length() - 1); assertEquals(7, it.read()) }
        assertFalse(File(root, "opt/agclio/kernel-cli/projected").exists())
        assertEquals("shared", File(shared, "keep").readText())
        assertTrue(File(root.parentFile, "image-provenance").readText().contains("backup-unverified"))
        LinuxEnvironmentBackups.delete(app, info.id)
        assertFalse(archive(app, info.id).exists())
        assertTrue(export.exists())
    }

    @Test fun exportReadbackMustMatchBytesWrittenEvenIfSourceChangesLater() = isolated { app, dir ->
        fixture(app)
        val info = LinuxEnvironmentBackups.create(app, distro) {}
        val source = archive(app, info.id)
        val exported = File(dir, "export.agclio-linux")
        val failure = runCatching {
            LinuxEnvironmentBackups.export(app, info.id, Uri.fromFile(exported)) { progress ->
                if (progress.phase == "EXPORTING" && progress.bytes == progress.total) {
                    // Simulate same-length provider corruption after the final write. A
                    // later snapshot of the source must not redefine what was sent.
                    listOf(source, exported).forEach { file ->
                        RandomAccessFile(file, "rw").use { it.write(0) }
                    }
                }
            }
        }.exceptionOrNull()
        assertEquals("Export verification failed; provider may have left an incomplete document", failure?.message)
    }

    @Test fun realHardlinkTopologySurvivesRestore() = isolated { app, _ ->
        val root = fixture(app)
        val first = File(root, "root/user")
        val second = File(root, "root/other-link")
        try { Files.createLink(second.toPath(), first.toPath()) }
        catch (unsupported: Exception) { Assume.assumeNoException(unsupported) }
        val info = LinuxEnvironmentBackups.create(app, distro) {}
        val identity = LinuxEnvironmentManager.inspectEnvironment(app, distro).identity
        LinuxEnvironmentBackups.restore(app, info.id, distro, identity) {}
        assertEquals(Os.lstat(first.path).st_ino, Os.lstat(second.path).st_ino)
        first.writeText("same inode")
        assertEquals("same inode", second.readText())
    }

    @Test fun corruptedBackupAndUnknownLeasePreserveOldEnvironment() = isolated { app, dir ->
        val root = fixture(app)
        val info = LinuxEnvironmentBackups.create(app, distro) {}
        val identity = LinuxEnvironmentManager.inspectEnvironment(app, distro).identity
        val leases = File(app.noBackupFilesDir, "linux-environment-leases-v1/${distro.container}").apply { mkdirs() }
        val ticket = File(leases, "unknown-ticket").apply { writeText("unknown") }
        assertTrue(runCatching { LinuxEnvironmentBackups.create(app, distro) {} }.isFailure)
        assertTrue(runCatching { LinuxEnvironmentBackups.restore(app, info.id, distro, identity) {} }.isFailure)
        assertEquals("user home", File(root, "root/user").readText())
        assertTrue(ticket.delete())
        val corrupt = File(dir, "corrupt.agclio-linux")
        archive(app, info.id).copyTo(corrupt)
        RandomAccessFile(corrupt, "rw").use { f ->
            f.seek(f.length() - 1)
            val last = f.read()
            f.seek(f.length() - 1)
            f.write(last xor 1)
        }
        assertTrue(runCatching { LinuxEnvironmentBackups.importBackup(app, Uri.fromFile(corrupt)) {} }.isFailure)
        val external = File(dir, "external.tar.gz").apply { writeText("not an Agclio archive") }
        assertTrue(runCatching { LinuxEnvironmentBackups.importBackup(app, Uri.fromFile(external)) {} }.isFailure)
        assertEquals(1, LinuxEnvironmentBackups.list(app).size)
    }

    @Test fun cancelledRestoreRollsBackStaging() = isolated { app, _ ->
        val root = fixture(app)
        val info = LinuxEnvironmentBackups.create(app, distro) {}
        val identity = LinuxEnvironmentManager.inspectEnvironment(app, distro).identity
        File(root, "root/user").writeText("keep current")
        val result = runCatching {
            LinuxEnvironmentBackups.restore(app, info.id, distro, identity) { p ->
                if (p.phase == "RESTORING") throw CancellationException("fixture cancellation")
            }
        }
        assertTrue(result.isFailure)
        assertEquals("keep current", File(root, "root/user").readText())
        assertEquals(identity, LinuxEnvironmentManager.inspectEnvironment(app, distro).identity)
    }

    @Test fun activeUseLockRejectsColdBackupAndRestore() = isolated { app, _ ->
        val root = fixture(app)
        val info = LinuxEnvironmentBackups.create(app, distro) {}
        val identity = LinuxEnvironmentManager.inspectEnvironment(app, distro).identity
        val lock = File(app.noBackupFilesDir, "linux-environment-leases-v1/${distro.container}/use.lock")
        java.nio.channels.FileChannel.open(lock.toPath(), java.nio.file.StandardOpenOption.READ,
            java.nio.file.StandardOpenOption.WRITE).use { channel ->
            channel.lock(0L, Long.MAX_VALUE, true).use {
                assertTrue(runCatching { LinuxEnvironmentBackups.create(app, distro) {} }.isFailure)
                assertTrue(runCatching { LinuxEnvironmentBackups.restore(app, info.id, distro, identity) {} }.isFailure)
            }
        }
        assertEquals("user home", File(root, "root/user").readText())
    }

    @Test fun nonportableLinkBackingRefusesBackup() = isolated { app, _ ->
        val root = fixture(app)
        File(root, ".l2s").mkdir()
        File(root, ".l2s/backing").writeText("legacy")
        assertTrue(runCatching { LinuxEnvironmentBackups.create(app, distro) {} }.isFailure)
        assertTrue(LinuxEnvironmentBackups.list(app).isEmpty())
        assertEquals("legacy", File(root, ".l2s/backing").readText())
    }
}
