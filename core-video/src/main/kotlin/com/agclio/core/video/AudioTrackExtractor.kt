package com.agclio.core.video

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Pure-Android 16 kHz mono 16-bit PCM WAV extractor using `MediaExtractor` + `MediaCodec`.
 *
 * Supports both `PCM_16BIT` and `PCM_FLOAT` decoder outputs, applies a 2-pole Butterworth
 * low-pass anti-aliasing filter before downsampling to 16 kHz, streams directly to disk
 * with O(1) heap usage, and enforces a `-60.0 dBFS` silence guard.
 */
object AudioTrackExtractor {

    const val TARGET_SAMPLE_RATE = 16_000
    const val SILENCE_THRESHOLD_DBFS = -60.0
    private const val WAV_HEADER_BYTES = 44
    private const val IO_CHUNK_BYTES = 8192
    private const val ANTI_ALIAS_CUTOFF_HZ = 7_200.0

    sealed interface Result {
        data object NoAudioTrack : Result
        data class Silent(val peakDbfs: Double, val durationMs: Long) : Result
        data class Extracted(
            val wavFile: File,
            val sampleRate: Int,
            val durationMs: Long,
            val peakDbfs: Double,
        ) : Result
    }

    /** 2-pole Butterworth biquad low-pass filter to prevent aliasing during decimation. */
    private class LowPassBiquad(sampleRate: Int, cutoffHz: Double) {
        private val b0: Float
        private val b1: Float
        private val b2: Float
        private val a1: Float
        private val a2: Float
        private var z1 = 0f
        private var z2 = 0f

        init {
            val clampedCutoff = cutoffHz.coerceIn(200.0, sampleRate * 0.45)
            val k = tan(PI * clampedCutoff / sampleRate.toDouble())
            val k2 = k * k
            val norm = 1.0 / (1.0 + sqrt(2.0) * k + k2)
            b0 = (k2 * norm).toFloat()
            b1 = (2.0 * b0).toFloat()
            b2 = b0
            a1 = (2.0 * (k2 - 1.0) * norm).toFloat()
            a2 = ((1.0 - sqrt(2.0) * k + k2) * norm).toFloat()
        }

        fun process(x: Float): Float {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
    }

    suspend fun extractTo16kMonoWav(
        context: Context,
        uri: Uri,
        outputWav: File,
        sourceDurationMs: Long? = null,
        startMs: Long = 0,
        endMs: Long? = null,
        sourceFd: java.io.FileDescriptor? = null,
    ): Result = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var raf: RandomAccessFile? = null
        var succeeded = false
        try {
            if (sourceFd != null) extractor.setDataSource(sourceFd)
            else extractor.setDataSource(context.applicationContext, uri, null)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) {
                return@withContext Result.NoAudioTrack
            }

