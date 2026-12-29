package com.agclio.core.video

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.agclio.data.local.AndroidVoiceInference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent on-disk + single-flight in-flight cache for offline/cloud video transcriptions.
 *
 * Eliminates redundant SenseVoice decoding across:
 * - eager background pre-transcription triggered on video import,
 * - repeated MCP `transcribe_media` calls on the same asset/file, and
 * - cross-draft reuse of the same source video.
 */
@Serializable
internal data class CachedMediaTranscript(
    val version: Int = CACHE_SCHEMA_VERSION,
    val fingerprint: String,
    val language: String,
    val durationMs: Long,
    val peakDbfs: Double,
    val engine: String,
    val transcript: Transcript,
    val audioProfile: AudioProfile? = null,
    val savedAudioPath: String? = null,
    val cachedAtMs: Long = System.currentTimeMillis(),
) {
    companion object {
        const val CACHE_SCHEMA_VERSION = 1
    }
}

internal object VideoTranscriptCache {
    private const val CACHE_DIR_NAME = "video_transcript_cache"
    private const val MAX_CACHE_ENTRIES = 64
    private const val CACHE_TTL_MS = 14L * 24L * 60L * 60L * 1000L

    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<CachedMediaTranscript?>>()

    fun cacheDir(context: Context): File =
        File(context.applicationContext.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }

    /** Deterministic 24-char SHA-256 fingerprint for a media source + language pair. */
    fun computeFingerprint(
        sourceKey: String,
        fileSizeBytes: Long,
        lastModifiedMs: Long,
        durationMs: Long,
        language: String,
    ): String {
        val normalizedLang = language.trim().lowercase().ifEmpty { "zh" }
        val payload = "$sourceKey|sz=$fileSizeBytes|mt=$lastModifiedMs|dur=$durationMs|lang=$normalizedLang"
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        return buildString(24) {
            for (i in 0 until 12) {
                val b = digest[i].toInt() and 0xff
                append(HEX[b ushr 4])
                append(HEX[b and 0x0f])
            }
        }
    }

