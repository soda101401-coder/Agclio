package com.agclio.core.video

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.DelicateCoroutinesApi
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
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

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
        val error: String? = null,
    )

    data class RecordedClip(
        val file: File,
        val durationMs: Long,
        val sampleRate: Int,
    )

    private val _status = MutableStateFlow(RecordingState())
    val status: StateFlow<RecordingState> = _status.asStateFlow()

    private class Session(val recorder: AudioRecord, val file: File, val sampleRate: Int) {
        @Volatile var stopping = false
        @Volatile var discard = false
        val stopReceipt = CompletableDeferred<Boolean>()
        lateinit var job: Job
        @Volatile var result: Result<RecordedClip>? = null
    }
    private val lock = Any()
    private var active: Session? = null

    @OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
    fun start(context: Context): Result<File> = synchronized(lock) {
        if (active != null) return@synchronized Result.failure(IllegalStateException("正在录音中"))
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return@synchronized Result.failure(SecurityException("请先授予麦克风权限"))
        val (recorder, sampleRate, minBufBytes) = createRecorder()
            ?: return@synchronized Result.failure(IllegalStateException("无法初始化麦克风录音器"))

        val outFile = File(VideoMediaFolder.RECORDING.directory(context.applicationContext),
            "mic_${UUID.randomUUID()}.wav")
        try {
            check(outFile.parentFile?.let { it.isDirectory || it.mkdirs() } == true) { "无法创建录音目录" }
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "麦克风未开始录音" }
            val session = Session(recorder, outFile, sampleRate)
            active = session
            _status.value = RecordingState(isRecording = true)
            session.job = scope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
                try {
                    val readShorts = ShortArray((minBufBytes / 2).coerceAtLeast(1024))
                    val clip = RandomAccessFile(outFile, "rw").use { raf ->
                        captureVoiceoverWav(
                            sampleRate = sampleRate,
                            samples = readShorts,
                            keepReading = { isActive && !session.stopping && !session.discard },
                            read = { recorder.read(it, 0, it.size) },
                            zeroRead = { delay(10L) },
                            sink = RandomAccessVoiceoverSink(raf),
                            confirmedStop = {
                                session.stopping && session.stopReceipt.await() && !session.discard
                            },
                            onProgress = { bytes, rms ->
                                synchronized(lock) {
                                    if (active === session && !session.stopping) {
                                        _status.value = RecordingState(true, bytes * 1000L / (sampleRate * 2L), rms)
                                    }
                                }
                            },
                        )
                    }
                    // Validate the closed file, not an in-memory byte counter.
                    check(session.stopping && !session.discard && isActive) { "录音已中断" }
                    check(validateVoiceoverWav(outFile, sampleRate, clip)) { "录音文件未完整写入" }
                    session.result = Result.success(RecordedClip(outFile, clip * 1000L / (sampleRate * 2L), sampleRate))
                } catch (err: Exception) {
                    session.result = Result.failure(err)
                    if (err is CancellationException) throw err
                } finally {
                    runCatching { recorder.stop() }
                    runCatching { recorder.release() }
                    synchronized(lock) {
                        if (session.discard || session.result?.isSuccess != true) outFile.delete()
                        if (active === session) {
                            active = null
                            _status.value = RecordingState(error = if (!session.discard)
                                session.result?.exceptionOrNull()?.message else null)
                        }
                    }
                }
            }
            Result.success(outFile)
        } catch (err: Exception) {
            runCatching { recorder.release() }
            outFile.delete()
            active = null
            _status.value = RecordingState(error = err.message)
            Result.failure(err)
        }
    }

    suspend fun stop(): Result<RecordedClip> = withContext(Dispatchers.IO) {
        val session = synchronized(lock) {
            active?.also { it.stopping = true }
        } ?: return@withContext Result.failure(IllegalStateException(_status.value.error ?: "没有正在录制的片段"))
        val stopped = runCatching { session.recorder.stop() }.isSuccess
        session.stopReceipt.complete(stopped)
        session.job.join()
        session.result ?: Result.failure(IllegalStateException("录音未完成"))
    }

    fun cancel() {
        val session = synchronized(lock) {
            active?.also { it.discard = true; it.stopping = true }
        } ?: return
        session.stopReceipt.complete(false)
        runCatching { session.recorder.stop() }
        session.job.cancel()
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

}
