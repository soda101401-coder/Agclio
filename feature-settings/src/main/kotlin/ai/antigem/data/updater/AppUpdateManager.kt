package ai.antigem.data.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

private const val TAG = "AppUpdateManager"
private const val FORK_REPO = "Soda14615/Agclio"
private const val DEFAULT_VERSION_URL = "https://raw.githubusercontent.com/$FORK_REPO/main/version.json"
private const val FORK_RELEASES_API_BASE = "https://api.github.com/repos/$FORK_REPO/releases"
private const val FORK_RELEASES_PER_PAGE = 100
private const val FORK_RELEASES_MAX_PAGES = 5
private const val FORK_RELEASE_TAG_API = "https://api.github.com/repos/$FORK_REPO/releases/tags"
private const val FORK_DOWNLOAD_PREFIX = "https://github.com/$FORK_REPO/releases/download/"

data class AppUpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val currentVersionCode: Int,
    val currentVersionName: String,
    val packageName: String,
    val downloadUrl: String,
    val changelog: List<String>,
    val isCritical: Boolean = false
)

sealed class DownloadState {
    object Idle : DownloadState()
    data class Downloading(val progress: Float, val downloadedBytes: Long, val totalBytes: Long) : DownloadState()
    data class Completed(val file: File) : DownloadState()
    data class Error(val message: String) : DownloadState()
}

class AppUpdateManager(private val context: Context) {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()


