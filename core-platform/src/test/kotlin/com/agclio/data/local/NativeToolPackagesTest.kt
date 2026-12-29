package com.agclio.data.local

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeToolPackagesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun gitRefreshesAptEvenWhenTheOldIndexWouldSucceed() = runBlocking {
        val calls = mutableListOf<String>()
        val result = NativeToolPackages.downloadAptArchives(refreshFirst = true,
            refresh = { calls += "update" },
            download = { calls += "download"; LocalCommandResult(0, "OK", 0) })
        assertEquals(0, result.exitCode)
        assertEquals(listOf("update", "download"), calls)
    }

    @Test fun failedAptRefreshDoesNotContinueToAnOldGitIndex() = runBlocking {
        val failure = runCatching {
            NativeToolPackages.downloadAptArchives(refreshFirst = true,
                refresh = { error("repository unavailable") },
                download = { throw AssertionError("called with stale metadata") })
        }.exceptionOrNull()
        assertEquals("repository unavailable", failure?.message)
    }

    @Test fun otherAptToolsStillOnlyRefreshWhenDownloadFails() = runBlocking {
        val calls = mutableListOf<String>()
        var attempts = 0
        val result = NativeToolPackages.downloadAptArchives(refreshFirst = false,
            refresh = { calls += "update" },
            download = {
                calls += "download"
                LocalCommandResult(if (attempts++ == 0) 100 else 0, "", 0)
            })
        assertEquals(0, result.exitCode)
        assertEquals(listOf("download", "update", "download"), calls)
    }

    @Test fun packageNamesFollowNativeDistribution() {
        assertEquals(listOf("python", "python-pip"), NativeToolPackages.packages(SharedTool.PYTHON, "apt", true))
        assertEquals(listOf("python3", "py3-pip"), NativeToolPackages.packages(SharedTool.PYTHON, "apk", false))
        assertEquals(listOf("python3", "python3-pip"), NativeToolPackages.packages(SharedTool.PYTHON, "dnf", false))
        assertEquals(listOf("nodejs", "npm"), NativeToolPackages.packages(SharedTool.NODE, "apt", false))
        assertEquals(listOf("git"), NativeToolPackages.uninstallPackages(SharedTool.GIT, "apt", false))
        assertEquals(listOf("nodejs", "npm"), NativeToolPackages.uninstallPackages(SharedTool.NODE, "apt", false))
        assertEquals("python3", NativeToolPackages.binaryName(SharedTool.PYTHON, false))
        assertEquals("gh", NativeToolPackages.githubCliPackage("apt"))
        assertEquals("gh", NativeToolPackages.githubCliPackage("dnf"))
        assertEquals("github-cli", NativeToolPackages.githubCliPackage("apk"))
        assertEquals(
            listOf("/bin/sh", "-c", "unset GIT_EXEC_PATH GIT_TEMPLATE_DIR GIT_SSL_CAINFO; exec \"\$@\"", "sh", "/usr/bin/mkdir", "-p", "/tmp/a"),
            NativeToolPackages.cleanNativeToolArgv(termux = false, prefix = "", argv = listOf("/usr/bin/mkdir", "-p", "/tmp/a")),
        )
        assertEquals(
            listOf("/data/usr/bin/sh", "-c", "unset GIT_EXEC_PATH GIT_TEMPLATE_DIR GIT_SSL_CAINFO; exec \"\$@\"", "sh", "/data/usr/bin/apt-get", "update"),
            NativeToolPackages.cleanNativeToolArgv(termux = true, prefix = "/data/usr", argv = listOf("/data/usr/bin/apt-get", "update")),
        )
    }

    private val aptInstall = listOf("/usr/bin/apt-get", "-y", "--no-remove", "install", "gh")
    private val dpkgRepair = listOf("/usr/bin/dpkg", "--force-confold", "--configure", "-a")
    private val interrupted = LocalCommandResult(100,
        "E: dpkg was interrupted, you must manually run 'dpkg --configure -a' to correct the problem.", 0)

    @Test fun interruptedDpkgIsRecoveredBeforeRetryingTheSameInstall() = runBlocking {
        val commands = mutableListOf<List<String>>()
        val logs = mutableListOf<String>()
        val ok = LocalCommandResult(0, "done", 0)
        val answers = ArrayDeque(listOf(interrupted, ok, ok))
        val result = NativeToolPackages.runAptWithDpkgRecovery(aptInstall, "/usr/bin/dpkg", {
            commands.add(it)
            answers.removeFirst()
        }, { logs.add(it) })
        assertEquals(ok, result)
        assertEquals(listOf(aptInstall, dpkgRepair, aptInstall), commands)
        assertEquals(1, logs.size)
    }

    @Test fun ordinaryAptFailureDoesNotModifyDpkg() = runBlocking {
        val commands = mutableListOf<List<String>>()
        val failure = LocalCommandResult(100, "Could not get lock /var/lib/dpkg/lock-frontend", 0)
        val result = NativeToolPackages.runAptWithDpkgRecovery(aptInstall, "/usr/bin/dpkg", {
            commands.add(it)
            failure
        }, {})
        assertEquals(failure, result)
        assertEquals(listOf(aptInstall), commands)
    }

    @Test fun failedDpkgRecoveryDoesNotRetryTheInstall() = runBlocking {
        val commands = mutableListOf<List<String>>()
        val error = runCatching {
            NativeToolPackages.runAptWithDpkgRecovery(aptInstall, "/usr/bin/dpkg", {
                commands.add(it)
                if (it == aptInstall) interrupted else LocalCommandResult(1, "postinst failed", 0)
            }, {})
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertTrue(error?.message.orEmpty().contains("postinst failed"))
        assertEquals(listOf(aptInstall, dpkgRepair), commands)
    }

    @Test fun repeatedDpkgInterruptionStopsInsteadOfLooping() = runBlocking {
        val commands = mutableListOf<List<String>>()
        val error = runCatching {
            NativeToolPackages.runAptWithDpkgRecovery(aptInstall, "/usr/bin/dpkg", {
                commands.add(it)
                if (it == aptInstall) interrupted else LocalCommandResult(0, "", 0)
            }, {})
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals(listOf(aptInstall, dpkgRepair, aptInstall), commands)
    }

    @Test fun aptCacheImportsOnlyCompletedRegularArchives() {
        val source = temp.newFolder("source")
        val destination = temp.newFolder("destination")
        File(source, "git_1_arm64.deb").writeText("package")
        File(source, "lock").writeText("lock")
        File(source, "empty.deb").createNewFile()
        File(source, "partial").mkdir()
        File(source, "partial/node.deb").writeText("partial")
        Files.createSymbolicLink(File(source, "redirected.deb").toPath(), File(source, "git_1_arm64.deb").toPath())
        NativeToolPackages.copyAptArchives(source, destination)
        assertEquals(setOf("git_1_arm64.deb"), destination.list()!!.toSet())
        assertEquals("package", File(destination, "git_1_arm64.deb").readText())
    }

    @Test fun apkCacheCopiesOnlyPackagesAndIndexCandidates() {
        val source = temp.newFolder("apk")
        val destination = temp.newFolder("apk-cache")
        File(source, "nodejs-24.0-r0.apk").writeText("package")
        File(source, "APKINDEX.12345678.tar.gz").writeText("index")
        File(source, "APKINDEX.12345678.adb").writeText("index")
        File(source, "installed").writeText("database")
        File(source, "trusted.rsa.pub").writeText("key")
        File(source, "partial.apk").createNewFile()
        Files.createSymbolicLink(File(source, "link.apk").toPath(), File(source, "nodejs-24.0-r0.apk").toPath())
        NativeToolPackages.copyApkArchives(source, destination)
        assertEquals(setOf("nodejs-24.0-r0.apk", "APKINDEX.12345678.tar.gz", "APKINDEX.12345678.adb"),
            destination.list()!!.toSet())
    }

    @Test fun rpmCachePreservesRepositoryLayoutWithoutImportingMetadataOrLinks() {
        val source = temp.newFolder("rpm")
        val destination = temp.newFolder("rpm-cache")
        val packages = File(source, "updates-abcd/packages").apply { mkdirs() }
        File(packages, "git-1.aarch64.rpm").writeText("package")
        File(packages, "partial.rpm").createNewFile()
        File(source, "updates-abcd/repodata").mkdir()
        File(source, "updates-abcd/repodata/repomd.xml").writeText("metadata")
        File(source, "updates-abcd/temporary_files.toml").writeText("state")
        Files.createSymbolicLink(File(source, "other").toPath(), File(source, "updates-abcd").toPath())
        NativeToolPackages.copyRpmArchives(source, destination)
        assertEquals(listOf("updates-abcd/packages/git-1.aarch64.rpm"),
            destination.walkTopDown().filter { it.isFile }.map { it.relativeTo(destination).invariantSeparatorsPath }.toList())
    }

    @Test fun chrootCacheTransferAcceptsDebianArchiveBasenamesOnly() {
        assertTrue(NativeToolPackages.isDebArchiveName("git_1%3a2.43.0-1~ubuntu_arm64.deb"))
        assertTrue(NativeToolPackages.isDebArchiveName("libstdc++6_14.2.0-1_arm64.deb"))
        for (name in listOf("../git.deb", "/tmp/git.deb", "-git.deb", "git;id.deb",
            "git\n.deb", "git.deb.tmp", "git.apk", "a".repeat(256) + ".deb")) {
            assertFalse(name, NativeToolPackages.isDebArchiveName(name))
        }
    }

    @Test fun nativeReceiptDoesNotSurviveBinaryRemovalOrChange() {
        val root = temp.newFolder("rootfs")
        val binary = File(root, "usr/bin/node").apply {
            parentFile!!.mkdirs()
            val elf = ByteBuffer.allocate(120).order(ByteOrder.LITTLE_ENDIAN)
            elf.put(byteArrayOf(0x7f, 69, 76, 70, 2, 1, 1))
            elf.putShort(16, 2)
            elf.putShort(18, 183)
            elf.putLong(32, 64)
            elf.putShort(54, 56)
            elf.putShort(56, 1)
            writeBytes(elf.array())
            assertTrue(setExecutable(true))
        }
        val marker = File(root, "root/.local/share/agclio/native-tools/node").apply {
            parentFile!!.mkdirs()
            writeText("/usr/bin/node\nv26\n" + binary.length() + "\n" + binary.lastModified() + "\n")
        }
        fun verified() = NativeToolPackages.verifiedGuestTool(root, LinuxTerminalRuntime.UBUNTU, SharedTool.NODE)
        assertEquals("v26", verified()?.version)
        binary.appendText("changed")
        assertNull(verified())
        assertTrue(binary.delete())
        assertNull(verified())
        assertTrue(marker.exists())
    }
}