    /** Resolves a stable fingerprint for a `file://` or `content://` [uri]. */
    fun resolveFingerprint(
        context: Context,
        uri: Uri,
        durationMs: Long?,
        language: String,
    ): String {
        var sizeBytes = -1L
        var lastModifiedMs = -1L
        if (uri.scheme == "file") {
            val file = uri.path?.let(::File)
            if (file != null && file.isFile) {
                sizeBytes = file.length()
                lastModifiedMs = file.lastModified()
            }
        } else {
            runCatching {
                val projection = arrayOf(
                    OpenableColumns.SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                )
                context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            sizeBytes = cursor.getLong(sizeIdx)
                        }
                        val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                        if (modIdx >= 0 && !cursor.isNull(modIdx)) {
                            lastModifiedMs = cursor.getLong(modIdx)
                        }
                    }
                }
            }
        }
        return computeFingerprint(
            sourceKey = uri.toString(),
            fileSizeBytes = sizeBytes,
            lastModifiedMs = lastModifiedMs,
            durationMs = durationMs ?: -1L,
            language = language,
        )
    }

    fun read(
        dir: File,
        fingerprint: String,
        nowMs: Long = System.currentTimeMillis(),
    ): CachedMediaTranscript? {
        val file = File(dir, "$fingerprint.json")
        if (!file.isFile) return null
        val decoded = runCatching {
            VideoBridgeClient.json.decodeFromString(CachedMediaTranscript.serializer(), file.readText())
        }.getOrNull() ?: run {
            runCatching { file.delete() }
            return null
        }
        if (decoded.version != CachedMediaTranscript.CACHE_SCHEMA_VERSION ||
            decoded.fingerprint != fingerprint ||
            nowMs - decoded.cachedAtMs > CACHE_TTL_MS
        ) {
            runCatching { file.delete() }
            return null
        }
        runCatching { file.setLastModified(nowMs) }
        return decoded
    }

    fun write(dir: File, entry: CachedMediaTranscript) {
        runCatching {
            dir.mkdirs()
            val target = File(dir, "${entry.fingerprint}.json")
            val tmp = File(dir, "${entry.fingerprint}.${System.nanoTime()}.tmp")
            tmp.writeText(VideoBridgeClient.json.encodeToString(CachedMediaTranscript.serializer(), entry))
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            pruneIfNeeded(dir)
        }
    }

    /**
     * Single-flight cache lookup/compute:
     * - Returns immediately on disk cache hit.
     * - Joins an already-running in-flight transcription for the same [fingerprint] instead of
     *   running SenseVoice twice.
     * - Persists non-null results returned by [compute].
     */
    suspend fun getOrCompute(
        dir: File,
        fingerprint: String,
        compute: suspend () -> CachedMediaTranscript?,
    ): CachedMediaTranscript? {
        read(dir, fingerprint)?.let { return it }

        val mine = CompletableDeferred<CachedMediaTranscript?>()
        val existing = inFlight.putIfAbsent(fingerprint, mine)
        if (existing != null) {
            return existing.await()
        }

        return try {
            val fresh = compute()
            if (fresh != null) {
                write(dir, fresh)
            }
            mine.complete(fresh)
            fresh
        } catch (cancelled: CancellationException) {
            mine.cancel(cancelled)
            throw cancelled
        } catch (err: Throwable) {
            mine.completeExceptionally(err)
            throw err
        } finally {
            inFlight.remove(fingerprint, mine)
        }
    }

    /**
     * Eagerly pre-warms `batchStt` and runs local SenseVoice + beat analysis in the background
     * while the user is still browsing or typing their edit prompt. Safe to call repeatedly;
     * single-flight deduplication ensures each asset is decoded at most once.
     */
    fun pretranscribeInBackground(
        context: Context,
        uri: Uri,
        durationMs: Long? = null,
        language: String = "zh",
    ) {
        val appContext = context.applicationContext
        val local = LocalSenseVoiceAsrTranscriber(appContext)
        if (!local.isAvailable()) return
        val normalizedLang = language.ifBlank { "zh" }
        AndroidVoiceInference.prewarmBatchStt(appContext, normalizedLang)

        backgroundScope.launch {
            runCatching {
                val resolvedDuration = durationMs?.takeIf { it > 0L }
                    ?: runCatching { SafMediaProber.probe(appContext, uri).durationMs }.getOrNull()
                val fingerprint = resolveFingerprint(appContext, uri, resolvedDuration, normalizedLang)
                val dir = cacheDir(appContext)
                getOrCompute(dir, fingerprint) {
                    withContext(Dispatchers.IO) {
                        val tempWav = File.createTempFile("agclio_pre_asr_", ".wav", appContext.cacheDir)
                        try {
                            when (
                                val extracted = AudioTrackExtractor.extractTo16kMonoWav(
                                    context = appContext,
                                    uri = uri,
                                    outputWav = tempWav,
                                    sourceDurationMs = resolvedDuration,
                                )
                            ) {
                                is AudioTrackExtractor.Result.Extracted -> coroutineScope {
                                    val asrJob = async { local.transcribe(extracted.wavFile, normalizedLang) }
                                    val beatJob = async {
                                        runCatching { AudioBeatAnalyzer.analyzeWav(extracted.wavFile) }.getOrNull()
                                    }
                                    CachedMediaTranscript(
                                        fingerprint = fingerprint,
                                        language = normalizedLang,
                                        durationMs = extracted.durationMs,
                                        peakDbfs = extracted.peakDbfs,
                                        engine = "local_sensevoice",
                                        transcript = asrJob.await(),
                                        audioProfile = beatJob.await(),
                                    )
                                }
                                else -> null
                            }
                        } finally {
                            runCatching { tempWav.delete() }
                        }
                    }
                }
            }
        }
    }

    private fun pruneIfNeeded(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return
        if (files.size <= MAX_CACHE_ENTRIES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_CACHE_ENTRIES)
            .forEach { runCatching { it.delete() } }
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