    /**
     * Checks if a new version is available by fetching centralized version.json from GitHub.
     */
    suspend fun checkForUpdates(
        versionJsonUrl: String = DEFAULT_VERSION_URL,
        forceCheck: Boolean = false
    ): Result<AppUpdateInfo?> = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(versionJsonUrl)
                .header("User-Agent", "Agclio-Updater/${ai.antigem.data.preferences.AppBuildConfig.versionName}")
                .header("Cache-Control", "no-cache")
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                val errorMsg = when (response.code) {
                    404 -> "Agclio update source is unavailable (HTTP 404). The repository may be private or not yet published."
                    403 -> "GitHub rate limit exceeded or access forbidden (HTTP 403)."
                    else -> "Failed to fetch version info: HTTP ${response.code} (${response.message})"
                }
                return@withContext Result.failure(Exception(errorMsg))
            }

            val rawJson = response.body?.string() ?: return@withContext Result.failure(Exception("Empty version response from server"))

            val json = JSONObject(rawJson)
            val remoteVersionCode = json.optInt("version_code", 0)
            val remoteVersionName = json.optString("version_name", "1.0.0")
            val releaseTag = json.optString("release_tag", "").trim()
            val minSupportedCode = json.optInt("min_supported_version_code", 0)
            val changelog = when (val raw = json.opt("changelog")) {
                is org.json.JSONArray -> (0 until raw.length()).map { raw.optString(it) }
                is String -> listOf(raw)
                else -> listOf("General improvements and bug fixes.")
            }
            val isCritical = json.optBoolean("is_critical", false) || (ai.antigem.data.preferences.AppBuildConfig.versionCode < minSupportedCode)

            if (remoteVersionCode <= 0) {
                return@withContext Result.failure(IllegalStateException("Invalid Agclio version metadata"))
            }
            if (remoteVersionCode <= ai.antigem.data.preferences.AppBuildConfig.versionCode) {
                return@withContext Result.success(null)
            }

            // Resolve only APK releases from our own fork (tag v<version>-zh-cn.<n>), ignoring independent
            // runtime releases (runtime-*) even when a runtime release is published later or marked Latest.
            val downloadUrl = apkUrl(
                versionName = remoteVersionName,
                suffix = ai.antigem.data.preferences.AppBuildConfig.apkSuffix,
                preferredTag = releaseTag,
                expectedVersionCode = remoteVersionCode.takeIf { it > 0 }
            )

            if (remoteVersionCode > ai.antigem.data.preferences.AppBuildConfig.versionCode && downloadUrl.isNotBlank()) {
                // Verify that the APK asset is actually published and downloadable on GitHub
                if (!isPublished(downloadUrl)) {
                    // Release is not yet fully published or APK is still building on CI
                    return@withContext Result.failure(IllegalStateException("Agclio APK is not downloadable yet"))
                }

                Result.success(
                    AppUpdateInfo(
                        versionCode = remoteVersionCode,
                        versionName = remoteVersionName,
                        currentVersionCode = ai.antigem.data.preferences.AppBuildConfig.versionCode,
                        currentVersionName = ai.antigem.data.preferences.AppBuildConfig.versionName,
                        packageName = context.packageName,
                        downloadUrl = downloadUrl,
                        changelog = changelog,
                        isCritical = isCritical
                    )
                )
            } else {
                Result.failure(IllegalStateException("Agclio APK for the published version is not available yet"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to check for updates: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Resolve only APK assets published by our own fork (`Soda14615/Agclio`), never the original `ai.antigem`
     * package and never independent runtime releases (`runtime-*`).
     *
     * When [preferredTag] is provided in `version.json`, lookup is strictly scoped to that exact tag so an
     * unpublished newer revision never silently falls back to downloading an older revision of the same versionName.
     * When [preferredTag] is absent (legacy `version.json`), pages through releases (up to 500) and picks the
     * highest numeric `v<versionName>-zh-cn.<rev>` revision that matches [expectedVersionCode] (if stated in notes).
     */
    private fun apkUrl(
        versionName: String,
        suffix: String,
        preferredTag: String = "",
        expectedVersionCode: Int? = null
    ): String = runCatching {
        if (preferredTag.isNotBlank()) {
            if (!isValidApkReleaseTag(preferredTag, versionName)) return@runCatching ""
            val tagRequest = Request.Builder()
                .url("$FORK_RELEASE_TAG_API/$preferredTag")
                .header("User-Agent", "AntiGem-CN-Updater/${ai.antigem.data.preferences.AppBuildConfig.versionName}")
                .build()
            return@runCatching httpClient.newCall(tagRequest).execute().use { response ->
                if (!response.isSuccessful) "" else selectApkDownloadUrlFromReleaseJson(
                    rawReleaseJson = response.body?.string().orEmpty(),
                    versionName = versionName,
                    suffix = suffix,
                    expectedVersionCode = expectedVersionCode
                )
            }
        }

        val candidates = mutableListOf<ApkReleaseCandidate>()
        for (page in 1..FORK_RELEASES_MAX_PAGES) {
            val request = Request.Builder()
                .url("$FORK_RELEASES_API_BASE?per_page=$FORK_RELEASES_PER_PAGE&page=$page")
                .header("User-Agent", "AntiGem-CN-Updater/${ai.antigem.data.preferences.AppBuildConfig.versionName}")
                .build()
            val pageSize = httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use -1
                val raw = response.body?.string().orEmpty()
                val arr = runCatching { Json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return@use -1
                candidates += collectApkReleaseCandidates(arr, versionName, suffix, expectedVersionCode)
                arr.size
            }
            if (pageSize < FORK_RELEASES_PER_PAGE) break
        }
        selectBestApkCandidate(candidates)?.downloadUrl.orEmpty()
    }.getOrDefault("")

    companion object {
        private val VERSION_CODE_PATTERN = Regex("""versionCode\s*[:=]?\s*(\d+)""", RegexOption.IGNORE_CASE)

        internal data class ApkReleaseCandidate(
            val tagName: String,
            val revision: Int,
            val downloadUrl: String
        )

        fun expectedApkAssetName(versionName: String, suffix: String): String = when (suffix) {
            "-chroot" -> "AntiGem-v$versionName-zh-CN-arm64-chroot.apk"
            "-x86_64" -> "AntiGem-v$versionName-zh-CN-x86_64.apk"
            else -> "AntiGem-v$versionName-zh-CN-arm64.apk"
        }

        fun parseApkReleaseRevision(tagName: String, versionName: String): Int? {
            if (versionName.isBlank()) return null
            if (tagName == "v$versionName") return 0
            val revStr = when {
                tagName.startsWith("v$versionName-agclio.") -> tagName.removePrefix("v$versionName-agclio.")
                tagName.startsWith("v$versionName-zh-cn.") -> tagName.removePrefix("v$versionName-zh-cn.")
                else -> return null
            }
            if (revStr.isEmpty() || !revStr.all { it.isDigit() }) return null
            return revStr.toIntOrNull()?.takeIf { it > 0 }
        }

        fun isValidApkReleaseTag(tagName: String, versionName: String): Boolean =
            parseApkReleaseRevision(tagName, versionName) != null

        fun extractDeclaredVersionCode(releaseBody: String): Int? =
            VERSION_CODE_PATTERN.find(releaseBody)?.groupValues?.getOrNull(1)?.toIntOrNull()

        fun selectApkDownloadUrlFromReleaseJson(
            rawReleaseJson: String,
            versionName: String,
            suffix: String,
            expectedVersionCode: Int? = null
        ): String = runCatching {
            val release = Json.parseToJsonElement(rawReleaseJson).jsonObject
            toApkCandidate(release, versionName, suffix, expectedVersionCode)?.downloadUrl.orEmpty()
        }.getOrDefault("")

        fun selectApkDownloadUrlFromReleasesJson(
            rawReleasesJson: String,
            versionName: String,
            suffix: String,
            expectedVersionCode: Int? = null
        ): String = runCatching {
            val releases = Json.parseToJsonElement(rawReleasesJson).jsonArray
            selectBestApkCandidate(collectApkReleaseCandidates(releases, versionName, suffix, expectedVersionCode))
                ?.downloadUrl.orEmpty()
        }.getOrDefault("")

        fun selectApkDownloadUrlFromReleasePages(
            rawReleasePages: List<String>,
            versionName: String,
            suffix: String,
            expectedVersionCode: Int? = null
        ): String = runCatching {
            val all = rawReleasePages.flatMap { raw ->
                val releases = Json.parseToJsonElement(raw).jsonArray
                collectApkReleaseCandidates(releases, versionName, suffix, expectedVersionCode)
            }
            selectBestApkCandidate(all)?.downloadUrl.orEmpty()
        }.getOrDefault("")

        private fun toApkCandidate(
            release: JsonObject,
            versionName: String,
            suffix: String,
            expectedVersionCode: Int?
        ): ApkReleaseCandidate? {
            if (release["draft"]?.jsonPrimitive?.booleanOrNull == true) return null
            if (release["prerelease"]?.jsonPrimitive?.booleanOrNull == true) return null
            val tag = release["tag_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val revision = parseApkReleaseRevision(tag, versionName) ?: return null
            if (expectedVersionCode != null && expectedVersionCode > 0) {
                val body = release["body"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val declaredCode = extractDeclaredVersionCode(body)
                if (declaredCode != null && declaredCode != expectedVersionCode) return null
            }
            val expectedName = expectedApkAssetName(versionName, suffix)
            val assets = (release["assets"] as? JsonArray) ?: return null
            val url = assets.asSequence()
                .mapNotNull { it as? JsonObject }
                .firstOrNull { it["name"]?.jsonPrimitive?.contentOrNull == expectedName }
                ?.get("browser_download_url")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith(FORK_DOWNLOAD_PREFIX) }
                ?: return null
            return ApkReleaseCandidate(tagName = tag, revision = revision, downloadUrl = url)
        }

        private fun collectApkReleaseCandidates(
            releases: JsonArray,
            versionName: String,
            suffix: String,
            expectedVersionCode: Int?
        ): List<ApkReleaseCandidate> = releases.mapNotNull { item ->
            (item as? JsonObject)?.let { toApkCandidate(it, versionName, suffix, expectedVersionCode) }
        }

        private fun selectBestApkCandidate(candidates: List<ApkReleaseCandidate>): ApkReleaseCandidate? =
            candidates.maxByOrNull { it.revision }
    }

    /** Whether the release file is on GitHub (a release is published before CI has uploaded its APKs). */
    private fun isPublished(url: String): Boolean = try {
        val probe = Request.Builder()
            .url(url)
            .head()
            .header("User-Agent", "antiGem-Updater/${ai.antigem.data.preferences.AppBuildConfig.versionName}")
            .build()
        httpClient.newCall(probe).execute().use { it.isSuccessful || it.isRedirect }
    } catch (_: Exception) {
        false
    }

    /**
     * The chroot build (AntiGem-v<version>-chroot.apk) for an install of the normal build, which has no Ubuntu chroot:
     * of the newest release when it has one, else of this app's version. Same app and signing key, so it installs over
     * this one and keeps all data.
     */
    suspend fun findChrootBuild(versionJsonUrl: String = DEFAULT_VERSION_URL): Result<String> = withContext(Dispatchers.IO) {
        try {
            val latest = runCatching {
                val request = Request.Builder()
                    .url(versionJsonUrl)
                    .header("User-Agent", "antiGem-Updater/${ai.antigem.data.preferences.AppBuildConfig.versionName}")
                    .header("Cache-Control", "no-cache")
                    .build()
                httpClient.newCall(request).execute().use { r ->
                    if (!r.isSuccessful) null else JSONObject(r.body?.string().orEmpty()).let { json ->
                        Triple(
                            json.optInt("version_code", 0),
                            json.optString("version_name", ""),
                            json.optString("release_tag", "").trim()
                        )
                    }
                }
            }.getOrNull()
            val candidates = buildList {
                if (latest != null && latest.first >= ai.antigem.data.preferences.AppBuildConfig.versionCode && latest.second.isNotBlank()) {
                    add(Triple(latest.second, latest.third, latest.first.takeIf { it > 0 }))
                }
                add(Triple(ai.antigem.data.preferences.AppBuildConfig.versionName, "", ai.antigem.data.preferences.AppBuildConfig.versionCode))
            }.distinctBy { it.first to it.second }
            val url = candidates
                .map { (ver, tag, code) -> apkUrl(ver, "-chroot", preferredTag = tag, expectedVersionCode = code) }
                .firstOrNull { it.isNotBlank() && isPublished(it) }
            if (url != null) Result.success(url)
            else Result.failure(Exception("The chroot build of Agclio ${candidates.first().first} is not on GitHub yet. Try again later, or open the releases page."))
        } catch (e: Exception) {
            Log.e(TAG, "Chroot build lookup failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Downloads the APK file to cache directory with live progress updates.
     */
    suspend fun downloadApk(
        downloadUrl: String,
        onProgress: (Float, Long, Long) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(downloadUrl)
                .header("User-Agent", "antiGem-Updater/${ai.antigem.data.preferences.AppBuildConfig.versionName}")
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                return@withContext Result.failure(Exception("Download failed: HTTP ${response.code}"))
            }

            val body = response.body ?: return@withContext Result.failure(Exception("Empty download body"))
            val totalBytes = body.contentLength()

            val targetDir = context.externalCacheDir ?: context.cacheDir
            val targetFile = File(targetDir, "antiGem_update_${System.currentTimeMillis()}.apk")

            body.byteStream().use { input ->
                targetFile.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var bytesRead: Int
                    var downloadedBytes = 0L

                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        downloadedBytes += bytesRead

                        val progress = if (totalBytes > 0) {
                            (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        withContext(Dispatchers.Main) {
                            onProgress(progress, downloadedBytes, totalBytes)
                        }
                    }
                    output.flush()
                }
            }

            Result.success(targetFile)
        } catch (e: Exception) {
            Log.e(TAG, "Download APK error: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Launches the system Package Installer using FileProvider.
     */
    fun installApk(apkFile: File): Boolean = requestApkInstall(apkFile) == ApkInstallRequest.LAUNCHED

    internal enum class ApkInstallRequest { LAUNCHED, PERMISSION_REQUIRED, FAILED }

    internal fun requestApkInstall(apkFile: File): ApkInstallRequest {
        return try {
            val authority = "${context.packageName}.fileprovider"
            val apkUri = FileProvider.getUriForFile(context, authority, apkFile)

            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            // Android 8.0+ Unknown sources permission check
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (!context.packageManager.canRequestPackageInstalls()) {
                    val manageIntent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                        data = Uri.parse("package:${context.packageName}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(manageIntent)
                    return ApkInstallRequest.PERMISSION_REQUIRED
                }
            }

            context.startActivity(intent)
            ApkInstallRequest.LAUNCHED
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch package installer: ${e.message}", e)
            ApkInstallRequest.FAILED
        }
    }
}
