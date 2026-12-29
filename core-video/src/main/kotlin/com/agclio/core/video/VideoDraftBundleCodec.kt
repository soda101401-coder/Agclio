package com.agclio.core.video

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Portable `.agclio-video.zip` project bundle codec.
 *
 * Rewrites device-local `content://` and `file://` media references into relative
 * `agclio-bundle://media/<key><ext>` placeholders when packing, and materializes bundled media
 * inside `filesDir/video_imports/cloud_media/<planId>/` when unpacking so restored projects
 * immediately satisfy [VideoSourceAccess.authorized] across device migrations.
 */
object VideoDraftBundleCodec {
    private const val BUNDLE_URI_PREFIX = "agclio-bundle://"
    private const val MANIFEST_ENTRY = "manifest.json"
    private const val RECORD_ENTRY = "record.json"
    private const val MAX_PACK_MEDIA_BYTES = 1_536L * 1024L * 1024L // 1.5 GB total archive safety cap
    private const val MAX_UNPACK_BYTES = 2_048L * 1024L * 1024L // 2 GB zip-bomb safety cap
    private const val MAX_LIGHT_ASSET_BYTES = 32L * 1024L * 1024L // auto-bundle <=32MB audio/images/stickers in light mode

    data class PackResult(
        val archiveFile: File,
        val planId: String,
        val title: String,
        val mode: String,
        val bundledMediaCount: Int,
        val skippedMediaCount: Int,
        val archiveSizeBytes: Long,
    )

    data class UnpackResult(
        val planId: String,
        val title: String,
        val mode: String,
        val recordJson: String,
        val restoredMediaCount: Int,
        val missingPrimarySource: Boolean,
    )

    /**
     * Packs a Rust `/api/video/sessions/{planId}/bundle` JSON response into [outputZip].
     *
     * - Light mode (`includePrimaryVideo = false`): bundles full versioned `EditPlan` history,
     *   transcripts, 3x3 contact sheets, voiceovers, custom audio/images/stickers (<=32 MB each),
     *   while recording primary video metadata for cross-device relinking.
     * - Full mode (`includePrimaryVideo = true`): also bundles primary & B-roll videos into the zip.
     */
    suspend fun packBundle(
        context: Context,
        bundleEnvelopeJson: String,
        outputZip: File,
        includePrimaryVideo: Boolean = false,
    ): PackResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val envelope = JSONObject(bundleEnvelopeJson)
        val record = envelope.optJSONObject("record") ?: envelope
        val planId = record.optString("planId").trim()
        require(planId.isNotEmpty()) { "工程数据缺少 planId" }

        val title = record.optString("title").trim().ifEmpty {
            record.optJSONObject("probe")?.optString("fileName").orEmpty().ifBlank { planId }
        }
        val mode = if (includePrimaryVideo) "full" else "light"

        // Deduplicate by original URI string -> bundle entry path (e.g. "media/primary_ab12cd34.mp4").
        val uriToBundleEntry = LinkedHashMap<String, String>()
        val entriesToPack = ArrayList<Pair<String, String>>() // (entryPath, rawUri)
        var totalPlannedBytes = 0L
        var skippedMediaCount = 0

        fun maybeRegisterMedia(rawUri: String?, assetHint: String, isPrimaryOrLargeVideo: Boolean) {
            val clean = rawUri?.trim().orEmpty()
            if (clean.isEmpty() || clean.startsWith(BUNDLE_URI_PREFIX)) return
            if (VideoSfxLibrary.isBuiltinSfxId(assetHint)) return
            if (uriToBundleEntry.containsKey(clean)) return

            if (!includePrimaryVideo && isPrimaryOrLargeVideo) {
                skippedMediaCount += 1
                return
            }

            val size = measureUriSize(appContext, clean)
            if (size <= 0L) {
                skippedMediaCount += 1
                return
            }
            if (!includePrimaryVideo && size > MAX_LIGHT_ASSET_BYTES) {
                skippedMediaCount += 1
                return
            }
            if (totalPlannedBytes + size > MAX_PACK_MEDIA_BYTES) {
                skippedMediaCount += 1
                return
            }

            val ext = inferExtFromUri(clean, assetHint)
            val key = "${sanitizeKey(assetHint)}_${sha256Short(clean)}$ext"
            val entryPath = "media/$key"
            uriToBundleEntry[clean] = entryPath
            entriesToPack += entryPath to clean
            totalPlannedBytes += size
        }

        val rootProbe = record.optJSONObject("probe")
        maybeRegisterMedia(
            rawUri = rootProbe?.optString("contentUri"),
            assetHint = "primary",
            isPrimaryOrLargeVideo = true,
        )

