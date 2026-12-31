package com.agclio.core.video

import android.content.Context
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import androidx.core.content.FileProvider
import com.agclio.data.local.AndroidVoiceInference
import com.agclio.data.local.KeystoreSecretPrefs
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.json.JSONObject

@Serializable
internal data class ListenRange(val startMs: Long, val endMs: Long, val includeAudio: Boolean = true)

@Serializable
internal data class ScopedMediaFile(val path: String, val dev: Long, val ino: Long, val size: Long,
    val mtime: Long, val mtimeNsec: Long, val evidence: String) {
    fun verify(fd: java.io.FileDescriptor) {
        val stat = android.system.Os.fstat(fd)
        check(android.system.OsConstants.S_ISREG(stat.st_mode) && stat.st_dev == dev && stat.st_ino == ino &&
            stat.st_size == size && stat.st_mtim.tv_sec == mtime && stat.st_mtim.tv_nsec == mtimeNsec) {
            "Media attachment changed since the original send"
        }
    }
    fun open(): java.io.FileDescriptor {
        val fd = android.system.Os.open(path, android.system.OsConstants.O_RDONLY or
            android.system.OsConstants.O_NOFOLLOW or android.system.OsConstants.O_NONBLOCK, 0)
        try {
            verify(fd)
            return fd
        } catch (failure: Throwable) {
            android.system.Os.close(fd)
            throw failure
        }
    }
}

@Serializable
internal data class ClaimedTranscribeJob(
    val jobId: String,
    val planId: String = "standalone",
    val assetId: String? = null,
    val transcribeSourceUri: String? = null,
    val transcribeFilePath: String? = null,
    val scopedMedia: ScopedMediaFile? = null,
    val transcribeLanguage: String = "zh",
    val transcribeSaveAudio: Boolean = true,
    val transcribePreferOffline: Boolean = true,
    val listen: ListenRange? = null,
) {
    fun validate(): ClaimedTranscribeJob {
        require(jobId.isNotBlank()) { "音频转写任务缺少 jobId" }
        require(!transcribeSourceUri.isNullOrBlank() || !transcribeFilePath.isNullOrBlank()) {
            "音频转写任务缺少源文件 URI 或文件路径"
        }
        scopedMedia?.let { require(listen != null && transcribeFilePath == it.path) { "Invalid scoped media read" } }
        listen?.let {
            require(it.startMs >= 0 && it.endMs - it.startMs in 1L..15_000L) { "试听范围应在 15 秒以内" }
        }
        return this
    }
}

/**
 * Offline-first full audio extractor & speech-to-text executor for Agent MCP `transcribe_media`.
 *
 * Extracts the complete 16 kHz mono WAV track via Android `MediaExtractor` + `MediaCodec`
 * ([AudioTrackExtractor]) and transcribes it locally with SenseVoice ([LocalSenseVoiceAsrTranscriber]),
 * optionally falling back to a user-configured OpenAI-compatible Cloud ASR if offline STT is not installed.
 */
internal object VideoMediaTranscriber {
    private const val STUDIO_PREFS_NAME = "agclio_video_studio_ui"
    private const val SECRET_NAMESPACE = "video_studio"
    private const val KEY_ASR_ENDPOINT = "asr_endpoint"
    private const val KEY_ASR_API_KEY = "asr_api_key"
    private const val KEY_ASR_MODEL = "asr_model"

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    data class TranscribeExecution(
        val receipt: JSONObject,
        val savedAudioFile: File?,
    )

    suspend fun execute(
        context: Context,
        spec: ClaimedTranscribeJob,
    ): TranscribeExecution = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val sourceUri = resolveSourceUri(appContext, spec)
        // Scoped files are opened once and decoded by their verified descriptor, not re-opened by URI.
        val probe = if (spec.scopedMedia == null) runCatching { SafMediaProber.probe(appContext, sourceUri) }.getOrNull() else null
        val language = spec.transcribeLanguage.ifBlank { "zh" }

        val cacheDir = VideoTranscriptCache.cacheDir(appContext)
        val fingerprint = if (spec.listen == null && spec.transcribePreferOffline) {
            VideoTranscriptCache.resolveFingerprint(appContext, sourceUri, probe?.durationMs, language)
        } else null

