package com.agclio.core.video

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.agclio.data.local.AppVoiceModels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class StemApplyMode {
    KEEP_VOCALS_ONLY,
    KEEP_BGM_ONLY,
    SPLIT_BOTH_TRACKS,
}

data class StemSeparationResult(
    val vocalsFile: File,
    val accompanimentFile: File,
    val vocalsProbe: MediaProbe,
    val accompanimentProbe: MediaProbe,
    val durationMs: Long,
    val sampleRate: Int = StemSeparatorEngine.TARGET_SAMPLE_RATE,
)

/**
 * On-device Spleeter 2-stems FP16 vocal & accompaniment separator powered by ONNX Runtime.
 *
 * Mirrors the exact STFT / Wiener-mask / ISTFT pipeline from `sherpa-onnx`
 * (`offline-source-separation-spleeter-impl.h`):
 * - Resamples input audio to 44,100 Hz stereo float PCM
 * - Computes `n_fft = 4096`, `hop = 1024`, periodic Hann window, center reflect-padded STFT
 * - Runs `[2, 1, 512, 1024]` magnitude chunks through `vocals.fp16.onnx` & `accompaniment.fp16.onnx`
 * - Applies Wiener ratio masks (`v^2 / (v^2 + a^2 + 1e-10)`) and overlap-add ISTFT
 * - Saves persistent 44.1 kHz 16-bit stereo WAV stems under `filesDir/video_imports/video-stems/`
 */
object StemSeparatorEngine {
    const val TARGET_SAMPLE_RATE = 44_100
    private const val N_FFT = 4096
    private const val HOP_LENGTH = 1024
    private const val FFT_BINS = N_FFT / 2 + 1 // 2049
    private const val MODEL_BINS = 1024
    private const val CHUNK_FRAMES = 512
    private const val WIENER_EPS = 1e-10f

    suspend fun separate(
        context: Context,
        sourceUri: Uri,
        stemPrefix: String = "stem_${System.currentTimeMillis()}",
        onProgress: (Float) -> Unit = {},
    ): StemSeparationResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val modelPair = AppVoiceModels.spleeterModelFiles(app)
            ?: throw IllegalStateException("请先下载人声/伴奏分离模型（Spleeter FP16）")
        val (vocalsModelFile, accModelFile) = modelPair

        onProgress(0.05f)
        val decoded = decodeToStereo44k(app, sourceUri)
        coroutineContext.ensureActive()
        val sampleCount = decoded.first.size
        require(sampleCount > 0) { "视频中没有可分离的有效音轨" }
        val durationMs = ((sampleCount.toLong() * 1000L) / TARGET_SAMPLE_RATE.toLong()).coerceAtLeast(1L)

        onProgress(0.15f)
        val hannWindow = buildPeriodicHannWindow(N_FFT)
        val stft0 = computeStft(decoded.first, hannWindow)
        val stft1 = computeStft(decoded.second, hannWindow)
        coroutineContext.ensureActive()

        val origFrames = stft0.numFrames
        val paddedFrames = ((origFrames + CHUNK_FRAMES - 1) / CHUNK_FRAMES) * CHUNK_FRAMES
        val numChunks = paddedFrames / CHUNK_FRAMES
        val channelSize = paddedFrames * MODEL_BINS
        val chunkSize = CHUNK_FRAMES * MODEL_BINS

        // Magnitude spectrogram layout: [2 channels, paddedFrames, 1024]
        val mag = FloatArray(2 * channelSize)
        fillMagnitude(stft0, mag, 0)
        fillMagnitude(stft1, mag, channelSize)

        val vocalsPred = FloatArray(2 * channelSize)
        val accPred = FloatArray(2 * channelSize)

        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        val chunkInput = FloatArray(2 * chunkSize)
        val inputShape = longArrayOf(2L, 1L, CHUNK_FRAMES.toLong(), MODEL_BINS.toLong())

