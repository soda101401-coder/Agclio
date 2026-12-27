package ai.antigem.data.automation.skydive

import org.webrtc.EglBase
import org.webrtc.EncodedImage
import org.webrtc.HardwareVideoEncoderFactory
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoCodecStatus
import org.webrtc.VideoEncoder
import org.webrtc.VideoEncoderFactory
import org.webrtc.VideoFrame
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * Monotonic NTP millisecond clock so every encoded video frame carries a unique,
 * strictly increasing `input_video_capture_ntp_ms` identifier aligned to real elapsed time.
 */
internal class SkydivePictureClock(
    private val nowNs: () -> Long = System::nanoTime,
    private val waitNanos: (Long) -> Unit = { LockSupport.parkNanos(it) },
    private val originNtpMs: Long = System.currentTimeMillis() + NTP_EPOCH_OFFSET_MS,
) {
    private val startNs = nowNs()
    private var earliestNs = 0L

    @Synchronized
    fun capture(): Pair<Long, Long> {
        var elapsedNs = nowNs() - startNs
        while (elapsedNs < earliestNs) {
            check(!Thread.currentThread().isInterrupted) { "PictureClock interrupted" }
            waitNanos(earliestNs - elapsedNs)
            elapsedNs = nowNs() - startNs
        }
        val millis = elapsedNs / 1_000_000L
        earliestNs = (millis + 1L) * 1_000_000L
        return (originNtpMs + millis) to (elapsedNs / 1_000L)
    }

    companion object {
        const val NTP_EPOCH_OFFSET_MS = 2_208_988_800_000L
    }
}

/**
 * H.264-only hardware encoder factory that stamps every encoded frame with OpenAI Skydive's
 * exact 42-byte `STIME v3` `user_data_unregistered` SEI NAL unit before the first coded slice.
 *
 * The server echoes `input_video_capture_ntp_ms` back on commands so the client can
 * verify the exact frame/window epoch before executing any gesture.
 */
