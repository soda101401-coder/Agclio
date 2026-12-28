package com.agclio.core.video

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Pure-Kotlin 16 kHz mono 16-bit PCM energy-based Voice Activity Detector (VAD) fallback.
 *
 * When neither on-device SenseVoice nor Cloud ASR is available, this detector still analyzes
 * the extracted 16 kHz WAV track with O(frames) memory and emits alternating speech (`WORD`
 * with empty caption text) and `SILENCE` tokens so Rust's `agclio-video-plan` engine can
 * automatically trim dead air and long pauses without generating placeholder subtitles.
 */
object LocalSilenceVadFallback {

    private const val WAV_HEADER_BYTES = 44
    private const val FRAME_MS = 20L
    private const val MIN_SILENCE_MS = 350L
    private const val MIN_SPEECH_MS = 120L
    private const val HANGOVER_FRAMES = 8 // 160 ms tail padding after speech drops
    private const val NOISE_FLOOR_OFFSET_DB = 10.0
    private const val MIN_SPEECH_THRESHOLD_DBFS = -40.0
    private const val MAX_SPEECH_THRESHOLD_DBFS = -24.0

    suspend fun detectSpeechAndSilence(
        wavFile: File,
        sampleRate: Int = AudioTrackExtractor.TARGET_SAMPLE_RATE,
        language: String = "zh",
    ): Transcript = withContext(Dispatchers.IO) {
        if (!wavFile.exists() || wavFile.length() <= WAV_HEADER_BYTES) {
            return@withContext Transcript(language = language, tokens = emptyList())
        }

        val samplesPerFrame = ((sampleRate * FRAME_MS) / 1000L).toInt().coerceAtLeast(1)
        val bytesPerFrame = samplesPerFrame * 2
        var totalSamples = 0L
        val frameDbfs = ArrayList<Double>(2048)

        BufferedInputStream(FileInputStream(wavFile), 16 * 1024).use { input ->
            var skipped = 0L
            while (skipped < WAV_HEADER_BYTES) {
                val n = input.skip(WAV_HEADER_BYTES - skipped)
                if (n <= 0L) break
                skipped += n
            }

            val buffer = ByteArray(bytesPerFrame)
            while (true) {
                coroutineContext.ensureActive()
                var offset = 0
                while (offset < bytesPerFrame) {
                    val read = input.read(buffer, offset, bytesPerFrame - offset)
                    if (read <= 0) break
                    offset += read
                }
                if (offset < 2) break
                val sampleCount = offset / 2
                totalSamples += sampleCount
                var sumSquares = 0.0
                var i = 0
                while (i + 1 < offset) {
                    val lo = buffer[i].toInt() and 0xFF
                    val hi = buffer[i + 1].toInt()
                    val sample = ((hi shl 8) or lo).toDouble()
                    sumSquares += sample * sample
                    i += 2
                }
                val rms = sqrt(sumSquares / sampleCount.toDouble())
                val dbfs = if (rms <= 1e-6) -120.0 else 20.0 * log10(rms / 32768.0)
                frameDbfs.add(dbfs)
            }
        }

        if (frameDbfs.isEmpty()) {
            return@withContext Transcript(language = language, tokens = emptyList())
        }

        val sorted = frameDbfs.sorted()
        val noiseFloorIdx = ((sorted.size - 1) * 0.15).toInt().coerceIn(0, sorted.lastIndex)
        val noiseFloorDb = sorted[noiseFloorIdx].coerceIn(-60.0, -34.0)
        val speechThresholdDb = (noiseFloorDb + NOISE_FLOOR_OFFSET_DB)
            .coerceIn(MIN_SPEECH_THRESHOLD_DBFS, MAX_SPEECH_THRESHOLD_DBFS)

        // Apply hysteresis hangover so brief intra-syllable dips remain continuous speech.
        val isSpeech = BooleanArray(frameDbfs.size)
        var hangover = 0
        for (idx in frameDbfs.indices) {
            if (frameDbfs[idx] >= speechThresholdDb) {
                isSpeech[idx] = true
                hangover = HANGOVER_FRAMES
            } else if (hangover > 0) {
                isSpeech[idx] = true
                hangover -= 1
            } else {
                isSpeech[idx] = false
            }
        }

        // Collapse raw frames into runs.
        data class Run(val speech: Boolean, val startMs: Long, val endMs: Long)
        val rawRuns = ArrayList<Run>()
        var runStart = 0
        for (idx in 1..isSpeech.size) {
            if (idx == isSpeech.size || isSpeech[idx] != isSpeech[runStart]) {
                rawRuns.add(
                    Run(
                        speech = isSpeech[runStart],
                        startMs = minOf(runStart.toLong() * samplesPerFrame, totalSamples) * 1000 / sampleRate,
                        endMs = minOf(idx.toLong() * samplesPerFrame, totalSamples) * 1000 / sampleRate,
                    )
                )
                runStart = idx
            }
        }

        // Absorb micro-silences (< MIN_SILENCE_MS) into surrounding speech and filter micro-clicks.
        val mergedRuns = ArrayList<Run>()
        for (run in rawRuns) {
            val dur = run.endMs - run.startMs
            val effectiveSpeech = when {
                !run.speech && dur < MIN_SILENCE_MS -> true
                run.speech && dur < MIN_SPEECH_MS -> false
                else -> run.speech
            }
            val prev = mergedRuns.lastOrNull()
            if (prev != null && prev.speech == effectiveSpeech) {
                mergedRuns[mergedRuns.lastIndex] = prev.copy(endMs = run.endMs)
            } else {
                mergedRuns.add(run.copy(speech = effectiveSpeech))
            }
        }

        // If the entire recording resolved to a single uninterrupted speech span, return empty
        // so Rust planner preserves the full source untouched.
        if (mergedRuns.size <= 1 && mergedRuns.firstOrNull()?.speech == true) {
            return@withContext Transcript(language = language, tokens = emptyList())
        }

        val tokens = mergedRuns.filter { it.endMs > it.startMs }.mapIndexed { idx, run ->
            if (run.speech) {
                Token(
                    id = idx,
                    text = "",
                    startMs = run.startMs,
                    endMs = run.endMs,
                    timingAccuracy = "vad",
                    kind = TokenKind.WORD,
                    reason = "vad_speech",
                )
            } else {
                Token(
                    id = idx,
                    text = "",
                    startMs = run.startMs,
                    endMs = run.endMs,
                    timingAccuracy = "vad",
                    kind = TokenKind.SILENCE,
                    reason = "vad_silence",
                )
            }
        }

        Transcript(language = language, tokens = tokens)
    }
}

