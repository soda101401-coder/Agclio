package com.agclio.core.video

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.min
import kotlin.math.sqrt

/** One recording owns its byte count and final header. An error cannot return a clip. */
internal interface VoiceoverWavSink {
    fun reset(header: ByteArray)
    fun append(bytes: ByteArray, count: Int)
    fun finish(header: ByteArray, totalBytes: Long)
}

internal class RandomAccessVoiceoverSink(private val file: RandomAccessFile) : VoiceoverWavSink {
    override fun reset(header: ByteArray) {
        file.setLength(0)
        file.write(header)
    }
    override fun append(bytes: ByteArray, count: Int) = file.write(bytes, 0, count)
    override fun finish(header: ByteArray, totalBytes: Long) {
        check(file.length() == 44L + totalBytes) { "录音数据长度不一致" }
        file.seek(0)
        file.write(header)
        file.fd.sync()
    }
}

internal suspend fun captureVoiceoverWav(
    sampleRate: Int,
    samples: ShortArray,
    keepReading: () -> Boolean,
    read: (ShortArray) -> Int,
    zeroRead: suspend () -> Unit,
    sink: VoiceoverWavSink,
    confirmedStop: suspend () -> Boolean = { false },
    onProgress: (Long, Float) -> Unit = { _, _ -> },
): Long {
    sink.reset(buildWavHeader(sampleRate, 0))
    val bytes = ByteArray(samples.size * 2)
    var total = 0L
    while (keepReading()) {
        val count = read(samples)
        if (count < 0) {
            // Android ERROR_INVALID_OPERATION (-3) may be produced by a confirmed stop().
            // DEAD_OBJECT (-6) and all other negative codes are terminal even during stop.
            if (count == -3 && !keepReading() && confirmedStop()) break
            throw IOException("麦克风读取失败 ($count)，请重新录制")
        }
        if (count == 0) {
            if (keepReading()) zeroRead()
            continue
        }
        check(count <= samples.size && total + count * 2L <= Int.MAX_VALUE - 36L) { "录音数据超出 WAV 容量" }
        var sum = 0.0
        for (i in 0 until count) {
            val value = samples[i].toInt()
            sum += (value * value).toDouble()
            bytes[i * 2] = value.toByte()
            bytes[i * 2 + 1] = (value ushr 8).toByte()
        }
        sink.append(bytes, count * 2)
        total += count * 2L
        onProgress(total, min(1f, (sqrt(sum / count) / 32768.0 * 4.2).toFloat()))
    }
    check(total >= sampleRate / 5L * 2L) { "录音时长过短（至少 0.2 秒），请重试" }
    sink.finish(buildWavHeader(sampleRate, total), total)
    return total
}

internal fun validateVoiceoverWav(file: File, sampleRate: Int, bytes: Long): Boolean =
    file.isFile && bytes >= sampleRate / 5L * 2L && bytes % 2L == 0L &&
        file.length() == 44L + bytes && RandomAccessFile(file, "r").use {
            val actual = ByteArray(44)
            it.readFully(actual)
            actual.contentEquals(buildWavHeader(sampleRate, bytes))
        }

internal fun buildWavHeader(sampleRate: Int, pcmDataBytes: Long): ByteArray {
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


/** Uses the same PCM header and random-access sink as recording, streaming synthesized chunks
 * to a sibling temporary file. The requested output becomes visible only after a complete WAV. */
internal suspend fun <T> writeSynthesizedVoiceoverWav(
    outputFile: File,
    sampleRate: Int,
    produce: suspend (append: (ByteArray) -> Unit) -> T,
): Pair<T, Long> {
    val parent = checkNotNull(outputFile.absoluteFile.parentFile)
    check(parent.isDirectory || parent.mkdirs()) { "无法创建配音目录" }
    val partial = File.createTempFile(".voiceover-", ".wav", parent)
    var total = 0L
    try {
        val result = RandomAccessFile(partial, "rw").use { raf ->
            val sink = RandomAccessVoiceoverSink(raf)
            sink.reset(buildWavHeader(sampleRate, 0L))
            val produced = produce { chunk ->
                check(chunk.size % 2 == 0 && total + chunk.size <= Int.MAX_VALUE - 36L) {
                    "配音 PCM 数据超出 WAV 容量或不完整"
                }
                if (chunk.isNotEmpty()) sink.append(chunk, chunk.size)
                total += chunk.size
            }
            currentCoroutineContext().ensureActive()
            check(total > 0L) { "本地离线配音未生成有效音频数据" }
            sink.finish(buildWavHeader(sampleRate, total), total)
            produced
        }
        currentCoroutineContext().ensureActive()
        Files.move(partial.toPath(), outputFile.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return result to total
    } finally {
        if (partial.exists()) partial.delete()
    }
}
