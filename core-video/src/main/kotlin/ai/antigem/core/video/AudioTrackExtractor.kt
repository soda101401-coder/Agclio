package ai.antigem.core.video

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.log10

/**
 * Pure-Android 16 kHz mono 16-bit PCM WAV extractor using `MediaExtractor` + `MediaCodec`.
 *
 * Streams resampled PCM directly to disk with O(1) heap usage (~16 KB buffer) rather than
 * buffering the entire audio track in RAM, and enforces a `-60.0 dBFS` silence guard so
 * silent recordings never waste cloud ASR quota.
 */
object AudioTrackExtractor {

    const val TARGET_SAMPLE_RATE = 16_000
    const val SILENCE_THRESHOLD_DBFS = -60.0
    private const val WAV_HEADER_BYTES = 44
    private const val IO_CHUNK_BYTES = 8192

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

    suspend fun extractTo16kMonoWav(
        context: Context,
        uri: Uri,
        outputWav: File,
    ): Result = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var raf: RandomAccessFile? = null
        var succeeded = false
        try {
            extractor.setDataSource(context.applicationContext, uri, null)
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
            val mime = audioFormat.getString(MediaFormat.KEY_MIME)
                ?: return@withContext Result.NoAudioTrack
            var srcSampleRate = audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var srcChannels = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(audioFormat, null, null, 0)
                start()
            }

            outputWav.parentFile?.mkdirs()
            if (outputWav.exists()) outputWav.delete()
            raf = RandomAccessFile(outputWav, "rw").apply {
                // Reserve 44 bytes for the RIFF/WAVE header, patched once streaming finishes.
                write(ByteArray(WAV_HEADER_BYTES))
            }

            val ioBuf = ByteArray(IO_CHUNK_BYTES)
            var ioPos = 0
            var totalDataBytes = 0L
            var maxAbsSample = 0
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var resamplePhase = 0.0
            var prevMonoSample = 0f

            fun flushIoBuf() {
                if (ioPos > 0) {
                    raf?.write(ioBuf, 0, ioPos)
                    totalDataBytes += ioPos
                    ioPos = 0
                }
            }

            while (!outputDone) {
                coroutineContext.ensureActive()

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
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
                            srcSampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val shortBuf = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val frameCount = shortBuf.remaining() / srcChannels
                            val step = srcSampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()

                            val mono = FloatArray(frameCount)
                            for (f in 0 until frameCount) {
                                var sum = 0f
                                for (c in 0 until srcChannels) {
                                    sum += shortBuf.get().toFloat()
                                }
                                mono[f] = sum / srcChannels
                            }

                            var pos = resamplePhase
                            while (pos < frameCount) {
                                val idx = pos.toInt()
                                val frac = (pos - idx).toFloat()
                                val s0 = if (idx == 0) prevMonoSample else mono[idx - 1]
                                val s1 = mono[idx]
                                val sample = (s0 + (s1 - s0) * frac)
                                    .toInt()
                                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                val absVal = abs(sample)
                                if (absVal > maxAbsSample) maxAbsSample = absVal
                                if (ioPos + 2 > ioBuf.size) flushIoBuf()
                                ioBuf[ioPos++] = (sample and 0xFF).toByte()
                                ioBuf[ioPos++] = ((sample ushr 8) and 0xFF).toByte()
                                pos += step
                            }
                            resamplePhase = pos - frameCount
                            if (frameCount > 0) {
                                prevMonoSample = mono[frameCount - 1]
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            flushIoBuf()
            val sampleCount = totalDataBytes / 2L
            val durationMs = (sampleCount * 1000L) / TARGET_SAMPLE_RATE
            val peakDbfs = computePeakDbfs(maxAbsSample)

            if (peakDbfs < SILENCE_THRESHOLD_DBFS || sampleCount == 0L) {
                return@withContext Result.Silent(peakDbfs = peakDbfs, durationMs = durationMs)
            }

            // Patch RIFF/WAVE header in place at offset 0.
            raf.seek(0L)
            raf.write(buildMono16BitWavHeader(totalDataBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), TARGET_SAMPLE_RATE))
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

    private fun buildMono16BitWavHeader(dataSize: Int, sampleRate: Int): ByteArray {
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
