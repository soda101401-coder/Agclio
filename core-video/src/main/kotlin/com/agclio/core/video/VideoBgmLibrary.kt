package com.agclio.core.video

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale
import java.util.UUID

/**
 * Persistent on-device personal BGM entry saved from shared video links, gallery videos, or audio files.
 */
@Serializable
data class PersonalBgmEntry(
    val assetId: String,
    val title: String,
    val tags: List<String> = emptyList(),
    val fileName: String = "",
    val durationMs: Long = 0L,
    val bpm: Float? = null,
    val peakTimesMs: List<Long> = emptyList(),
    val beatTimesMs: List<Long> = emptyList(),
    val sourceLabel: String? = null,
    val createdAtMs: Long = 0L,
)

/**
 * On-device personal BGM library:
 * - Losslessly extracts stereo audio tracks from videos (`MediaExtractor` + `MediaMuxer` -> `.m4a`)
 *   or copies local audio files verbatim, preserving original music quality.
 * - Analyzes BPM, beats, and climax `peakTimesMs` via [AudioBeatAnalyzer] for smart jump-in and Agent MCP.
 * - Resolves `bgm_*` assetIds directly in Media3 export and live ExoPlayer preview without `add_asset`.
 */
object VideoBgmLibrary {
    private const val DIR_NAME = "video_bgm_library"
    private const val CATALOG_FILE = "catalog.json"
    private const val MAX_ENTRIES = 128
    private val supportedAudioExts = setOf("mp3", "m4a", "wav", "aac", "ogg", "flac")
    private val lock = Any()

    fun isPersonalBgmId(assetId: String): Boolean = assetId.startsWith("bgm_") && assetId.length > 4

