package com.agclio.core.video

import com.agclio.data.local.SharedHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.Response
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Pluggable ASR contract producing word/character-level [Transcript] tokens.
 */
interface AsrTranscriber {
    suspend fun transcribe(wavFile: File, language: String = "zh"): Transcript
}

/**
 * Cloud ASR client supporting OpenAI-compatible `/v1/audio/transcriptions`
 * (including Groq Whisper, DashScope compatible-mode, and OpenAI Whisper)
 * with word-level timestamps (`verbose_json` + `timestamp_granularities[]=word`),
 * automatic WAV chunking for long videos (>18 MB), and coroutine-cooperative cancellation.
 */
class CloudAsrClient(
    endpointUrl: String,
    private val apiKey: String,
    private val model: String = "whisper-large-v3-turbo",
    private val httpClient: OkHttpClient = defaultClient(),
) : AsrTranscriber {

    private val normalizedEndpoint: String = normalizeTranscriptionEndpoint(endpointUrl)

    override suspend fun transcribe(wavFile: File, language: String): Transcript =
        withContext(Dispatchers.IO) {
            require(wavFile.isFile) { "WAV file does not exist: ${wavFile.absolutePath}" }
            require(apiKey.isNotBlank()) { "ASR API Key 不能为空" }

            if (wavFile.length() <= MAX_SINGLE_UPLOAD_BYTES) {
                return@withContext transcribeSingleChunk(wavFile, language)
            }

            // Split long 16 kHz mono 16-bit WAV into <=18 MB chunks (~9.5 min each) to stay safely
            // under 25 MB Whisper API limits, then stitch token timestamps with exact offsets.
            val chunks = split16kMonoWav(wavFile, MAX_SINGLE_UPLOAD_BYTES)
            try {
                val mergedTokens = mutableListOf<Token>()
                var resolvedLang = language.ifBlank { "zh" }
                for ((chunkFile, offsetMs) in chunks) {
                    val part = transcribeSingleChunk(chunkFile, language)
                    if (part.language.isNotBlank()) resolvedLang = part.language
                    for (tok in part.tokens) {
                        mergedTokens += tok.copy(
                            id = mergedTokens.size,
                            startMs = tok.startMs + offsetMs,
                            endMs = tok.endMs + offsetMs,
                        )
                    }
                }
                Transcript(language = resolvedLang, tokens = mergedTokens)
            } finally {
                chunks.forEach { (file, _) -> runCatching { file.delete() } }
            }
        }

    private suspend fun transcribeSingleChunk(wavFile: File, language: String): Transcript {
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                wavFile.name,
                wavFile.asRequestBody("audio/wav".toMediaType()),
            )
            .addFormDataPart("model", model)
            .addFormDataPart("response_format", "verbose_json")
            .addFormDataPart("timestamp_granularities[]", "word")
            .apply {
                if (language.isNotBlank()) {
                    addFormDataPart("language", language)
                }
            }
            .build()

        val request = Request.Builder()
            .url(normalizedEndpoint)
            .header("Authorization", "Bearer $apiKey")
            .post(multipart)
            .build()

        val call = httpClient.newCall(request)
        val raw = executeCancellable(call)
        return parseVerboseJson(raw, defaultLanguage = language.ifBlank { "zh" })
    }

    private suspend fun executeCancellable(call: Call): String =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    IOException("云端 ASR 请求失败 (${resp.code}): ${body.take(300)}")
                                )
                            }
                        } else if (cont.isActive) {
                            cont.resume(body)
                        }
                    }
                }
            })
        }

    companion object {
        private const val WAV_HEADER_BYTES = 44
        private const val BYTES_PER_SECOND_16K_MONO = AudioTrackExtractor.TARGET_SAMPLE_RATE * 2L
        private const val MAX_SINGLE_UPLOAD_BYTES = 18L * 1024L * 1024L

        private val parser = Json { ignoreUnknownKeys = true }

        internal fun normalizeTranscriptionEndpoint(rawUrl: String): String {
            val trimmed = rawUrl.trim().trimEnd('/')
            return if (trimmed.endsWith("/audio/transcriptions")) {
                trimmed
            } else if (trimmed.endsWith("/v1")) {
                "$trimmed/audio/transcriptions"
            } else {
                trimmed
            }
        }

        private fun findWavDataChunk(sourceWav: File): Pair<Long, Long> {
            val fileLen = sourceWav.length()
            if (fileLen <= WAV_HEADER_BYTES) return WAV_HEADER_BYTES.toLong() to 0L
            RandomAccessFile(sourceWav, "r").use { raf ->
                val header = ByteArray(12)
                raf.readFully(header)
                val isRiff = header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
                    header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte()
                if (isRiff) {
                    var pos = 12L
                    val chunkHeader = ByteArray(8)
                    while (pos + 8L <= fileLen) {
                        raf.seek(pos)
                        raf.readFully(chunkHeader)
                        val chunkLen = ((chunkHeader[4].toInt() and 0xff) or
                            ((chunkHeader[5].toInt() and 0xff) shl 8) or
                            ((chunkHeader[6].toInt() and 0xff) shl 16) or
                            ((chunkHeader[7].toInt() and 0xff) shl 24)).toLong() and 0xffffffffL
                        val isData = chunkHeader[0] == 'd'.code.toByte() && chunkHeader[1] == 'a'.code.toByte() &&
                            chunkHeader[2] == 't'.code.toByte() && chunkHeader[3] == 'a'.code.toByte()
                        if (isData) {
                            val dataOffset = pos + 8L
                            return dataOffset to minOf(chunkLen, (fileLen - dataOffset).coerceAtLeast(0L))
                        }
                        val nextPos = pos + 8L + chunkLen + (chunkLen and 1L)
                        if (nextPos <= pos) break
                        pos = nextPos
                    }
                }
            }
            return WAV_HEADER_BYTES.toLong() to (fileLen - WAV_HEADER_BYTES).coerceAtLeast(0L)
        }

        private fun split16kMonoWav(sourceWav: File, maxChunkBytes: Long): List<Pair<File, Long>> {
            val (dataOffset, totalPcmBytes) = findWavDataChunk(sourceWav)
            val maxPcmPerChunk = ((maxChunkBytes - WAV_HEADER_BYTES) / 2L) * 2L
            val result = mutableListOf<Pair<File, Long>>()
            val copyBuf = ByteArray(32 * 1024)
            FileInputStream(sourceWav).use { input ->
                var skipped = 0L
                while (skipped < dataOffset) {
                    val s = input.skip(dataOffset - skipped)
                    if (s <= 0) break
                    skipped += s
                }
                var pcmOffset = 0L
                var chunkIndex = 0
                while (pcmOffset < totalPcmBytes) {
                    val remaining = totalPcmBytes - pcmOffset
                    val chunkPcmBytes = minOf(maxPcmPerChunk, remaining).toInt()
                    val chunkFile = File(
                        sourceWav.parentFile,
                        "${sourceWav.nameWithoutExtension}_chunk_${chunkIndex}.wav",
                    )
                    FileOutputStream(chunkFile).use { out ->
                        out.write(
                            AudioTrackExtractor.buildMono16BitWavHeader(
                                chunkPcmBytes,
                                AudioTrackExtractor.TARGET_SAMPLE_RATE,
                            )
                        )
                        var written = 0
                        while (written < chunkPcmBytes) {
                            val toRead = minOf(copyBuf.size, chunkPcmBytes - written)
                            val read = input.read(copyBuf, 0, toRead)
                            if (read <= 0) break
                            out.write(copyBuf, 0, read)
                            written += read
                        }
                    }
                    val offsetMs = (pcmOffset * 1000L) / BYTES_PER_SECOND_16K_MONO
                    result += chunkFile to offsetMs
                    pcmOffset += chunkPcmBytes
                    chunkIndex++
                }
            }
            return result
        }

        /**
         * Parses Whisper / DashScope compatible `verbose_json` responses into Agclio [Transcript].
         * Falls back to segment-level interpolation when word-level timestamps are absent.
         */
        fun parseVerboseJson(rawJson: String, defaultLanguage: String = "zh"): Transcript {
            val root = parser.parseToJsonElement(rawJson).jsonObject
            val lang = root["language"]?.jsonPrimitive?.contentOrNull?.ifBlank { null }
                ?: defaultLanguage

            val tokens = mutableListOf<Token>()
            var incompleteWordTiming = false
            val words = root["words"] as? JsonArray
            if (words != null && words.isNotEmpty()) {
                for (item in words) {
                    val obj = item as? JsonObject ?: continue
                    val text = (obj["word"] ?: obj["text"])?.jsonPrimitive?.contentOrNull
                        ?.trim()
                        .orEmpty()
                    if (text.isEmpty()) continue
                    val start = obj["start"]?.jsonPrimitive?.doubleOrNull
                    val end = obj["end"]?.jsonPrimitive?.doubleOrNull
                    if (start == null || end == null || !start.isFinite() || !end.isFinite() ||
                        start < 0 || end <= start) {
                        incompleteWordTiming = true
                        continue
                    }
                    val startMs = (start * 1000).toLong()
                    val endMs = (end * 1000).toLong()
                    if (endMs <= startMs) {
                        incompleteWordTiming = true
                        continue
                    }
                    val conf = obj["confidence"]?.jsonPrimitive?.floatOrNull
                    tokens += Token(
                        id = tokens.size,
                        text = text,
                        startMs = startMs,
                        endMs = endMs,
                        kind = TokenKind.WORD,
                        deleted = false,
                        confidence = conf,
                        timingAccuracy = "observed_word",
                    )
                }
            }
            if (tokens.isEmpty() || incompleteWordTiming) {
                // Use one complete timed representation, not partial words plus duplicate segments.
                tokens.clear()
                // Segment-level fallback: distribute duration evenly across phrases/words/CJK chars.
                val segments = (root["segments"] as? JsonArray).orEmpty()
                var incompleteSegmentTiming = false
                for (segEl in segments) {
                    val seg = segEl as? JsonObject ?: continue
                    val segText = seg["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (segText.isEmpty()) continue
                    val segStart = seg["start"]?.jsonPrimitive?.doubleOrNull
                    val segEnd = seg["end"]?.jsonPrimitive?.doubleOrNull
                    if (segStart == null || segEnd == null || !segStart.isFinite() ||
                        !segEnd.isFinite() || segStart < 0 || segEnd <= segStart) {
                        incompleteSegmentTiming = true
                        continue
                    }
                    val segStartMs = (segStart * 1000).toLong()
                    val segEndMs = (segEnd * 1000).toLong()
                    val parts = splitRoughTokens(segText)
                    if (parts.isEmpty()) continue
                    val duration = segEndMs - segStartMs
                    if (duration <= 0) {
                        incompleteSegmentTiming = true
                        continue
                    }
                    val timedParts = if (duration < parts.size) listOf(segText) else parts
                    timedParts.forEachIndexed { idx, part ->
                        val s = segStartMs + duration * idx / timedParts.size
                        val e = segStartMs + duration * (idx + 1) / timedParts.size
                        if (e <= s) return@forEachIndexed
                        tokens += Token(
                            id = tokens.size,
                            text = part,
                            startMs = s,
                            endMs = e,
                            kind = TokenKind.WORD,
                            timingAccuracy = "estimated",
                        )
                    }
                }
                val returnedText = root["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (incompleteSegmentTiming || (tokens.isEmpty() && (incompleteWordTiming || returnedText.isNotBlank()))) {
                    throw IOException("ASR returned text without complete source timestamps")
                }
            }

            return Transcript(language = lang, tokens = tokens)
        }

        /**
         * Splits segment text into word/character-level fallback tokens, handling both
         * whitespace-delimited Latin text and unspaced CJK text cleanly.
         */
        internal fun splitRoughTokens(text: String): List<String> {
            val out = mutableListOf<String>()
            val latinBuf = StringBuilder()
            fun flushLatin() {
                if (latinBuf.isNotEmpty()) {
                    out += latinBuf.toString()
                    latinBuf.clear()
                }
            }
            for (ch in text) {
                when {
                    ch.isWhitespace() -> flushLatin()
                    Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.HAN -> {
                        flushLatin()
                        out += ch.toString()
                    }
                    ch in "，。！？、；：,.;!?" -> {
                        flushLatin()
                        if (out.isNotEmpty()) {
                            out[out.lastIndex] = out.last() + ch
                        } else {
                            out += ch.toString()
                        }
                    }
                    else -> latinBuf.append(ch)
                }
            }
            flushLatin()
            return out
        }

        private fun defaultClient(): OkHttpClient = SharedHttpClient.root.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .callTimeout(210, TimeUnit.SECONDS)
            .build()
    }
}

