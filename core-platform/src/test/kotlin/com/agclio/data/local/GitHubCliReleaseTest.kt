package com.agclio.data.local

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
}