        fun savedAudio(entry: CachedMediaTranscript): File? =
            entry.savedAudioPath?.let(::File)?.takeIf { it.isFile && it.canRead() }
        VideoTranscriptCache.shareLocalResult(
            dir = cacheDir,
            fingerprint = fingerprint,
            accept = { entry -> entry.engine == "local_sensevoice" &&
                (!spec.transcribeSaveAudio || savedAudio(entry) != null) },
            fromCache = { entry ->
                val audio = savedAudio(entry).takeIf { spec.transcribeSaveAudio }
                TranscribeExecution(
                    buildReceipt(appContext, spec, entry.transcript, entry.durationMs, entry.engine,
                        audio, entry.peakDbfs, entry.audioProfile, "命中本地转写缓存，已跳过重复推理。"),
                    savedAudioFile = audio,
                )
            },
            stillCurrent = { VideoTranscriptCache.resolveFingerprint(appContext, sourceUri, probe?.durationMs, language) == fingerprint },
        ) { cached ->
            extractAndTranscribe(appContext, sourceUri, probe, spec, language, fingerprint,
                cached?.takeIf { it.engine == "local_sensevoice" })
        }
    }

    private suspend fun extractAndTranscribe(
        appContext: Context,
        sourceUri: Uri,
        probe: MediaProbe?,
        spec: ClaimedTranscribeJob,
        language: String,
        fingerprint: String?,
        cachedHit: CachedMediaTranscript?,
    ): Pair<TranscribeExecution, CachedMediaTranscript?> {
        // Prewarm only the owner that really needs new inference, not a cache hit or waiter.
        if (cachedHit == null && (spec.transcribePreferOffline || spec.listen != null)) {
            AndroidVoiceInference.prewarmBatchStt(appContext, language)
        }
        val targetWav = if (spec.listen == null && spec.transcribeSaveAudio) {
            val dir = File(appContext.filesDir, "video_audio_extracts").apply { mkdirs() }
            val stem = sanitizeStem(spec.planId)
            File.createTempFile("audio_${stem}_", ".wav", dir)
        } else {
            File.createTempFile("agclio_mcp_asr_", ".wav", appContext.cacheDir)
        }

        var keepOutput = false
        var scopedFd: java.io.FileDescriptor? = null
        return try {
            scopedFd = spec.scopedMedia?.open()
            when (
                val extracted = AudioTrackExtractor.extractTo16kMonoWav(
                    context = appContext,
                    uri = sourceUri,
                    outputWav = targetWav,
                    sourceDurationMs = probe?.durationMs?.takeIf { it > 0L },
                    startMs = spec.listen?.startMs ?: 0L,
                    endMs = spec.listen?.endMs,
                    sourceFd = scopedFd,
                ).also { scopedFd?.let { fd -> checkNotNull(spec.scopedMedia).verify(fd) } }
            ) {
                AudioTrackExtractor.Result.NoAudioTrack -> {
                    throw IllegalStateException("源文件中未检测到可提取的音轨")
                }
                is AudioTrackExtractor.Result.Silent -> {
                    val emptyTranscript = Transcript(language = language, tokens = emptyList())
                    val receipt = buildReceipt(
                        context = appContext,
                        spec = spec,
                        transcript = emptyTranscript,
                        durationMs = extracted.durationMs,
                        engine = "silent",
                        savedAudioFile = null,
                        peakDbfs = extracted.peakDbfs,
                        audioProfile = null,
                        note = "音频峰值为 %.1f dBFS，判定为静音，无语音文案。".format(extracted.peakDbfs),
                    )
                    TranscribeExecution(receipt = receipt, savedAudioFile = null) to null
                }
                is AudioTrackExtractor.Result.Extracted -> {
                    spec.listen?.let { range ->
                        return listen(appContext, spec, range, extracted, language) to null
                    }
                    val persistedAudio = if (spec.transcribeSaveAudio && extracted.wavFile.isFile) {
                        extracted.wavFile
                    } else {
                        null
                    }
                    val (transcript, engine, note, audioProfile) = if (cachedHit != null) {
                        Quad(
                            cachedHit.transcript,
                            cachedHit.engine,
                            "命中本地转写缓存，已跳过重复推理。",
                            cachedHit.audioProfile ?: runCatching { AudioBeatAnalyzer.analyzeWav(extracted.wavFile) }.getOrNull(),
                        )
                    } else {
                        coroutineScope {
                            val asrJob = async {
                                runOfflineFirstAsr(
                                    context = appContext,
                                    wavFile = extracted.wavFile,
                                    language = language,
                                    preferOffline = spec.transcribePreferOffline,
                                )
                            }
                            val beatJob = async {
                                runCatching { AudioBeatAnalyzer.analyzeWav(extracted.wavFile) }.getOrNull()
                            }
                            val (resolvedTranscript, resolvedEngine, resolvedNote) = asrJob.await()
                            Quad(resolvedTranscript, resolvedEngine, resolvedNote, beatJob.await())
                        }
                    }
                    // Never publish a cloud/fallback result as the local decoder identity. The
                    // source/installed model may also have changed while extraction was in flight.
                    val cacheEntry = if (fingerprint != null && engine == "local_sensevoice" &&
                        VideoTranscriptCache.resolveFingerprint(appContext, sourceUri, probe?.durationMs, language) == fingerprint) {
                        CachedMediaTranscript(
                            fingerprint = fingerprint,
                            language = language,
                            durationMs = extracted.durationMs,
                            peakDbfs = extracted.peakDbfs,
                            engine = engine,
                            transcript = transcript,
                            audioProfile = audioProfile,
                            savedAudioPath = persistedAudio?.absolutePath ?: cachedHit?.savedAudioPath,
                        )
                    } else null
                    val receipt = buildReceipt(
                        context = appContext,
                        spec = spec,
                        transcript = transcript,
                        durationMs = extracted.durationMs,
                        engine = engine,
                        savedAudioFile = persistedAudio,
                        peakDbfs = extracted.peakDbfs,
                        audioProfile = audioProfile,
                        note = note,
                    )
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    keepOutput = persistedAudio != null
                    TranscribeExecution(receipt = receipt, savedAudioFile = persistedAudio) to cacheEntry
                }
            }
        } finally {
            scopedFd?.let { runCatching { android.system.Os.close(it) } }
            if (!keepOutput) {
                runCatching { targetWav.delete() }
            }
        }
    }

    private suspend fun listen(
        context: Context,
        spec: ClaimedTranscribeJob,
        range: ListenRange,
        audio: AudioTrackExtractor.Result.Extracted,
        language: String,
    ): TranscribeExecution {
        val tags = JSONArray()
        val local = LocalSenseVoiceAsrTranscriber(context) { start, end, emotion, event ->
            if (emotion.isNotBlank() || event.isNotBlank()) {
                tags.put(JSONObject().put("startMs", start).put("endMs", end)
                    .put("emotion", emotion).put("event", event))
            }
        }
        return coroutineScope {
            val beatJob = async { runCatching { AudioBeatAnalyzer.analyzeWav(audio.wavFile) }.getOrNull() }
            val wavBase64Job = if (range.includeAudio) {
                async { Base64.encodeToString(audio.wavFile.readBytes(), Base64.NO_WRAP) }
            } else {
                null
            }
            var engine = "analysis_only"
            var note: String? = null
            val transcript = try {
                when {
                    audio.peakDbfs < AudioTrackExtractor.SILENCE_THRESHOLD_DBFS -> {
                        engine = "silent"
                        null
                    }
                    local.isAvailable() -> local.transcribe(audio.wavFile, language).also { engine = "local_sensevoice" }
                    else -> {
                        note = "未安装离线 SenseVoice，已跳过转写和声音标签。"
                        null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                note = "离线识别失败：${e.message}"
                null
            }
            val receipt = buildReceipt(
                context, spec, transcript ?: Transcript(language = language, tokens = emptyList()),
                audio.durationMs, engine, null, audio.peakDbfs,
                beatJob.await(), note,
            )
            val preview = JSONObject().put("startMs", range.startMs).put("soundTags", tags)
            wavBase64Job?.await()?.let { preview.put("wavBase64", it) }
            TranscribeExecution(receipt.put("listen", preview), null)
        }
    }

    private fun resolveSourceUri(context: Context, spec: ClaimedTranscribeJob): Uri {
        spec.scopedMedia?.let { return Uri.fromFile(File(it.path)) }
        val rawUri = spec.transcribeSourceUri?.trim()
        if (!rawUri.isNullOrEmpty()) {
            return VideoSourceAccess.authorized(context, rawUri)
        }
        val rawPath = spec.transcribeFilePath?.trim()
            ?: throw IllegalArgumentException("缺少源文件 URI 或文件路径")
        require(!rawPath.contains('\u0000')) { "文件路径非法" }
        if (rawPath.startsWith("content://") || rawPath.startsWith("file://")) {
            // Own exports have no external SAF grant. Match the URI emitted by the export host.
            if (spec.listen != null) {
                VideoSourceAccess.ownExport(context, rawPath)?.let { return it }
            }
            return VideoSourceAccess.authorized(context, rawPath)
        }
        val file = File(rawPath).canonicalFile
        require(file.isFile && file.canRead()) {
            "无法读取本地媒体文件：$rawPath（请确认文件存在且应用具有读取权限）"
        }
        return Uri.fromFile(file)
    }

    private suspend fun runOfflineFirstAsr(
        context: Context,
        wavFile: File,
        language: String,
        preferOffline: Boolean,
    ): Triple<Transcript, String, String?> {
        val local = LocalSenseVoiceAsrTranscriber(context).takeIf { it.isAvailable() }
        val cloud = loadConfiguredCloudAsr(context)

        val candidates = if (preferOffline) {
            listOfNotNull(
                local?.let { it to "local_sensevoice" },
                cloud?.let { it to "cloud_asr" },
            )
        } else {
            listOfNotNull(
                cloud?.let { it to "cloud_asr" },
                local?.let { it to "local_sensevoice" },
            )
        }

        if (candidates.isEmpty()) {
            throw IllegalStateException(
                "尚未安装离线 SenseVoice 语音模型，且未配置云端转写。请在应用「语音设置」中下载离线 SenseVoice 模型后重试。",
            )
        }

        var lastError: Exception? = null
        candidates.forEachIndexed { idx, (transcriber, engineName) ->
            try {
                val transcript = transcriber.transcribe(wavFile, language = language)
                val fallbackNote = if (idx > 0) {
                    "首选识别引擎暂不可用，已自动切换为 $engineName 完成转写。"
                } else {
                    null
                }
                return Triple(transcript, engineName, fallbackNote)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                lastError = err
            }
        }
        throw IllegalStateException(
            "语音转文字失败：${lastError?.message ?: "识别引擎不可用"}",
            lastError,
        )
    }

    private fun loadConfiguredCloudAsr(context: Context): CloudAsrClient? {
        val prefs = context.getSharedPreferences(STUDIO_PREFS_NAME, Context.MODE_PRIVATE)
        val endpoint = prefs.getString(KEY_ASR_ENDPOINT, "")?.trim().orEmpty()
        val apiKey = KeystoreSecretPrefs.getOrMigratePlaintext(
            context,
            prefs,
            KEY_ASR_API_KEY,
            SECRET_NAMESPACE,
            KEY_ASR_API_KEY,
        ).trim()
        if (endpoint.isEmpty() || apiKey.isEmpty()) return null
        val model = prefs.getString(KEY_ASR_MODEL, "whisper-1")?.trim().orEmpty().ifEmpty { "whisper-1" }
        return CloudAsrClient(endpointUrl = endpoint, apiKey = apiKey, model = model)
    }

    private fun buildReceipt(
        context: Context,
        spec: ClaimedTranscribeJob,
        transcript: Transcript,
        durationMs: Long,
        engine: String,
        savedAudioFile: File?,
        peakDbfs: Double,
        audioProfile: AudioProfile?,
        note: String?,
    ): JSONObject {
        val plainText = buildPlainText(transcript)
        return JSONObject().apply {
            if (spec.planId.isNotBlank() && spec.planId != "standalone") {
                put("planId", spec.planId)
            }
            spec.assetId?.takeIf { it.isNotBlank() }?.let { put("assetId", it) }
            put("transcript", JSONObject(VideoBridgeClient.json.encodeToString(transcript)))
            put("plainText", plainText)
            put("durationMs", durationMs)
            put("engine", engine)
            put("peakDbfs", peakDbfs)
            if (savedAudioFile != null && savedAudioFile.isFile) {
                put("audioFilePath", savedAudioFile.absolutePath)
                put("audioSizeBytes", savedAudioFile.length())
                runCatching {
                    val authority = context.packageName + ".fileprovider"
                    FileProvider.getUriForFile(context, authority, savedAudioFile).toString()
                }.getOrNull()?.let { put("audioUri", it) }
            }
            audioProfile?.let {
                put("audioProfile", JSONObject(VideoBridgeClient.json.encodeToString(it)))
            }
            note?.takeIf { it.isNotBlank() }?.let { put("note", it) }
        }
    }

    private fun buildPlainText(transcript: Transcript): String = buildString {
        var prevAsciiWord = false
        for (tok in transcript.tokens) {
            if (tok.kind == TokenKind.SILENCE || tok.deleted) continue
            val piece = tok.text.trim()
            if (piece.isEmpty()) continue
            val firstAscii = piece.first().let { it.code < 128 && it.isLetterOrDigit() }
            if (prevAsciiWord && firstAscii && !endsWith(' ')) {
                append(' ')
            }
            append(piece)
            prevAsciiWord = piece.last().let { it.code < 128 && it.isLetterOrDigit() }
        }
    }.trim()

    private fun sanitizeStem(raw: String): String {
        val cleaned = raw.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(32)
        return cleaned.ifEmpty { "media" }
    }
}
