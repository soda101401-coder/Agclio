package com.agclio.core.video

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Native Android microphone voiceover recorder writing clean 16-bit mono RIFF WAV files
 * directly under `filesDir/video_imports/video-voiceovers/`, emitting live RMS amplitude (0..1) and
 * elapsed duration for in-app dubbing UI. Zero third-party dependencies.
 */
class VideoVoiceoverRecorder(
    private val scope: CoroutineScope,
) {
    data class RecordingState(
        val isRecording: Boolean = false,
        val elapsedMs: Long = 0L,
        val amplitude: Float = 0f,
    )

    data class RecordedClip(
        val file: File,
        val durationMs: Long,
        val sampleRate: Int,
    )

    private val _status = MutableStateFlow(RecordingState())
    val status: StateFlow<RecordingState> = _status.asStateFlow()

    @Volatile
    private var activeRecorder: AudioRecord? = null
    private var recordJob: Job? = null
    private var currentFile: File? = null
    private var currentSampleRate: Int = 48_000
    private var pcmBytesWritten: Long = 0L

    fun start(context: Context): Result<File> {
        if (_status.value.isRecording) {
            return Result.failure(IllegalStateException("正在录音中"))
        }
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            return Result.failure(SecurityException("请先授予麦克风权限"))
        }

        val (recorder, sampleRate, minBufBytes) = createRecorder()
            ?: return Result.failure(IllegalStateException("无法初始化麦克风录音器"))

        val outDir = VideoMediaFolder.RECORDING.directory(context.applicationContext).apply { mkdirs() }
        val outFile = File(outDir, "mic_${System.currentTimeMillis()}.wav")

        return try {
            RandomAccessFile(outFile, "rw").use { raf ->
                raf.setLength(0L)
                raf.write(buildWavHeader(sampleRate = sampleRate, pcmDataBytes = 0L))
            }
            recorder.startRecording()
            activeRecorder = recorder
            currentFile = outFile
            currentSampleRate = sampleRate
            pcmBytesWritten = 0L
            _status.value = RecordingState(isRecording = true, elapsedMs = 0L, amplitude = 0f)

            recordJob = scope.launch(Dispatchers.IO) {
                val readShorts = ShortArray((minBufBytes / 2).coerceAtLeast(1024))
                val byteBuf = ByteArray(readShorts.size * 2)
                var totalBytes = 0L
                val startWallMs = System.currentTimeMillis()
                try {
                    RandomAccessFile(outFile, "rw").use { raf ->
                        raf.seek(44L)
                        while (isActive && activeRecorder === recorder) {
                            val read = recorder.read(readShorts, 0, readShorts.size)
                            if (read <= 0) continue
                            var sumSq = 0.0
                            for (i in 0 until read) {
                                val s = readShorts[i].toInt()
                                sumSq += (s * s).toDouble()
                                byteBuf[i * 2] = (s and 0xFF).toByte()
                                byteBuf[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
                            }
                            raf.write(byteBuf, 0, read * 2)
                            totalBytes += read * 2L
                            pcmBytesWritten = totalBytes
                            val rms = sqrt(sumSq / read.coerceAtLeast(1)) / 32768.0
                            val normalized = min(1f, (rms * 4.2).toFloat())
                            val elapsed = ((totalBytes * 1000L) / (sampleRate.toLong() * 2L))
                                .coerceAtLeast(System.currentTimeMillis() - startWallMs)
                            _status.value = RecordingState(
                                isRecording = true,
                                elapsedMs = elapsed,
                                amplitude = normalized,
                            )
                        }
                        // Patch final WAV header sizes
                        raf.seek(0L)
                        raf.write(buildWavHeader(sampleRate = sampleRate, pcmDataBytes = totalBytes))
                    }
                } catch (_: Exception) {
                    // Caller inspects stop() result and file length.
                }
            }
            Result.success(outFile)
        } catch (err: Exception) {
            runCatching { recorder.release() }
            runCatching { outFile.delete() }
            activeRecorder = null
            currentFile = null
            _status.value = RecordingState()
            Result.failure(err)
        }
    }

    suspend fun stop(): RecordedClip? = withContext(Dispatchers.IO) {
        val recorder = activeRecorder
        val job = recordJob
        val file = currentFile
        val sampleRate = currentSampleRate
        activeRecorder = null
        recordJob = null
        currentFile = null

        runCatching { recorder?.stop() }
        job?.join()
        runCatching { recorder?.release() }

        val finalBytes = pcmBytesWritten
        _status.value = RecordingState(isRecording = false, elapsedMs = 0L, amplitude = 0f)

        if (file == null || !file.isFile || finalBytes < sampleRate / 5L * 2L) {
            runCatching { file?.delete() }
            return@withContext null
        }
        val durationMs = ((finalBytes * 1000L) / (sampleRate.toLong() * 2L)).coerceAtLeast(200L)
        RecordedClip(file = file, durationMs = durationMs, sampleRate = sampleRate)
    }

    fun cancel() {
        val recorder = activeRecorder
        val job = recordJob
        val file = currentFile
        activeRecorder = null
        recordJob = null
        currentFile = null
        runCatching { recorder?.stop() }
        job?.cancel()
        runCatching { recorder?.release() }
        runCatching { file?.delete() }
        _status.value = RecordingState()
    }

    private fun createRecorder(): Triple<AudioRecord, Int, Int>? {
        val rates = intArrayOf(48_000, 44_100, 16_000)
        for (rate in rates) {
            val minBuf = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) continue
            val bufSize = (minBuf * 2).coerceAtLeast(4096)
            val rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize,
                )
            } catch (_: Exception) {
                null
            }
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return Triple(rec, rate, bufSize)
            }
            runCatching { rec?.release() }
        }
        return null
    }

    private fun buildWavHeader(sampleRate: Int, pcmDataBytes: Long): ByteArray {
        val header = ByteArray(44)
        val totalDataLen = (pcmDataBytes + 36L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val dataLen = pcmDataBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val byteRate = sampleRate * 2
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        writeLeInt(header, 4, totalDataLen)
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        writeLeInt(header, 16, 16)
        writeLeShort(header, 20, 1) // PCM
        writeLeShort(header, 22, 1) // Mono
        writeLeInt(header, 24, sampleRate)
        writeLeInt(header, 28, byteRate)
        writeLeShort(header, 32, 2) // Block align
        writeLeShort(header, 34, 16) // Bits per sample
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        writeLeInt(header, 40, dataLen)
        return header
    }

    private fun writeLeInt(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun writeLeShort(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }
}