internal class SkydiveVideoEncoderFactory(
    eglContext: EglBase.Context,
    private val currentGeneration: () -> Long,
    private val onEncodedFrame: (generation: Long, ntpMs: Long, width: Int, height: Int) -> Unit,
    private val onEncodingFailed: () -> Unit = {},
) : VideoEncoderFactory {

    // Match Skydive hardware H.264 profile (Intel VP8 = false, H.264 High Profile = false)
    private val delegate = HardwareVideoEncoderFactory(eglContext, false, false)

    // Preserve monotonic clock across encoder recreations on the same PeerConnection
    private val clock = SkydivePictureClock()

    override fun createEncoder(info: VideoCodecInfo): VideoEncoder? {
        if (!info.name.equals("H264", ignoreCase = true)) return null
        val hardware = delegate.createEncoder(info) ?: return null
        return StampingVideoEncoder(hardware, clock, currentGeneration, onEncodedFrame, onEncodingFailed)
    }

    override fun getSupportedCodecs(): Array<VideoCodecInfo> =
        delegate.supportedCodecs.filter { it.name.equals("H264", ignoreCase = true) }.toTypedArray()

    private class StampingVideoEncoder(
        private val inner: VideoEncoder,
        private val clock: SkydivePictureClock,
        private val currentGeneration: () -> Long,
        private val onEncodedFrame: (generation: Long, ntpMs: Long, width: Int, height: Int) -> Unit,
        private val onEncodingFailed: () -> Unit,
    ) : VideoEncoder by inner {
        private val spare = AtomicReference<ByteBuffer>()
        // Key by millisecond because Android hardware H.264 encoders frequently truncate sub-ms captureTimeNs
        private val inputs = ConcurrentHashMap<Long, Long>()

        override fun encode(frame: VideoFrame, info: VideoEncoder.EncodeInfo): VideoCodecStatus {
            if (inputs.size > 64) inputs.clear()
            inputs[frame.timestampNs / 1_000_000L] = currentGeneration()
            return inner.encode(frame, info)
        }

        override fun initEncode(settings: VideoEncoder.Settings, callback: VideoEncoder.Callback): VideoCodecStatus {
            inputs.clear()
            return inner.initEncode(settings) { image, info ->
                try {
                    val needed = image.buffer.remaining() + SEI_HEADROOM
                    val storage = spare.getAndSet(null)?.takeIf { it.capacity() >= needed }
                        ?: ByteBuffer.allocateDirect(needed)
                    val timed = synchronized(clock) {
                        val (ntpMs, elapsedUs) = clock.capture()
                        val data = stampH264Frame(image.buffer, ntpMs, elapsedUs, storage)
                            ?: error("Missing H.264 coded slice")
                        val outImage = EncodedImage.builder()
                            .setBuffer(data) { spare.compareAndSet(null, storage) }
                            .setEncodedWidth(image.encodedWidth)
                            .setEncodedHeight(image.encodedHeight)
                            .setCaptureTimeNs(image.captureTimeNs)
                            .setFrameType(image.frameType)
                            .setRotation(image.rotation)
                            .setQp(image.qp)
                            .createEncodedImage()
                        try {
                            val epoch = inputs.remove(image.captureTimeNs / 1_000_000L)
                            if (epoch != null && epoch >= 0L) {
                                onEncodedFrame(epoch, ntpMs, image.encodedWidth, image.encodedHeight)
                            }
                            outImage
                        } catch (t: Throwable) {
                            outImage.release()
                            throw t
                        }
                    }
                    try {
                        callback.onEncodedFrame(timed, info)
                    } finally {
                        timed.release()
                    }
                } catch (_: Throwable) {
                    onEncodingFailed()
                }
            }
        }

        override fun release(): VideoCodecStatus {
            inputs.clear()
            return inner.release()
        }

        override fun getImplementationName(): String = "AgclioSkydiveH264(${inner.implementationName})"
    }

    companion object {
        const val MAX_FPS = 30
        const val MAX_BITRATE_BPS = 1_500_000
        // Start code (4) + NAL header (1) + worst-case escaped 42-byte payload + 0x80 trailing byte
        const val SEI_HEADROOM = 72

        /**
         * Exact 18-byte Skydive STIME v3 SEI prefix:
         * - 0x05: SEI payload type (user_data_unregistered)
         * - 0x28: payload size = 40 bytes (16B UUID + 24B timing body)
         * - 16-byte UUID: 768bb58b-6d65-473f-a68d-5354494d4503 ("...STIME\x03")
         */
        internal val STIME_V3_HEADER: ByteArray =
            "0528768bb58b6d65473fa68d5354494d4503".chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        /**
         * Scales screen dimensions to a 540p short-edge with even H.264 width/height
         * while preserving aspect ratio in both portrait and landscape orientations.
         */
        fun captureSize(screenWidth: Int, screenHeight: Int): Pair<Int, Int> {
            require(screenWidth > 0 && screenHeight > 0)
            val longEdge = (270 * maxOf(screenWidth, screenHeight) / minOf(screenWidth, screenHeight) * 2).coerceAtLeast(2)
            return if (screenWidth > screenHeight) longEdge to 540 else 540 to longEdge
        }

        /**
         * Builds the unescaped 42-byte STIME v3 SEI RBSP body (before emulation prevention and 0x80):
         * [18B header] [4B NTP seconds] [4B NTP fraction] [8B elapsedUs] [8B Long.MIN_VALUE]
         */
        internal fun buildStimePayload42(ntpMs: Long, elapsedUs: Long): ByteArray {
            val fraction = (((ntpMs % 1000L) shl 32) + 999L) / 1000L
            return ByteBuffer.allocate(42)
                .put(STIME_V3_HEADER)
                .putInt((ntpMs / 1000L).toInt())
                .putInt(fraction.toInt())
                .putLong(elapsedUs)
                .putLong(Long.MIN_VALUE)
                .array()
        }

        /**
         * Builds the Annex-B `user_data_unregistered` SEI NAL unit containing the exact
         * Skydive `STIME v3` 42-byte payload with H.264 emulation-prevention `0x03` bytes and `0x80` stop bit.
         */
        fun buildStimeSeiNal(ntpMs: Long, elapsedUs: Long): ByteArray {
            val payload = buildStimePayload42(ntpMs, elapsedUs)
            val out = ByteBuffer.allocate(SEI_HEADROOM)
            out.putInt(1) // 00 00 00 01 Annex-B start code
            out.put(6)    // NAL header: 0x06 (SEI)
            var zeros = 0
            for (b in payload) {
                val u = b.toInt() and 0xFF
                if (zeros == 2 && u <= 3) {
                    out.put(3)
                    zeros = 0
                }
                out.put(b)
                zeros = if (u == 0) zeros + 1 else 0
            }
            out.put(0x80.toByte())
            out.flip()
            val result = ByteArray(out.remaining())
            out.get(result)
            return result
        }

        /**
         * Inserts the `STIME v3` SEI NAL unit immediately before the first coded slice
         * (NAL types 1..5) in an Annex-B H.264 access unit.
         */
        fun stampH264Frame(
            buffer: ByteBuffer?,
            ntpMs: Long,
            elapsedUs: Long,
            out: ByteBuffer? = null,
        ): ByteBuffer? {
            if (buffer == null) return null
            val sample = buffer.slice()
            val limit = sample.limit()
            val cut = (0 until limit - 3).firstOrNull { i ->
                sample.get(i).toInt() == 0 &&
                    sample.get(i + 1).toInt() == 0 &&
                    sample.get(i + 2).toInt() == 1 &&
                    (sample.get(i + 3).toInt() and 0x1F) in 1..5
            } ?: return null
            val at = if (cut > 0 && sample.get(cut - 1).toInt() == 0) cut - 1 else cut

            val payload = buildStimePayload42(ntpMs, elapsedUs)
            val target = out ?: ByteBuffer.allocateDirect(sample.remaining() + SEI_HEADROOM)
            target.clear()
            target.put(sample.duplicate().apply { limit(at) })
            target.putInt(1)
            target.put(6)
            var zeros = 0
            for (b in payload) {
                val u = b.toInt() and 0xFF
                if (zeros == 2 && u <= 3) {
                    target.put(3)
                    zeros = 0
                }
                target.put(b)
                zeros = if (u == 0) zeros + 1 else 0
            }
            target.put(0x80.toByte())
            target.put(sample.apply { position(at) })
            target.flip()
            return target.slice()
        }

        internal fun findFirstCodedSliceOffset(data: ByteArray): Int {
            var i = 0
            while (i + 3 < data.size) {
                val startCodeLen = when {
                    i + 4 < data.size && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                        data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4
                    data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte() -> 3
                    else -> 0
                }
                if (startCodeLen > 0) {
                    val nalHeaderIndex = i + startCodeLen
                    if (nalHeaderIndex < data.size) {
                        val nalType = data[nalHeaderIndex].toInt() and 0x1F
                        if (nalType in 1..5) return i
                    }
                    i += startCodeLen + 1
                } else {
                    i++
                }
            }
            return -1
        }
    }
}
