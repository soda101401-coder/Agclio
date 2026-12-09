package ai.antigem.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RuntimeManifestAndInstallModeTest {

    private val validManifest = """
        {
          "schema_version": 1,
          "runtime_version": "2026.11.22",
          "release_tag": "runtime-2026.11.22-arm64",
          "release_page": "https://github.com/soda101401-coder/Agclio/releases/tag/runtime-2026.11.22-arm64",
          "min_apk_version_code": 135,
          "max_apk_version_code": 200,
          "min_sdk": 37,
          "artifacts": {
            "arm64": {
              "arch": "aarch64",
              "abi": "arm64-v8a",
              "asset_name": "bootrapz_android17_arm64_2026-11-22.zip",
              "download_url": "https://github.com/soda101401-coder/Agclio/releases/download/runtime-2026.11.22-arm64/bootrapz_android17_arm64_2026-11-22.zip",
              "size_bytes": 404615578,
              "size_label": "~386 MB",
              "sha256": "8297dfe8ce36b2fc55e7696cbbbe664947e3b40cb8ed4243c32836eda3a9ca24"
            }
          }
        }
    """.trimIndent()

    @Test
    fun parsesCompatibleForkRuntimeManifest() {
        val artifact = LocalEnvironmentManager.parseRuntimeArtifact(
            rawJson = validManifest,
            targetAbi = "arm64",
            apkVersionCode = 136,
            deviceSdk = 37
        )
        assertNotNull(artifact)
        assertEquals("2026.11.22", artifact!!.runtimeVersion)
        assertEquals("runtime-2026.11.22-arm64", artifact.releaseTag)
        assertEquals("bootrapz_android17_arm64_2026-11-22.zip", artifact.assetName)
        assertEquals(404_615_578L, artifact.sizeBytes)
        assertEquals("8297dfe8ce36b2fc55e7696cbbbe664947e3b40cb8ed4243c32836eda3a9ca24", artifact.sha256)
    }

    @Test
    fun enforcesApkVersionAndSdkCompatibility() {
        assertNull(LocalEnvironmentManager.parseRuntimeArtifact(validManifest, "arm64", apkVersionCode = 134, deviceSdk = 37))
        assertNull(LocalEnvironmentManager.parseRuntimeArtifact(validManifest, "arm64", apkVersionCode = 201, deviceSdk = 37))
        assertNull(LocalEnvironmentManager.parseRuntimeArtifact(validManifest, "arm64", apkVersionCode = 136, deviceSdk = 36))
    }

    @Test
    fun rejectsUpstreamRuntimeUrls() {
        val upstreamManifest = validManifest.replace(
            "https://github.com/soda101401-coder/Agclio/releases/download/runtime-2026.11.22-arm64/bootrapz_android17_arm64_2026-11-22.zip",
            "https://github.com/Santoshkurmi/antigem/releases/download/rootfs-v2/bootrapz_2026-11-19.zip"
        )
        assertNull(LocalEnvironmentManager.parseRuntimeArtifact(upstreamManifest, "arm64", apkVersionCode = 136, deviceSdk = 37))
    }

    @Test
    fun rejectsManifestWithoutSha256() {
        val unsignedManifest = validManifest.replace(
            "8297dfe8ce36b2fc55e7696cbbbe664947e3b40cb8ed4243c32836eda3a9ca24",
            ""
        )
        assertNull(LocalEnvironmentManager.parseRuntimeArtifact(unsignedManifest, "arm64", apkVersionCode = 136, deviceSdk = 37))
    }

    @Test
    fun defaultRuntimePointsToForkAndroid17Arm64() {
        val def = LocalEnvironmentManager.DEFAULT_RUNTIME_ARTIFACT
        assertEquals("Agclio-terminal-android17-arm64.zip", def.assetName)
        assertEquals(329_327_616L, def.sizeBytes)
        assertEquals("7e8668d2a3c3490d4feb1d61f6238be4cbe57cfa0cf4e3cc3cf0e0b027266886", def.sha256)
        assertTrue(def.downloadUrl.startsWith("https://github.com/soda101401-coder/Agclio/releases/download/"))
        assertEquals(listOf(RootfsMirror.GITHUB), LocalEnvironmentManager.ROOTFS_MIRRORS)
    }

    @Test
    fun repairModePreservesExistingHomeFilesOnly() {
        val tempRoot = Files.createTempDirectory("antigem-install-mode-test").toFile()
        try {
            val homeDir = File(tempRoot, "home").apply { mkdirs() }
            val usrDir = File(tempRoot, "usr").apply { mkdirs() }
            val existingUserFile = File(homeDir, ".bashrc").apply { writeText("user config") }
            val missingUserFile = File(homeDir, ".profile")
            val existingUsrFile = File(usrDir, "bin/bash").apply {
                parentFile?.mkdirs()
                writeText("bin")
            }

            assertTrue(LocalEnvironmentManager.shouldSkipExistingHomeEntry(InstallMode.REPAIR_KEEP_HOME, existingUserFile, homeDir))
            assertFalse(LocalEnvironmentManager.shouldSkipExistingHomeEntry(InstallMode.REPAIR_KEEP_HOME, missingUserFile, homeDir))
            assertFalse(LocalEnvironmentManager.shouldSkipExistingHomeEntry(InstallMode.REPAIR_KEEP_HOME, existingUsrFile, homeDir))

            assertFalse(LocalEnvironmentManager.shouldSkipExistingHomeEntry(InstallMode.FRESH_INSTALL, existingUserFile, homeDir))
            assertFalse(LocalEnvironmentManager.shouldSkipExistingHomeEntry(InstallMode.RESTORE_FULL_BACKUP, existingUserFile, homeDir))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun stagedPrefixSwapAndRollbackRestorePreviousTools() {
        val tempRoot = Files.createTempDirectory("antigem-staged-swap-test").toFile()
        try {
            val prefixDir = File(tempRoot, "usr")
            val stagingDir = File(tempRoot, "usr.staging")
            val backupDir = File(tempRoot, "usr.rollback")

            File(prefixDir, "bin").mkdirs()
            File(prefixDir, "bin/bash").writeText("old-working-bash")
            File(prefixDir, "bin/user-tool").writeText("installed-user-tool")

            File(stagingDir, "bin").mkdirs()
            File(stagingDir, "bin/bash").writeText("new-staged-bash")

            assertTrue(LocalEnvironmentManager.hasUsableShellBinary(stagingDir))
            assertTrue(LocalEnvironmentManager.swapStagedPrefixIntoPlace(prefixDir, stagingDir, backupDir))
            assertEquals("new-staged-bash", File(prefixDir, "bin/bash").readText())
            assertFalse(stagingDir.exists())
            assertTrue(File(backupDir, "bin/user-tool").exists())

            // Simulate post-swap verification failure: rollback restores previous usr/ completely
            assertTrue(LocalEnvironmentManager.rollbackPrefixSwap(prefixDir, backupDir))
            assertEquals("old-working-bash", File(prefixDir, "bin/bash").readText())
            assertEquals("installed-user-tool", File(prefixDir, "bin/user-tool").readText())
            assertFalse(backupDir.exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun stagedSwapRefusesToOverwritePendingRollback() {
        val root = Files.createTempDirectory("agclio-pending-rollback").toFile()
        try {
            val prefix = File(root, "usr").apply { mkdir() }
            val staging = File(root, "usr.staging").apply { mkdir() }
            val rollback = File(root, "usr.rollback").apply { mkdir() }
            File(prefix, "current").writeText("current")
            File(staging, "candidate").writeText("candidate")
            File(rollback, "previous").writeText("previous")
            assertFalse(LocalEnvironmentManager.swapStagedPrefixIntoPlace(prefix, staging, rollback))
            assertEquals("current", File(prefix, "current").readText())
            assertEquals("candidate", File(staging, "candidate").readText())
            assertEquals("previous", File(rollback, "previous").readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun verifiesFileSha256() {
        val tempFile = Files.createTempFile("antigem-sha-test", ".bin").toFile()
        try {
            tempFile.writeText("hello-antigem")
            val digest = LocalEnvironmentManager.computeFileSha256(tempFile)
            assertTrue(LocalEnvironmentManager.verifyFileSha256(tempFile, digest))
            assertFalse(LocalEnvironmentManager.verifyFileSha256(tempFile, "0".repeat(64)))
            assertFalse(LocalEnvironmentManager.verifyFileSha256(tempFile, ""))
        } finally {
            tempFile.delete()
        }
    }
}
