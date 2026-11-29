package ai.antigem.data.local

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject

/** Publishes verified Codex releases into the same store used by the existing CLI bindings. */
internal object CodexComponentInstaller {
    private const val ASSET = "codex-aarch64-unknown-linux-musl"
    private const val MAX_BYTES = 512L * 1024 * 1024
    private val http = OkHttpClient.Builder().build()

    fun activeBinary(context: Context): File? = runCatching {
        val store = File(context.filesDir.canonicalFile, "components/codex/linux-arm64")
        val version = File(store, "active").readText().trim()
        require(version.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+")))
        val release = File(store, version)
        val marker = File(release, ".agclio-source-sha256")
        require(marker.canonicalFile == marker.absoluteFile && marker.length() in 64L..65L &&
            marker.readText().trim().matches(Regex("[0-9a-f]{64}")))
        File(release, "codex").also(::checkStaticArm64)
    }.getOrNull()

    suspend fun install(context: Context, progress: (String) -> Unit): String {
        val release = http.newCall(Request.Builder()
            .url("https://api.github.com/repos/openai/codex/releases/latest")
            .header("Accept", "application/vnd.github+json").build()).execute().use { response ->
            check(response.isSuccessful) { "Codex release HTTP ${response.code}" }
            val metadata = checkNotNull(response.body).byteStream().readNBytes(4 * 1024 * 1024 + 1)
            require(metadata.size <= 4 * 1024 * 1024) { "Codex release metadata is too large" }
            JSONObject(metadata.decodeToString())
        }
        val tag = release.getString("tag_name")
        require(tag.matches(Regex("rust-v[0-9]+\\.[0-9]+\\.[0-9]+"))) { "Unexpected Codex release tag" }
        val assets = release.getJSONArray("assets")
        val asset = (0 until assets.length()).map(assets::getJSONObject)
            .single { it.optString("name") == "$ASSET.tar.gz" }
        val url = "https://github.com/openai/codex/releases/download/$tag/$ASSET.tar.gz"
        require(asset.getString("browser_download_url") == url)
        val digest = asset.getString("digest")
        val size = asset.getLong("size")
        require(size in 1..MAX_BYTES && LinuxEnvironmentManager.validDigest(digest))

        val store = File(context.filesDir.canonicalFile, "components/codex/linux-arm64").absoluteFile
        check(store.mkdirs() || store.isDirectory)
        check(store.canonicalFile == store) { "Invalid Codex component store" }
        val version = tag.removePrefix("rust-v")
        val dest = File(store, version)
        val marker = ".agclio-source-sha256"
        if (!dest.exists()) {
            val stage = Files.createTempDirectory(store.toPath(), ".codex-stage-").toFile()
            val archive = File.createTempFile("codex-release-", ".tar.gz", context.cacheDir)
            try {
                LinuxEnvironmentManager.downloadVerified(url, null, digest, size, archive) {
                    progress("Codex $version · $it%")
                }
                val bin = File(stage, "codex")
                extractBinary(archive, bin)
                check(bin.setExecutable(true, true))
                checkStaticArm64(bin)
                File(stage, marker).writeText(digest.removePrefix("sha256:") + "\n")
                Files.move(stage.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } finally {
                archive.delete()
                stage.deleteRecursively()
            }
        }
        require(dest.canonicalFile == dest && File(dest, marker).let {
            it.canonicalFile == it.absoluteFile && it.length() in 64L..65L &&
                it.readText().trim() == digest.removePrefix("sha256:")
        })
        checkStaticArm64(File(dest, "codex"))
        val index = Files.createTempFile(store.toPath(), ".active-", ".tmp")
        try {
            Files.writeString(index, "$version\n")
            Files.move(index, File(store, "active").toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(index)
        }
        return version
    }

    private fun checkStaticArm64(file: File) {
        val elf = RuntimeElf.read(file)
        require(file.canonicalFile == file.absoluteFile && file.canExecute() &&
            elf?.abi == "arm64-v8a" && elf.interpreter == null) { "Codex release is not a static ARM64 executable" }
    }

    private suspend fun extractBinary(archive: File, binary: File) {
        TarArchiveInputStream(GZIPInputStream(archive.inputStream().buffered())).use { tar ->
            while (true) {
                val entry = tar.nextTarEntry ?: break
                val name = LinuxEnvironmentManager.archivePath(entry.name)
                if (name.substringAfterLast('/') !in setOf("codex", ASSET)) continue
                require(entry.isFile && !entry.isSparse && entry.size in 1..MAX_BYTES && !binary.exists()) { "Invalid Codex archive entry" }
                binary.outputStream().buffered().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = tar.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                    }
                }
                require(binary.length() == entry.size)
                break
            }
        }
        check(binary.isFile) { "Codex executable not found in release" }
    }
}
