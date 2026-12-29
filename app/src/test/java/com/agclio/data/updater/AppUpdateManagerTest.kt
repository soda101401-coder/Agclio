package com.agclio.data.updater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateManagerTest {

    @Test
    fun selectsHighestRevisionAcrossPagesAndIgnoresRuntimeReleases() {
        val page1 = """
            [
              {
                "tag_name": "runtime-2026.11.22-arm64",
                "draft": false,
                "prerelease": false,
                "assets": [
                  {
                    "name": "bootrapz_android17_arm64_2026-11-22.zip",
                    "browser_download_url": "https://github.com/soda101401-coder/Agclio/releases/download/runtime-2026.11.22-arm64/bootrapz_android17_arm64_2026-11-22.zip"
                  }
                ]
              },
              {
                "tag_name": "v2.0.2-zh-cn.10",
                "draft": true,
                "prerelease": false,
                "assets": [
                  {
                    "name": "Agclio-v2.0.2-zh-CN-arm64.apk",
                    "browser_download_url": "https://github.com/soda101401-coder/Agclio/releases/download/v2.0.2-zh-cn.10/Agclio-v2.0.2-zh-CN-arm64.apk"
                  }
                ]
              },
              {
                "tag_name": "v2.0.2-zh-cn.2",
                "draft": false,
                "prerelease": false,
                "assets": [
                  {
                    "name": "Agclio-v2.0.2-zh-CN-arm64.apk",
                    "browser_download_url": "https://github.com/soda101401-coder/Agclio/releases/download/v2.0.2-zh-cn.2/Agclio-v2.0.2-zh-CN-arm64.apk"
                  }
                ]
              }
            ]
        """.trimIndent()

        val page2 = """
            [
              {
                "tag_name": "v2.0.2-zh-cn.3",
                "draft": false,
                "prerelease": false,
                "body": "Agclio v2.0.2 简体中文整合版（versionCode 136）",
                "assets": [
                  {
                    "name": "Agclio-v2.0.2-zh-CN-arm64.apk",
                    "browser_download_url": "https://github.com/soda101401-coder/Agclio/releases/download/v2.0.2-zh-cn.3/Agclio-v2.0.2-zh-CN-arm64.apk"
                  }
                ]
              }
            ]
        """.trimIndent()

        val url = AppUpdateManager.selectApkDownloadUrlFromReleasePages(
            rawReleasePages = listOf(page1, page2),
            versionName = "2.0.2",
            suffix = "",
            expectedVersionCode = 136
        )
        assertEquals(
            "https://github.com/soda101401-coder/Agclio/releases/download/v2.0.2-zh-cn.3/Agclio-v2.0.2-zh-CN-arm64.apk",
            url
        )
    }

    @Test
    fun rejectsSameVersionNameReleaseWithDifferentDeclaredVersionCode() {
        val olderRelease = """
            [
              {
                "tag_name": "v2.0.2-zh-cn.3",
                "draft": false,
                "prerelease": false,
                "body": "Agclio v2.0.2（versionCode 136）",
                "assets": [
                  {
                    "name": "Agclio-v2.0.2-zh-CN-arm64.apk",
                    "browser_download_url": "https://github.com/soda101401-coder/Agclio/releases/download/v2.0.2-zh-cn.3/Agclio-v2.0.2-zh-CN-arm64.apk"
                  }
                ]
              }
            ]
        """.trimIndent()

        // Seeking versionCode 137 must NOT mistakenly pick the older v2.0.2-zh-cn.3 (versionCode 136) APK
        val mismatched = AppUpdateManager.selectApkDownloadUrlFromReleasesJson(
            rawReleasesJson = olderRelease,
            versionName = "2.0.2",
            suffix = "",
            expectedVersionCode = 137
        )
        assertEquals("", mismatched)

        // Seeking versionCode 136 matches cleanly
        val matched = AppUpdateManager.selectApkDownloadUrlFromReleasesJson(
            rawReleasesJson = olderRelease,
            versionName = "2.0.2",
            suffix = "",
            expectedVersionCode = 136
        )
        assertEquals(
            "https://github.com/soda101401-coder/Agclio/releases/download/v2.0.2-zh-cn.3/Agclio-v2.0.2-zh-CN-arm64.apk",
            matched
        )
    }

    @Test
    fun rejectsLegacyAssetNameEvenOnCurrentFork() {
        val release = """
            {"tag_name":"v2.0.2-zh-cn.3","draft":false,"prerelease":false,
             "assets":[{"name":"AntiGem-v2.0.2-zh-CN-arm64.apk",
             "browser_download_url":"https://github.com/soda101401-coder/Agclio/releases/download/v2.0.2-zh-cn.3/AntiGem-v2.0.2-zh-CN-arm64.apk"}]}
        """.trimIndent()
        assertEquals("", AppUpdateManager.selectApkDownloadUrlFromReleaseJson(release, "2.0.2", ""))
    }

    @Test
    fun rejectsUpstreamDownloadUrls() {
        val releaseJson = """
            {
              "tag_name": "v2.0.2-zh-cn.3",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "name": "Agclio-v2.0.2-zh-CN-arm64.apk",
                  "browser_download_url": "https://github.com/Santoshkurmi/antigem/releases/download/v2.0.2/Agclio-v2.0.2.apk"
                }
              ]
            }
        """.trimIndent()

        val url = AppUpdateManager.selectApkDownloadUrlFromReleaseJson(releaseJson, "2.0.2", "")
        assertEquals("", url)
    }

    @Test
    fun validatesApkReleaseTagsRevisionsAndAssetNames() {
        assertTrue(AppUpdateManager.isValidApkReleaseTag("v2.0.2-zh-cn.3", "2.0.2"))
        assertTrue(AppUpdateManager.isValidApkReleaseTag("v2.0.2-agclio.1", "2.0.2"))
        assertTrue(AppUpdateManager.isValidApkReleaseTag("v2.0.2", "2.0.2"))
        assertEquals(0, AppUpdateManager.parseApkReleaseRevision("v2.0.2", "2.0.2"))
        assertEquals(5, AppUpdateManager.parseApkReleaseRevision("v2.0.2-agclio.5", "2.0.2"))
        assertEquals(12, AppUpdateManager.parseApkReleaseRevision("v2.0.2-zh-cn.12", "2.0.2"))
        assertNull(AppUpdateManager.parseApkReleaseRevision("v2.0.2-zh-cn.0", "2.0.2"))
        assertNull(AppUpdateManager.parseApkReleaseRevision("v2.0.2-agclio.0", "2.0.2"))
        assertNull(AppUpdateManager.parseApkReleaseRevision("v2.0.2-zh-cn.3-beta", "2.0.2"))
        assertFalse(AppUpdateManager.isValidApkReleaseTag("runtime-2026.11.22-arm64", "2.0.2"))
        assertFalse(AppUpdateManager.isValidApkReleaseTag("v2.0.3", "2.0.2"))

        assertEquals(136, AppUpdateManager.extractDeclaredVersionCode("Agclio（versionCode 136）"))
        assertNull(AppUpdateManager.extractDeclaredVersionCode("Release notes without code"))

        assertEquals("Agclio-v2.0.2-zh-CN-arm64.apk", AppUpdateManager.expectedApkAssetName("2.0.2", ""))
        assertEquals("Agclio-v2.0.2-zh-CN-arm64-chroot.apk", AppUpdateManager.expectedApkAssetName("2.0.2", "-chroot"))
        assertEquals("Agclio-v2.0.2-zh-CN-x86_64.apk", AppUpdateManager.expectedApkAssetName("2.0.2", "-x86_64"))
    }
}
