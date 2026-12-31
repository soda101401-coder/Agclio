package com.agclio.data.local

import org.json.JSONObject

/** Select the actual uploaded ARM64 archive from GitHub's official release response. */
internal data class GitHubCliRelease(
    val tag: String,
    val version: String,
    val archiveName: String,
    val archiveUrl: String,
    val archiveDigest: String?,
    val checksumsUrl: String?,
) {
    val binaryEntry: String get() = "gh_${version}_linux_arm64/bin/gh"

    fun expectedSha256(fetchChecksums: (String) -> String): String {
        archiveDigest?.let { return it }
        val url = checkNotNull(checksumsUrl) { "GitHub CLI 官方发布缺少 $archiveName 的 SHA-256 校验值" }
        return fetchChecksums(url).lineSequence()
            .map { it.trim().split(Regex("\\s+")) }
            .firstOrNull { it.size >= 2 && it[1] == archiveName }
            ?.get(0)?.lowercase()?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }
            ?: error("未在官方校验清单中找到 $archiveName")
    }

    companion object {
        fun parse(body: String): GitHubCliRelease {
            val release = JSONObject(body)
            val tag = release.optString("tag_name").trim()
            check(tag.matches(Regex("v\\d+\\.\\d+\\.\\d+"))) { "无法解析 GitHub CLI 版本号：$tag" }
            val version = tag.removePrefix("v")
            val archiveName = "gh_${version}_linux_arm64.tar.gz"
            val assets = release.optJSONArray("assets") ?: error("GitHub CLI 官方发布缺少资产清单")
            fun asset(name: String): JSONObject? = (0 until assets.length()).asSequence()
                .mapNotNull(assets::optJSONObject).firstOrNull { it.optString("name") == name }
            val archive = checkNotNull(asset(archiveName)) { "GitHub CLI 官方发布未包含 $archiveName" }
            val url = archive.optString("browser_download_url").takeIf { it.isNotBlank() }
                ?: error("GitHub CLI 官方发布缺少 $archiveName 下载地址")
            val digest = archive.optString("digest", "").takeIf { it.startsWith("sha256:") }
                ?.removePrefix("sha256:")?.lowercase()?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }
            val checksums = asset("gh_${version}_checksums.txt")?.optString("browser_download_url")?.takeIf { it.isNotBlank() }
            return GitHubCliRelease(tag, version, archiveName, url, digest, checksums)
        }
    }
}


/** The settings install action is missing-only, not a package version update. */
internal suspend fun reuseOrInstallGitHubCli(
    verify: suspend () -> LocalCommandResult?,
    install: suspend () -> String,
): String {
    val receipt = verify()
    if (receipt?.exitCode == 0) {
        val versionLine = receipt.output.lineSequence().map { it.trim() }.firstOrNull {
            it.matches(Regex("""^gh version v?\d+\.\d+\.\d+(?:[-+][\w.+-]+)?(?: \(.+\))?$"""))
        }
        if (versionLine != null) return versionLine
    }
    return install()
}
