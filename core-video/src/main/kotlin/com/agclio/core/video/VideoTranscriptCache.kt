package com.agclio.core.video

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.agclio.data.local.AndroidVoiceInference
import com.agclio.data.local.AppVoiceModels
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
        decoderIdentity: String = "legacy-unscoped",
    ): String {
        val normalizedLang = language.trim().lowercase().ifEmpty { "zh" }
        val payload = "$sourceKey|sz=$fileSizeBytes|mt=$lastModifiedMs|dur=$durationMs|lang=$normalizedLang|decoder=$decoderIdentity"
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        return buildString(24) {
            for (i in 0 until 12) {
                val b = digest[i].toInt() and 0xff
                append(HEX[b ushr 4])
                append(HEX[b and 0x0f])
            }
        }
    }

    /** Only the actual verified local model and a stable source identity can share a transcript.
     * The decoder recipe includes preprocessing/ITN/window semantics; change it if those change. */
    fun resolveFingerprint(
        context: Context,
        uri: Uri,
        durationMs: Long?,
        language: String,
    ): String? {
        val model = AppVoiceModels.installedBatchAsrIdentity(context) ?: return null
        val recipe = "$model|sherpa-2.0.4|pcm16k-mono-pts-v1|itn|vad-window18-max25-v1"
        val stat = runCatching {
            if (uri.scheme == "file") Os.stat(checkNotNull(uri.path))
            else context.contentResolver.openFileDescriptor(uri, "r")?.use { Os.fstat(it.fileDescriptor) }
        }.getOrNull()
        if (stat != null && OsConstants.S_ISREG(stat.st_mode) && stat.st_size >= 0 &&
            stat.st_mtim.tv_sec > 0) {
            val source = "file:${stat.st_dev}:${stat.st_ino}:${stat.st_mtim.tv_nsec}"
            return computeFingerprint(source, stat.st_size, stat.st_mtim.tv_sec, durationMs ?: -1L, language, recipe)
        }

        // Streaming document providers may not expose a real regular descriptor. A missing
        // size or revision is not proof of identical media: process it without a shared cache.
        if (uri.scheme == "file") return null
        var sizeBytes = -1L
        var lastModifiedMs = -1L
        runCatching {
            val projection = arrayOf(OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) sizeBytes = cursor.getLong(sizeIdx)
                    val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (modIdx >= 0 && !cursor.isNull(modIdx)) lastModifiedMs = cursor.getLong(modIdx)
                }
            }
        }
        if (sizeBytes < 0 || lastModifiedMs <= 0L) return null
        return computeFingerprint(uri.toString(), sizeBytes, lastModifiedMs, durationMs ?: -1L, language, recipe)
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
            try {
                tmp.writeText(VideoBridgeClient.json.encodeToString(CachedMediaTranscript.serializer(), entry))
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                pruneIfNeeded(dir)
            } finally { if (tmp.exists()) tmp.delete() }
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
        accept: (CachedMediaTranscript) -> Boolean = { true },
        compute: suspend (CachedMediaTranscript?) -> CachedMediaTranscript?,
    ): CachedMediaTranscript? {
        val flight = "${dir.absolutePath}|$fingerprint"
        var retriedForeignFailure = false
        while (true) {
            read(dir, fingerprint)?.takeIf(accept)?.let { return it }
            val mine = CompletableDeferred<CachedMediaTranscript?>()
            val existing = inFlight.putIfAbsent(flight, mine)
            if (existing != null) {
                val shared = try { existing.await() } catch (cancelled: CancellationException) {
                    // A cancelled producer must not cancel a still-active independent requester.
                    currentCoroutineContext().ensureActive()
                    continue
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (retriedForeignFailure) throw failure
                    retriedForeignFailure = true
                    continue
                }
                if (shared == null || accept(shared)) return shared
                continue // e.g. a caller needs a saved WAV, but the previous result was text-only.
            }
            try {
                // Recheck after claiming: an earlier producer may have published between the
                // initial disk read and the claim.
                val latest = read(dir, fingerprint)
                val fresh = latest?.takeIf(accept) ?: compute(latest)?.also {
                    check(it.fingerprint == fingerprint) { "转写结果与素材身份不一致" }
                    write(dir, it)
                }
                inFlight.remove(flight, mine)
                mine.complete(fresh)
                return fresh
            } catch (cancelled: CancellationException) {
                inFlight.remove(flight, mine)
                mine.cancel(cancelled)
                throw cancelled
            } catch (err: Throwable) {
                inFlight.remove(flight, mine)
                mine.completeExceptionally(err)
                throw err
            } finally {
                inFlight.remove(flight, mine)
            }
        }
    }

    /** A producer keeps its actual result/note even when no transcript is cacheable. Waiters
     * use the shared verified receipt; missing extras are enriched under the same existing flight. */
    suspend fun <T : Any> shareLocalResult(
        dir: File,
        fingerprint: String?,
        accept: (CachedMediaTranscript) -> Boolean,
        fromCache: (CachedMediaTranscript) -> T,
        stillCurrent: () -> Boolean = { true },
        compute: suspend (CachedMediaTranscript?) -> Pair<T, CachedMediaTranscript?>,
    ): T {
        if (fingerprint == null) return compute(null).first
        repeat(2) {
            var owned: T? = null
            val shared = getOrCompute(dir, fingerprint, accept) { current ->
                check(stillCurrent()) { "素材或离线识别模型已变化，请重试" }
                compute(current).let { (value, entry) -> owned = value; entry }
            }
            owned?.let { return it }
            if (shared != null && accept(shared)) {
                check(stillCurrent()) { "素材或离线识别模型已变化，请重试" }
                return fromCache(shared)
            }
            // A foreign non-cacheable result (e.g. missing audio) is not this caller's receipt.
        }
        check(stillCurrent()) { "素材或离线识别模型已变化，请重试" }
        return compute(read(dir, fingerprint)).first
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
        backgroundScope.launch {
            runCatching {
                val resolvedDuration = durationMs?.takeIf { it > 0L }
                    ?: runCatching { SafMediaProber.probe(appContext, uri).durationMs }.getOrNull()
                val fingerprint = resolveFingerprint(appContext, uri, resolvedDuration, normalizedLang)
                    ?: return@runCatching
                val dir = cacheDir(appContext)
                getOrCompute(dir, fingerprint) {
                    withContext(Dispatchers.IO) {
                        AndroidVoiceInference.prewarmBatchStt(appContext, normalizedLang)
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
                                    val transcript = asrJob.await()
                                    val profile = beatJob.await()
                                    if (resolveFingerprint(appContext, uri, resolvedDuration, normalizedLang) != fingerprint)
                                        return@coroutineScope null
                                    CachedMediaTranscript(
                                        fingerprint = fingerprint,
                                        language = normalizedLang,
                                        durationMs = extracted.durationMs,
                                        peakDbfs = extracted.peakDbfs,
                                        engine = "local_sensevoice",
                                        transcript = transcript,
                                        audioProfile = profile,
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