            extractor.selectTrack(audioTrackIndex)
            val actualDuration = sourceDurationMs ?: if (sourceFd != null && audioFormat.containsKey(MediaFormat.KEY_DURATION))
                audioFormat.getLong(MediaFormat.KEY_DURATION).takeIf { it > 0 }?.div(1000) else null
            val end = endMs?.let { requested ->
                require(startMs >= 0 && requested > startMs && requested <= Long.MAX_VALUE / 1000)
                minOf(requested, actualDuration ?: requested).also {
                    require(it > startMs) { "试听起点超出素材时长" }
                }
            }
            val originUs = if (end == null) 0L else startMs * 1000
            val stopUs = end?.times(1000L)
            val durationLimit = end?.minus(startMs) ?: actualDuration
            if (originUs > 0L) extractor.seekTo(originUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val mime = audioFormat.getString(MediaFormat.KEY_MIME)
                ?: return@withContext Result.NoAudioTrack
            var srcSampleRate = if (audioFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                48_000
            }.coerceAtLeast(8_000)
            var srcChannels = if (audioFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                1
            }.coerceAtLeast(1)
            var pcmEncoding = if (audioFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                audioFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(audioFormat, null, null, 0)
                start()
            }

            outputWav.parentFile?.mkdirs()
            if (outputWav.exists()) outputWav.delete()
            raf = RandomAccessFile(outputWav, "rw").apply {
                write(ByteArray(WAV_HEADER_BYTES))
            }

            val ioBuf = ByteArray(IO_CHUNK_BYTES)
            var ioPos = 0
            var totalDataBytes = 0L
            var maxAbsSample = 0
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val timeline = AudioPtsTimeline(durationLimit)
            var decodedFrames = 0L
            var emittedFrames = 0L
            var previousEndUs: Double? = null
            var monoScratch = FloatArray(4096)
            var lpf: LowPassBiquad? = if (srcSampleRate > TARGET_SAMPLE_RATE) {
                LowPassBiquad(srcSampleRate, ANTI_ALIAS_CUTOFF_HZ)
            } else {
                null
            }

            fun flushIoBuf() {
                if (ioPos > 0) {
                    raf?.write(ioBuf, 0, ioPos)
                    totalDataBytes += ioPos
                    ioPos = 0
                }
            }

            val zeros = ByteArray(IO_CHUNK_BYTES)
            fun writeSilence(frames: Long) {
                flushIoBuf()
                var bytes = frames * 2
                while (bytes > 0) {
                    coroutineContext.ensureActive()
                    val count = minOf(bytes, zeros.size.toLong()).toInt()
                    raf?.write(zeros, 0, count)
                    bytes -= count
                    totalDataBytes += count
                }
            }

            while (!outputDone) {
                coroutineContext.ensureActive()

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(2_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = if (stopUs != null && extractor.sampleTime >= stopUs) -1
                                else extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(
                                    inIdx, 0, sampleSize, extractor.sampleTime, 0
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFmt = codec.outputFormat
                        if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcSampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = newFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                        lpf = if (srcSampleRate > TARGET_SAMPLE_RATE) {
                            LowPassBiquad(srcSampleRate, ANTI_ALIAS_CUTOFF_HZ)
                        } else {
                            null
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0 &&
                            bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val slice = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN)

                            val pts = bufferInfo.presentationTimeUs - originUs
                            if (previousEndUs?.let { abs(pts - it) > 2_000.0 } == true) {
                                lpf = if (srcSampleRate > TARGET_SAMPLE_RATE) LowPassBiquad(srcSampleRate, ANTI_ALIAS_CUTOFF_HZ) else null
                            }
                            val frameCount = when (pcmEncoding) {
                                AudioFormat.ENCODING_PCM_16BIT -> {
                                    val sb = slice.asShortBuffer()
                                    val count = sb.remaining() / srcChannels
                                    if (monoScratch.size < count) monoScratch = FloatArray(count)
                                    for (f in 0 until count) {
                                        var sum = 0f
                                        for (c in 0 until srcChannels) {
                                            sum += sb.get().toFloat()
                                        }
                                        val raw = sum / srcChannels
                                        monoScratch[f] = lpf?.process(raw) ?: raw
                                    }
                                    count
                                }
                                AudioFormat.ENCODING_PCM_FLOAT -> {
                                    val fb = slice.asFloatBuffer()
                                    val count = fb.remaining() / srcChannels
                                    if (monoScratch.size < count) monoScratch = FloatArray(count)
                                    for (f in 0 until count) {
                                        var sum = 0f
                                        for (c in 0 until srcChannels) {
                                            sum += fb.get()
                                        }
                                        val raw = (sum / srcChannels) * 32767f
                                        monoScratch[f] = lpf?.process(raw) ?: raw
                                    }
                                    count
                                }
                                else -> throw IOException("不支持的解码 PCM 格式: $pcmEncoding")
                            }

                            if (frameCount > 0) {
                                decodedFrames += frameCount
                                val span = timeline.append(pts, frameCount, srcSampleRate)
                                if (span.gap > 0) writeSilence(span.gap)
                                for (outputIndex in span.start until span.end) {
                                    val pos = span.sourceIndex(outputIndex, srcSampleRate).coerceIn(0.0, (frameCount - 1).toDouble())
                                    val idx = pos.toInt()
                                    val frac = (pos - idx).toFloat()
                                    val s0 = monoScratch[idx]
                                    val s1 = monoScratch[minOf(idx + 1, frameCount - 1)]
                                    val sample = (s0 + (s1 - s0) * frac).toInt()
                                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                    maxAbsSample = maxOf(maxAbsSample, abs(sample))
                                    if (ioPos + 2 > ioBuf.size) flushIoBuf()
                                    ioBuf[ioPos++] = (sample and 0xFF).toByte()
                                    ioBuf[ioPos++] = ((sample ushr 8) and 0xFF).toByte()
                                    emittedFrames++
                                }
                                previousEndUs = pts + frameCount * 1_000_000.0 / srcSampleRate
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            if (decodedFrames > 0 && emittedFrames == 0L) throw IOException("Audio PTS outside source timeline")
            if (sourceDurationMs != null && emittedFrames > 0) writeSilence(timeline.trailingFrames())
            flushIoBuf()
            val sampleCount = totalDataBytes / 2L
            val durationMs = (sampleCount * 1000L) / TARGET_SAMPLE_RATE
            val peakDbfs = computePeakDbfs(maxAbsSample)

            if ((end == null && peakDbfs < SILENCE_THRESHOLD_DBFS) || sampleCount == 0L) {
                return@withContext Result.Silent(peakDbfs = peakDbfs, durationMs = durationMs)
            }

            raf.seek(0L)
            raf.write(
                buildMono16BitWavHeader(
                    totalDataBytes.toInt(),
                    TARGET_SAMPLE_RATE,
                )
            )
            succeeded = true
            Result.Extracted(
                wavFile = outputWav,
                sampleRate = TARGET_SAMPLE_RATE,
                durationMs = durationMs,
                peakDbfs = peakDbfs,
            )
        } finally {
            runCatching { raf?.close() }
            if (!succeeded) {
                runCatching { outputWav.delete() }
            }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    internal fun computePeakDbfs(maxAbsPcm16: Int): Double {
        if (maxAbsPcm16 <= 0) return -120.0
        val normalized = (maxAbsPcm16.toDouble() / 32768.0).coerceAtMost(1.0)
        return 20.0 * log10(normalized)
    }

    internal fun buildMono16BitWavHeader(dataSize: Int, sampleRate: Int): ByteArray {
        val chunkSize = 36 + dataSize
        val byteRate = sampleRate * 2
        val header = ByteArray(WAV_HEADER_BYTES)

        fun putAscii(offset: Int, text: String) {
            for (i in text.indices) header[offset + i] = text[i].code.toByte()
        }
        fun putIntLE(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            header[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            header[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }
        fun putShortLE(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        }

        putAscii(0, "RIFF")
        putIntLE(4, chunkSize)
        putAscii(8, "WAVE")
        putAscii(12, "fmt ")
        putIntLE(16, 16)
        putShortLE(20, 1)
        putShortLE(22, 1)
        putIntLE(24, sampleRate)
        putIntLE(28, byteRate)
        putShortLE(32, 2)
        putShortLE(34, 16)
        putAscii(36, "data")
        putIntLE(40, dataSize)
        return header
    }
}