    internal fun libraryDir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }

    private fun catalogFile(context: Context): File = File(libraryDir(context), CATALOG_FILE)

    fun listAll(context: Context): List<PersonalBgmEntry> = synchronized(lock) {
        readCatalogLocked(context)
    }

    fun resolveUriIfPersonalBgm(context: Context, assetId: String): Uri? {
        if (!isPersonalBgmId(assetId)) return null
        val entry = synchronized(lock) {
            readCatalogLocked(context).firstOrNull { it.assetId == assetId }
        } ?: return null
        if (entry.fileName.isBlank()) return null
        val file = File(libraryDir(context), entry.fileName)
        return if (file.isFile && file.length() > 0L) Uri.fromFile(file) else null
    }

    fun delete(context: Context, assetId: String): Boolean = synchronized(lock) {
        val current = readCatalogLocked(context)
        val target = current.firstOrNull { it.assetId == assetId } ?: return@synchronized false
        if (target.fileName.isNotBlank()) {
            runCatching { File(libraryDir(context), target.fileName).delete() }
        }
        val remaining = current.filterNot { it.assetId == assetId }
        writeCatalogLocked(context, remaining)
        true
    }

    fun rename(
        context: Context,
        assetId: String,
        newTitle: String,
        newTags: List<String>? = null,
    ): PersonalBgmEntry? = synchronized(lock) {
        val cleanTitle = newTitle.trim()
        if (cleanTitle.isEmpty()) return@synchronized null
        val current = readCatalogLocked(context)
        var updated: PersonalBgmEntry? = null
        val next = current.map { entry ->
            if (entry.assetId == assetId) {
                entry.copy(
                    title = cleanTitle.take(60),
                    tags = newTags?.map { it.trim() }?.filter { it.isNotEmpty() }?.take(8) ?: entry.tags,
                ).also { updated = it }
            } else {
                entry
            }
        }
        if (updated != null) {
            writeCatalogLocked(context, next)
        }
        updated
    }

    /**
     * Imports an audio file or extracts the audio track from a video [uri] into the personal BGM library.
     * Optionally deletes [deleteSourceFileAfter] (e.g. a temporary downloaded link video) once extracted.
     */
    suspend fun importFromMediaUri(
        context: Context,
        uri: Uri,
        title: String? = null,
        tags: List<String> = emptyList(),
        sourceLabel: String? = null,
        deleteSourceFileAfter: File? = null,
    ): PersonalBgmEntry = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val dir = libraryDir(appContext)
        val assetId = "bgm_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val displayName = resolveDisplayName(appContext, uri)
        val mime = runCatching { appContext.contentResolver.getType(uri) }.getOrNull().orEmpty().lowercase(Locale.US)
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.US)
        val isAudioSource = mime.startsWith("audio/") || ext in supportedAudioExts

        val storedFile: File = try {
            if (isAudioSource) {
                val safeExt = if (ext in supportedAudioExts) ext else "m4a"
                val dest = File(dir, "$assetId.$safeExt")
                copyUriToFile(appContext, uri, dest)
                dest
            } else {
                // Video source: prefer lossless audio-track remux to .m4a (preserves original stereo quality).
                val m4aDest = File(dir, "$assetId.m4a")
                val remuxed = runCatching { remuxAudioTrackToM4a(appContext, uri, m4aDest) }.getOrDefault(false)
                if (remuxed && m4aDest.isFile && m4aDest.length() > 0L) {
                    m4aDest
                } else {
                    runCatching { m4aDest.delete() }
                    val wavDest = File(dir, "$assetId.wav")
                    when (val extracted = AudioTrackExtractor.extractTo16kMonoWav(appContext, uri, wavDest)) {
                        is AudioTrackExtractor.Result.Extracted -> extracted.wavFile
                        is AudioTrackExtractor.Result.Silent -> {
                            runCatching { wavDest.delete() }
                            throw IOException("源视频音轨几乎为静音，无法提取 BGM")
                        }
                        AudioTrackExtractor.Result.NoAudioTrack -> {
                            runCatching { wavDest.delete() }
                            throw IOException("源视频没有可用音轨")
                        }
                    }
                }
            }
        } catch (err: Exception) {
            runCatching { deleteSourceFileAfter?.delete() }
            throw err
        }

        // Analyze BPM, beats, and climax peak timestamps via a temporary 16kHz WAV.
        var durationMs = 0L
        var profile: AudioProfile? = null
        val tempAnalysisWav = File.createTempFile("agclio_bgm_beat_", ".wav", appContext.cacheDir)
        try {
            when (val res = AudioTrackExtractor.extractTo16kMonoWav(appContext, Uri.fromFile(storedFile), tempAnalysisWav)) {
                is AudioTrackExtractor.Result.Extracted -> {
                    durationMs = res.durationMs
                    profile = runCatching { AudioBeatAnalyzer.analyzeWav(res.wavFile) }.getOrNull()
                }
                is AudioTrackExtractor.Result.Silent -> {
                    durationMs = res.durationMs
                }
                AudioTrackExtractor.Result.NoAudioTrack -> Unit
            }
        } finally {
            runCatching { tempAnalysisWav.delete() }
            runCatching { deleteSourceFileAfter?.delete() }
        }

        if (durationMs <= 0L) {
            durationMs = runCatching { SafMediaProber.probe(appContext, Uri.fromFile(storedFile)).durationMs }
                .getOrDefault(0L)
        }

        val resolvedTitle = title?.trim()?.takeIf { it.isNotEmpty() }
            ?: displayName.substringBeforeLast('.').trim().takeIf { it.isNotEmpty() }
            ?: "个人 BGM ${assetId.takeLast(4)}"

        val entry = PersonalBgmEntry(
            assetId = assetId,
            title = resolvedTitle.take(60),
            tags = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(8),
            fileName = storedFile.name,
            durationMs = durationMs.coerceAtLeast(0L),
            bpm = profile?.bpm?.takeIf { it > 0f },
            peakTimesMs = profile?.peakTimesMs?.take(12).orEmpty(),
            beatTimesMs = profile?.beatTimesMs?.take(64).orEmpty(),
            sourceLabel = sourceLabel?.trim()?.takeIf { it.isNotEmpty() }
                ?: if (isAudioSource) "本地音频" else "视频抽音",
            createdAtMs = System.currentTimeMillis(),
        )

        synchronized(lock) {
            val existing = readCatalogLocked(appContext).filterNot { it.assetId == entry.assetId }
            val merged = (listOf(entry) + existing).take(MAX_ENTRIES)
            writeCatalogLocked(appContext, merged)
        }
        entry
    }

    private fun remuxAudioTrackToM4a(context: Context, uri: Uri, outFile: File): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            if (uri.scheme.equals("file", ignoreCase = true)) {
                val path = uri.path ?: return false
                extractor.setDataSource(path)
            } else {
                extractor.setDataSource(context, uri, null)
            }
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    // MPEG-4 container natively supports AAC / MP4A-LATM / MP3 cleanly.
                    if (mime.contains("mp4a", ignoreCase = true) || mime.contains("mpeg", ignoreCase = true)) {
                        audioTrackIndex = i
                        audioFormat = format
                        break
                    }
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) return false

            extractor.selectTrack(audioTrackIndex)
            val m = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            val outTrackIndex = m.addTrack(audioFormat)
            m.start()

            val bufferSize = if (audioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceIn(64 * 1024, 1024 * 1024)
            } else {
                256 * 1024
            }
            val buffer = ByteBuffer.allocate(bufferSize)
            val info = MediaCodec.BufferInfo()
            var wroteAny = false
            while (true) {
                info.offset = 0
                info.size = extractor.readSampleData(buffer, 0)
                if (info.size < 0) break
                info.presentationTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                m.writeSampleData(outTrackIndex, buffer, info)
                wroteAny = true
                extractor.advance()
            }
            m.stop()
            wroteAny
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun copyUriToFile(context: Context, uri: Uri, dest: File) {
        val input = if (uri.scheme.equals("file", ignoreCase = true)) {
            File(requireNotNull(uri.path) { "无效的音频文件路径" }).inputStream()
        } else {
            context.contentResolver.openInputStream(uri)
                ?: throw IOException("无法读取所选音频文件")
        }
        input.use { src ->
            FileOutputStream(dest).use { dst ->
                src.copyTo(dst)
            }
        }
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            return File(uri.path.orEmpty()).name
        }
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        c.getString(idx)?.takeIf { it.isNotBlank() }?.let { return it }
                    }
                }
            }
        }
        return uri.lastPathSegment.orEmpty()
    }

    private fun readCatalogLocked(context: Context): List<PersonalBgmEntry> {
        val file = catalogFile(context)
        if (!file.isFile) return emptyList()
        return runCatching {
            val raw = file.readText()
            VideoBridgeClient.json.decodeFromString(ListSerializer(PersonalBgmEntry.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    private fun writeCatalogLocked(context: Context, entries: List<PersonalBgmEntry>) {
        val target = catalogFile(context)
        val tmp = File(target.parentFile, ".catalog.${System.nanoTime()}.tmp")
        val raw = VideoBridgeClient.json.encodeToString(ListSerializer(PersonalBgmEntry.serializer()), entries)
        tmp.writeText(raw)
        if (!tmp.renameTo(target)) {
            target.writeText(raw)
            runCatching { tmp.delete() }
        }
    }
}
