package com.agclio.data.local

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class GitHubCliReleaseTest {
    private val checksum = "46bb1b078dc84ce817b6a14dc1eeb3e1d7c7e6c16f61a84b73ed8a2f4466df02"
    private val archiveUrl = "https://github.com/cli/cli/releases/download/v2.108.0/gh_2.108.0_linux_arm64.tar.gz"
    private val checksumUrl = "https://github.com/cli/cli/releases/download/v2.108.0/gh_2.108.0_checksums.txt"

    private fun release(digest: String = "sha256:$checksum", assetUrl: String = archiveUrl) = """
        {"tag_name":"v2.108.0","assets":[
          {"name":"gh_2.108.0_linux_arm64.deb","browser_download_url":"https://github.com/cli/cli/releases/download/v2.108.0/gh_2.108.0_linux_arm64.deb"},
          {"name":"gh_2.108.0_linux_arm64.tar.gz","browser_download_url":"$assetUrl","digest":"$digest"},
          {"name":"gh_2.108.0_checksums.txt","browser_download_url":"$checksumUrl"}
        ]}
    """.trimIndent()

    @Test fun officialArm64ArchiveUsesApiDigestWithoutExtraDownload() {
        val asset = GitHubCliRelease.parse(release())
        assertEquals(archiveUrl, asset.archiveUrl)
        assertEquals("gh_2.108.0_linux_arm64/bin/gh", asset.binaryEntry)
        assertEquals(checksum, asset.expectedSha256 { error("API digest already exists") })
    }

    @Test fun publishedAssetUrlInsteadOfReconstructedUrlIsUsed() {
        val explicit = "$archiveUrl?download=1"
        assertEquals(explicit, GitHubCliRelease.parse(release(assetUrl = explicit)).archiveUrl)
    }

    @Test fun absentDigestUsesExistingPublishedChecksumAsset() {
        val asset = GitHubCliRelease.parse(release(digest = ""))
        assertEquals(checksum, asset.expectedSha256 { actualUrl ->
            assertEquals(checksumUrl, actualUrl)
            "$checksum  gh_2.108.0_linux_arm64.tar.gz\n"
        })
    }

    @Test fun missingArm64ArchiveAndMissingChecksumAreExplicitFailures() {
        assertTrue(runCatching { GitHubCliRelease.parse(release().replace("gh_2.108.0_linux_arm64.tar.gz", "gh_2.108.0_linux_amd64.tar.gz")) }.isFailure)
        assertTrue(runCatching { GitHubCliRelease.parse(release(digest = "")).expectedSha256 { "wrong asset" } }.isFailure)
    }

    @Test fun verifiedExistingGitHubCliSkipsInstaller() = runBlocking {
        val receipt = "gh version 2.108.0 (2026-12-31)\nhttps://github.com/cli/cli/releases/tag/v2.108.0"
        val outcome = reuseOrInstallGitHubCli(
            verify = { LocalCommandResult(0, receipt, 1) },
            install = { error("existing CLI must not be downloaded again") },
        )
        assertEquals("gh version 2.108.0 (2026-12-31)", outcome)
    }

    @Test fun failedOrUnrecognizedVersionRunsExistingInstaller() = runBlocking {
        val failures = listOf(null, LocalCommandResult(127, "", 1),
            LocalCommandResult(1, "gh version 2.108.0", 1),
            LocalCommandResult(0, "unrelated gh version 2.108.0", 1),
            LocalCommandResult(0, "gh version unknown", 1))
        for (probe in failures) {
            var installs = 0
            val result = reuseOrInstallGitHubCli(verify = { probe }, install = { installs++; "installed" })
            assertEquals("installed", result)
            assertEquals(1, installs)
        }
    }
}
