package com.agclio.core.video

import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Each provider returns the same 24 kHz mono PCM16 WAV. Write one cue at a time, preserving silent gaps. */
internal suspend fun alignedDubbing(
    plan: EditPlan,
    script: String,
    output: File,
    speed: Float,
    synthesize: suspend (String, Float, File) -> VideoVoiceoverSynthesizer.VoiceoverResult,
): VideoVoiceoverSynthesizer.VoiceoverResult = withContext(Dispatchers.IO) {
    val lines = script.trim().lines().map { it.trim() }
    require(plan.captions.isNotEmpty() && lines.size == plan.captions.size && lines.none { it.isEmpty() }) {
        "逐句配音需要每条字幕对应一行译文"
    }
    val bytesPerMs = VideoVoiceoverSynthesizer.SAMPLE_RATE_HZ * VideoVoiceoverSynthesizer.BYTES_PER_SAMPLE / 1000L
    val duration = plan.stats.outputDurationMs
    require(duration in 1L..((Int.MAX_VALUE - 44) / bytesPerMs)) { "配音长度超过单个 WAV 文件容量" }
    val length = (duration * bytesPerMs).toInt()
    val tokens = mutableListOf<Token>()
    output.parentFile?.mkdirs()
    val part = File.createTempFile("dub_", ".wav", output.parentFile)
    try {
        RandomAccessFile(output, "rw").use { wav ->
            wav.setLength(0)
            wav.write(VideoVoiceoverSynthesizer.buildWavHeader(length))
            wav.setLength(44L + length)
            plan.captions.forEachIndexed { index, cue ->
                currentCoroutineContext().ensureActive()
                val window = cue.outEndMs - cue.outStartMs
                require(window > 0 && cue.outStartMs >= (tokens.lastOrNull()?.endMs ?: 0L) && cue.outEndMs <= duration)
                val maxBytes = window * bytesPerMs
                val line = lines[index]
                synthesize(line, speed, part)
                val size = part.length() - 44L
                if (size > maxBytes) {
                    val faster = (speed * size / maxBytes * 1.04f).coerceAtMost(1.8f)
                    if (faster > speed) synthesize(line, faster, part)
                }
                val actual = part.length() - 44L
                check(actual in 1L..maxBytes) {
                    "第 ${cue.index} 句配音 ${actual / bytesPerMs}ms，目标 ${window}ms，请缩短该句译文"
                }
                wav.seek(44L + cue.outStartMs * bytesPerMs)
                part.inputStream().use { input ->
                    java.io.DataInputStream(input).readFully(ByteArray(44))
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        wav.write(buffer, 0, n)
                    }
                }
                tokens += Token(
                    id = index, text = line, startMs = cue.outStartMs,
                    endMs = cue.outStartMs + (actual + bytesPerMs - 1) / bytesPerMs,
                    timingAccuracy = "tts_exact",
                )
            }
        }
        val uri = Uri.fromFile(output).toString()
        VideoVoiceoverSynthesizer.VoiceoverResult(
            output, uri, MediaProbe(duration, 0, 0, fps = 0f, fileName = output.name, contentUri = uri),
            Transcript(language = "und", tokens = tokens), "逐句配音",
        )
    } finally {
        part.delete()
    }
}