        env.createSession(vocalsModelFile.absolutePath, opts).use { vocalsSession ->
            env.createSession(accModelFile.absolutePath, opts).use { accSession ->
                val vInputName = vocalsSession.inputNames.first()
                val aInputName = accSession.inputNames.first()

                for (k in 0 until numChunks) {
                    coroutineContext.ensureActive()
                    for (c in 0 until 2) {
                        System.arraycopy(
                            mag,
                            c * channelSize + k * chunkSize,
                            chunkInput,
                            c * chunkSize,
                            chunkSize,
                        )
                    }
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(chunkInput), inputShape).use { tensor ->
                        vocalsSession.run(mapOf(vInputName to tensor)).use { vRes ->
                            val outBuf = (vRes[0] as OnnxTensor).floatBuffer
                            for (c in 0 until 2) {
                                outBuf.position(c * chunkSize)
                                outBuf.get(vocalsPred, c * channelSize + k * chunkSize, chunkSize)
                            }
                        }
                        accSession.run(mapOf(aInputName to tensor)).use { aRes ->
                            val outBuf = (aRes[0] as OnnxTensor).floatBuffer
                            for (c in 0 until 2) {
                                outBuf.position(c * chunkSize)
                                outBuf.get(accPred, c * channelSize + k * chunkSize, chunkSize)
                            }
                        }
                    }
                    val frac = 0.20f + 0.60f * ((k + 1).toFloat() / numChunks.toFloat())
                    onProgress(frac)
                }
            }
        }
        opts.close()

        // Wiener ratio masking: mask_i = (pred_i^2 + eps/2) / (pred_v^2 + pred_a^2 + eps)
        for (i in vocalsPred.indices) {
            val v2 = vocalsPred[i] * vocalsPred[i]
            val a2 = accPred[i] * accPred[i]
            val denom = v2 + a2 + WIENER_EPS
            vocalsPred[i] = (v2 + WIENER_EPS * 0.5f) / denom
            accPred[i] = (a2 + WIENER_EPS * 0.5f) / denom
        }

        onProgress(0.84f)
        val vocalsCh0 = applyMaskAndIstft(stft0, vocalsPred, 0, sampleCount, hannWindow)
        val vocalsCh1 = applyMaskAndIstft(stft1, vocalsPred, channelSize, sampleCount, hannWindow)
        coroutineContext.ensureActive()
        onProgress(0.92f)
        val accCh0 = applyMaskAndIstft(stft0, accPred, 0, sampleCount, hannWindow)
        val accCh1 = applyMaskAndIstft(stft1, accPred, channelSize, sampleCount, hannWindow)

        val outDir = VideoMediaFolder.STEMS.directory(app).apply { mkdirs() }
        val vocalsFile = File(outDir, "${stemPrefix}_vocals.wav")
        val accFile = File(outDir, "${stemPrefix}_accompaniment.wav")
        writeStereo16BitWav(vocalsFile, vocalsCh0, vocalsCh1, TARGET_SAMPLE_RATE)
        writeStereo16BitWav(accFile, accCh0, accCh1, TARGET_SAMPLE_RATE)

        val vocalsProbe = MediaProbe(
            durationMs = durationMs,
            width = 0,
            height = 0,
            fps = 0f,
            hasAudio = true,
            isHdr = false,
            rotationDegrees = 0,
            fileName = vocalsFile.name,
            contentUri = Uri.fromFile(vocalsFile).toString(),
        )
        val accProbe = MediaProbe(
            durationMs = durationMs,
            width = 0,
            height = 0,
            fps = 0f,
            hasAudio = true,
            isHdr = false,
            rotationDegrees = 0,
            fileName = accFile.name,
            contentUri = Uri.fromFile(accFile).toString(),
        )

        onProgress(1f)
        StemSeparationResult(
            vocalsFile = vocalsFile,
            accompanimentFile = accFile,
            vocalsProbe = vocalsProbe,
            accompanimentProbe = accProbe,
            durationMs = durationMs,
        )
    }

    private class StftResult(
        val numFrames: Int,
        val real: FloatArray,
        val imag: FloatArray,
    )

    private fun buildPeriodicHannWindow(size: Int): FloatArray =
        FloatArray(size) { i -> (0.5 * (1.0 - cos(2.0 * PI * i / size))).toFloat() }

    private fun fillMagnitude(stft: StftResult, dst: FloatArray, dstOffset: Int) {
        for (f in 0 until stft.numFrames) {
            val srcBase = f * FFT_BINS
            val dstBase = dstOffset + f * MODEL_BINS
            for (b in 0 until MODEL_BINS) {
                val re = stft.real[srcBase + b]
                val im = stft.imag[srcBase + b]
                dst[dstBase + b] = sqrt(re * re + im * im)
            }
        }
    }

    private fun computeStft(samples: FloatArray, window: FloatArray): StftResult {
        val pad = N_FFT / 2
        val paddedLen = samples.size + 2 * pad
        val padded = FloatArray(paddedLen)
        // Center reflect padding matching kaldi-native-fbank / librosa center=True
        for (i in 0 until pad) {
            val idx = (pad - i).coerceIn(0, samples.lastIndex)
            padded[i] = samples[idx]
        }
        System.arraycopy(samples, 0, padded, pad, samples.size)
        for (i in 0 until pad) {
            val idx = (samples.lastIndex - 1 - i).coerceIn(0, samples.lastIndex)
            padded[pad + samples.size + i] = samples[idx]
        }

        val numFrames = ((paddedLen - N_FFT) / HOP_LENGTH + 1).coerceAtLeast(1)
        val outReal = FloatArray(numFrames * FFT_BINS)
        val outImag = FloatArray(numFrames * FFT_BINS)
        val fftRe = FloatArray(N_FFT)
        val fftIm = FloatArray(N_FFT)

        for (f in 0 until numFrames) {
            val start = f * HOP_LENGTH
            for (i in 0 until N_FFT) {
                fftRe[i] = padded[start + i] * window[i]
                fftIm[i] = 0f
            }
            fftInPlace(fftRe, fftIm, inverse = false)
            val base = f * FFT_BINS
            System.arraycopy(fftRe, 0, outReal, base, FFT_BINS)
            System.arraycopy(fftIm, 0, outImag, base, FFT_BINS)
        }
        return StftResult(numFrames, outReal, outImag)
    }

    private fun applyMaskAndIstft(
        stft: StftResult,
        mask: FloatArray,
        maskOffset: Int,
        targetLength: Int,
        window: FloatArray,
    ): FloatArray {
        val pad = N_FFT / 2
        val paddedLen = (stft.numFrames - 1) * HOP_LENGTH + N_FFT
        val outBuf = FloatArray(paddedLen)
        val winNorm = FloatArray(paddedLen)
        val fftRe = FloatArray(N_FFT)
        val fftIm = FloatArray(N_FFT)

        for (f in 0 until stft.numFrames) {
            val srcBase = f * FFT_BINS
            val mBase = maskOffset + f * MODEL_BINS
            fftRe.fill(0f)
            fftIm.fill(0f)

            for (b in 0 until MODEL_BINS) {
                val m = mask[mBase + b]
                val re = stft.real[srcBase + b] * m
                val im = stft.imag[srcBase + b] * m
                fftRe[b] = re
                fftIm[b] = im
                if (b > 0) {
                    val mirror = N_FFT - b
                    fftRe[mirror] = re
                    fftIm[mirror] = -im
                }
            }

            fftInPlace(fftRe, fftIm, inverse = true)
            val start = f * HOP_LENGTH
            for (i in 0 until N_FFT) {
                val w = window[i]
                outBuf[start + i] += fftRe[i] * w
                winNorm[start + i] += w * w
            }
        }

        val result = FloatArray(targetLength)
        for (i in 0 until targetLength) {
            val idx = i + pad
            val norm = if (idx < winNorm.size) winNorm[idx] else 0f
            result[i] = if (norm > 1e-8f) (outBuf[idx] / norm).coerceIn(-1f, 1f) else 0f
        }
        return result
    }

    /** In-place iterative radix-2 Cooley-Tukey FFT (`n` must be a power of 2). */
    private fun fftInPlace(re: FloatArray, im: FloatArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }

        val sign = if (inverse) 1.0 else -1.0
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val ang = sign * 2.0 * PI / len
            val wLenRe = cos(ang).toFloat()
            val wLenIm = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var wRe = 1f
                var wIm = 0f
                for (k in 0 until half) {
                    val uIdx = i + k
                    val vIdx = uIdx + half
                    val uRe = re[uIdx]
                    val uIm = im[uIdx]
                    val vRe = re[vIdx] * wRe - im[vIdx] * wIm
                    val vIm = re[vIdx] * wIm + im[vIdx] * wRe
                    re[uIdx] = uRe + vRe
                    im[uIdx] = uIm + vIm
                    re[vIdx] = uRe - vRe
                    im[vIdx] = uIm - vIm
                    val nextWRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }

        if (inverse) {
            val invN = 1f / n.toFloat()
            for (i in 0 until n) {
                re[i] *= invN
                im[i] *= invN
            }
        }
    }

    private fun decodeToStereo44k(context: Context, uri: Uri): Pair<FloatArray, FloatArray> {
        val extractor = MediaExtractor()
        try {
            if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                extractor.setDataSource(uri.path!!)
            } else {
                extractor.setDataSource(context, uri, null)
            }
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
                return FloatArray(0) to FloatArray(0)
            }
            extractor.selectTrack(audioTrackIndex)
            val mime = audioFormat.getString(MediaFormat.KEY_MIME)!!
            var srcSampleRate = audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var srcChannels = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)

            val codec = MediaCodec.createDecoderByType(mime)
            val ch0List = FloatGrowList()
            val ch1List = FloatGrowList()
            try {
                codec.configure(audioFormat, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                while (!outputDone) {
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)!!
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val fmt = codec.outputFormat
                            if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                srcSampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            }
                            if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                srcChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val bytes = ByteArray(info.size)
                                outBuf.get(bytes)
                                val le = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                                val frameBytes = srcChannels * 2
                                val frames = info.size / frameBytes
                                for (f in 0 until frames) {
                                    val base = f * frameBytes
                                    val left = le.getShort(base).toFloat() / 32768f
                                    val right = if (srcChannels >= 2) {
                                        le.getShort(base + 2).toFloat() / 32768f
                                    } else {
                                        left
                                    }
                                    ch0List.add(left)
                                    ch1List.add(right)
                                }
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                        }
                    }
                }
            } finally {
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }

            val raw0 = ch0List.toArray()
            val raw1 = ch1List.toArray()
            return if (srcSampleRate == TARGET_SAMPLE_RATE) {
                raw0 to raw1
            } else {
                val targetLen = ((raw0.size.toLong() * TARGET_SAMPLE_RATE) / srcSampleRate.coerceAtLeast(1))
                    .toInt().coerceAtLeast(1)
                resampleLinear(raw0, targetLen) to resampleLinear(raw1, targetLen)
            }
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun resampleLinear(input: FloatArray, targetLen: Int): FloatArray {
        if (input.size == targetLen || input.isEmpty()) return input
        if (input.size == 1) return FloatArray(targetLen) { input[0] }
        val out = FloatArray(targetLen)
        val scale = (input.size - 1).toDouble() / (targetLen - 1).coerceAtLeast(1).toDouble()
        for (i in 0 until targetLen) {
            val pos = i * scale
            val lo = pos.toInt().coerceIn(0, input.lastIndex)
            val hi = (lo + 1).coerceAtMost(input.lastIndex)
            val frac = (pos - lo).toFloat()
            out[i] = input[lo] + (input[hi] - input[lo]) * frac
        }
        return out
    }

    private fun writeStereo16BitWav(file: File, ch0: FloatArray, ch1: FloatArray, sampleRate: Int) {
        val frames = minOf(ch0.size, ch1.size)
        val dataBytes = frames * 4 // 2 channels * 2 bytes
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1) // PCM format
            putShort(2) // Stereo
            putInt(sampleRate)
            putInt(sampleRate * 4) // byte rate
            putShort(4) // block align
            putShort(16) // bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()

        BufferedOutputStream(FileOutputStream(file), 32_768).use { out ->
            out.write(header)
            val chunkFrames = 4096
            val buf = ByteArray(chunkFrames * 4)
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            var offset = 0
            while (offset < frames) {
                val count = minOf(chunkFrames, frames - offset)
                bb.clear()
                for (i in 0 until count) {
                    val l = (ch0[offset + i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                    val r = (ch1[offset + i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                    bb.putShort(l)
                    bb.putShort(r)
                }
                out.write(buf, 0, count * 4)
                offset += count
            }
        }
    }

    private class FloatGrowList(initialCapacity: Int = 65_536) {
        private var data = FloatArray(initialCapacity)
        private var size = 0

        fun add(v: Float) {
            if (size == data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = v
        }

        fun toArray(): FloatArray = data.copyOf(size)
    }
}