        fun scanAssetsArray(assets: JSONArray?) {
            if (assets == null) return
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val assetId = asset.optString("assetId").ifBlank { "asset_$i" }
                val kind = asset.optString("kind").lowercase()
                val probe = asset.optJSONObject("probe")
                maybeRegisterMedia(
                    rawUri = probe?.optString("contentUri"),
                    assetHint = assetId,
                    isPrimaryOrLargeVideo = (kind == "video"),
                )
            }
        }

        scanAssetsArray(record.optJSONArray("assets"))
        val versions = record.optJSONArray("versions")
        if (versions != null) {
            for (i in 0 until versions.length()) {
                val ver = versions.optJSONObject(i) ?: continue
                maybeRegisterMedia(
                    rawUri = ver.optJSONObject("probe")?.optString("contentUri"),
                    assetHint = "primary",
                    isPrimaryOrLargeVideo = true,
                )
                scanAssetsArray(ver.optJSONArray("assets"))
            }
        }

        // Rewrite all matched contentUri fields in-place to portable relative placeholders.
        rewriteContentUris(record) { raw ->
            val mapped = uriToBundleEntry[raw]
            if (mapped != null) "$BUNDLE_URI_PREFIX$mapped" else raw
        }

        val manifest = JSONObject().apply {
            put("schemaVersion", 1)
            put("planId", planId)
            put("title", title)
            put("mode", mode)
            put("activeVersion", record.optInt("activeVersion", 1))
            put("packagedAtMs", System.currentTimeMillis())
            put("bundledMediaCount", entriesToPack.size)
            put("skippedMediaCount", skippedMediaCount)
            put("primaryFileName", rootProbe?.optString("fileName").orEmpty())
            put("primaryDurationMs", rootProbe?.optLong("durationMs", 0L) ?: 0L)
        }

        outputZip.parentFile?.mkdirs()
        val partial = File(outputZip.parentFile, "${outputZip.name}.${System.nanoTime()}.part")
        var committed = false
        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(partial))).use { zos ->
                writeTextEntry(zos, MANIFEST_ENTRY, manifest.toString())
                writeTextEntry(zos, RECORD_ENTRY, record.toString())

                val buf = ByteArray(64 * 1024)
                for ((entryPath, rawUri) in entriesToPack) {
                    currentCoroutineContext().ensureActive()
                    openUriInputStream(appContext, rawUri)?.use { input ->
                        zos.putNextEntry(ZipEntry(entryPath))
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            zos.write(buf, 0, n)
                        }
                        zos.closeEntry()
                    }
                }
            }
            if (outputZip.exists()) outputZip.delete()
            if (!partial.renameTo(outputZip)) {
                throw IOException("无法写入工程归档文件 ${outputZip.name}")
            }
            committed = true
        } finally {
            if (!committed) runCatching { partial.delete() }
        }

        PackResult(
            archiveFile = outputZip,
            planId = planId,
            title = title,
            mode = mode,
            bundledMediaCount = entriesToPack.size,
            skippedMediaCount = skippedMediaCount,
            archiveSizeBytes = outputZip.length(),
        )
    }

    /**
     * Unpacks a `.agclio-video.zip` archive safely (ZipSlip-guarded), restores bundled media
     * into `filesDir/video_imports/cloud_media/<planId>/`, and returns the rewritten `record.json`
     * ready to POST to Rust `/api/video/sessions/bundle/import`.
     */
    suspend fun unpackBundle(
        context: Context,
        archiveZip: File,
    ): UnpackResult = withContext(Dispatchers.IO) {
        require(archiveZip.isFile && archiveZip.length() > 0L) { "云端工程包为空或不存在" }
        val appContext = context.applicationContext

        var manifestJson: String? = null
        var recordJsonRaw: String? = null

        // Pass 1: read manifest & record first to validate planId before extracting media files.
        ZipInputStream(BufferedInputStream(FileInputStream(archiveZip))).use { zis ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val entry = zis.nextEntry ?: break
                when (entry.name) {
                    MANIFEST_ENTRY -> manifestJson = zis.readBoundedUtf8(1 * 1024 * 1024)
                    RECORD_ENTRY -> recordJsonRaw = zis.readBoundedUtf8(16 * 1024 * 1024)
                }
                zis.closeEntry()
            }
        }

        val rawRecord = recordJsonRaw ?: throw IOException("工程包缺少 record.json")
        val record = JSONObject(rawRecord)
        val planId = sanitizeKey(record.optString("planId")).ifEmpty {
            throw IOException("工程包缺少合法 planId")
        }
        val manifest = manifestJson?.let { runCatching { JSONObject(it) }.getOrNull() }
        val title = manifest?.optString("title")?.takeIf { it.isNotBlank() }
            ?: record.optString("title").takeIf { it.isNotBlank() }
            ?: record.optJSONObject("probe")?.optString("fileName").orEmpty().ifBlank { planId }
        val mode = manifest?.optString("mode")?.takeIf { it.isNotBlank() } ?: "light"

        val mediaRoot = File(File(File(appContext.filesDir, "video_imports"), "cloud_media"), planId)
            .apply { mkdirs() }
        val canonicalRoot = mediaRoot.canonicalFile.toPath()
        val entryToLocalUri = LinkedHashMap<String, String>()
        var totalExtracted = 0L

        // Pass 2: extract media/* entries safely with ZipSlip and size guards.
        ZipInputStream(BufferedInputStream(FileInputStream(archiveZip))).use { zis ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory && entry.name.startsWith("media/")) {
                    val relName = entry.name.removePrefix("media/")
                    if (relName.isNotEmpty() && !relName.contains("..") && !relName.startsWith('/')) {
                        val dest = File(mediaRoot, relName).canonicalFile
                        if (!dest.toPath().startsWith(canonicalRoot)) {
                            throw SecurityException("工程包包含非法路径：${entry.name}")
                        }
                        dest.parentFile?.mkdirs()
                        FileOutputStream(dest).use { out ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = zis.read(buf)
                                if (n < 0) break
                                totalExtracted += n
                                if (totalExtracted > MAX_UNPACK_BYTES) {
                                    throw IOException("工程包解压体积超出安全上限")
                                }
                                out.write(buf, 0, n)
                            }
                        }
                        entryToLocalUri[entry.name] = Uri.fromFile(dest).toString()
                    }
                }
                zis.closeEntry()
            }
        }

        // Rewrite portable `agclio-bundle://media/...` URIs back to this device's durable file:// URIs.
        rewriteContentUris(record) { raw ->
            if (raw.startsWith(BUNDLE_URI_PREFIX)) {
                val rel = raw.removePrefix(BUNDLE_URI_PREFIX)
                entryToLocalUri[rel] ?: ""
            } else {
                raw
            }
        }

        val restoredPrimaryUri = record.optJSONObject("probe")?.optString("contentUri").orEmpty()
        val missingPrimary = restoredPrimaryUri.isBlank() ||
            runCatching { VideoSourceAccess.authorized(appContext, restoredPrimaryUri) }.isFailure

        UnpackResult(
            planId = planId,
            title = title,
            mode = mode,
            recordJson = record.toString(),
            restoredMediaCount = entryToLocalUri.size,
            missingPrimarySource = missingPrimary,
        )
    }

    internal fun rewriteContentUris(record: JSONObject, transform: (String) -> String) {
        fun rewriteProbe(probe: JSONObject?) {
            if (probe == null || !probe.has("contentUri") || probe.isNull("contentUri")) return
            val raw = probe.optString("contentUri")
            if (raw.isNotEmpty()) {
                val next = transform(raw)
                if (next.isEmpty()) probe.put("contentUri", JSONObject.NULL) else probe.put("contentUri", next)
            }
        }

        fun rewriteAssets(assets: JSONArray?) {
            if (assets == null) return
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                rewriteProbe(asset.optJSONObject("probe"))
            }
        }

        rewriteProbe(record.optJSONObject("probe"))
        rewriteAssets(record.optJSONArray("assets"))
        val versions = record.optJSONArray("versions")
        if (versions != null) {
            for (i in 0 until versions.length()) {
                val ver = versions.optJSONObject(i) ?: continue
                rewriteProbe(ver.optJSONObject("probe"))
                rewriteAssets(ver.optJSONArray("assets"))
            }
        }
    }

    private fun writeTextEntry(zos: ZipOutputStream, name: String, content: String) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(content.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    private fun ZipInputStream.readBoundedUtf8(maxBytes: Int): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IOException("工程元数据超过大小限制")
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun openUriInputStream(context: Context, rawUri: String): InputStream? = runCatching {
        val uri = Uri.parse(rawUri)
        when (uri.scheme) {
            "file" -> File(requireNotNull(uri.path)).takeIf { it.isFile && it.canRead() }?.inputStream()
            "content" -> context.contentResolver.openInputStream(uri)
            else -> File(rawUri).takeIf { it.isFile && it.canRead() }?.inputStream()
        }
    }.getOrNull()

    private fun measureUriSize(context: Context, rawUri: String): Long = runCatching {
        val uri = Uri.parse(rawUri)
        when (uri.scheme) {
            "file" -> File(requireNotNull(uri.path)).takeIf { it.isFile }?.length() ?: 0L
            "content" -> context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                afd.length.takeIf { it > 0L } ?: 0L
            } ?: 0L
            else -> File(rawUri).takeIf { it.isFile }?.length() ?: 0L
        }
    }.getOrDefault(0L)

    private fun inferExtFromUri(rawUri: String, hint: String): String {
        val tail = rawUri.substringBefore('?').substringAfterLast('/')
        val dot = tail.lastIndexOf('.')
        if (dot > 0 && dot < tail.lastIndex) {
            val ext = tail.substring(dot).lowercase()
            if (ext.length in 2..6 && ext.drop(1).all { it.isLetterOrDigit() }) return ext
        }
        return if (hint.contains("vo") || hint.contains("audio") || hint.contains("bgm")) ".wav" else ".mp4"
    }

    private fun sanitizeKey(raw: String): String {
        val cleaned = raw.trim().filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(48)
        return cleaned.ifEmpty { "asset" }
    }

    private fun sha256Short(input: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return buildString(8) {
            for (i in 0 until 4) {
                val b = d[i].toInt() and 0xFF
                append("0123456789abcdef"[b ushr 4])
                append("0123456789abcdef"[b and 0x0F])
            }
        }
    }
}
