package com.agclio.data.automation.background

import android.graphics.Bitmap
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import java.nio.ByteBuffer

/** Each display run owns its scratch. Only independent immutable copies escape to the preview. */
internal class BackgroundPhoneFrameReader {
    private val pixels = BackgroundPhonePixels()
    private var working: Bitmap? = null
    private var workingScope: ExperimentalPhoneSession.Scope? = null
    private var workingWindowGeneration: Long = -1L

    // Owned exclusively by the ImageReader worker, including the final close.
    private var pending: Image? = null
    private var owner: ExperimentalPhoneSession.Scope? = null

    fun drain(reader: ImageReader, scope: ExperimentalPhoneSession.Scope) {
        val latest = reader.acquireLatestImage() ?: return
        pending?.close()
        pending = latest
        owner = scope
    }

    fun take(scope: ExperimentalPhoneSession.Scope): Image? {
        val image = pending ?: return null
        pending = null
        if (owner === scope) return image
        image.close()
        return null
    }

    fun copy(
        image: Image, width: Int, height: Int,
        scope: ExperimentalPhoneSession.Scope? = null, windowGeneration: Long = -1L,
    ): Bitmap? {
        val plane = image.planes.singleOrNull() ?: return null
        if (image.width != width || image.height != height || plane.pixelStride != 4) return null
        val packed = pixels.pack(plane.buffer, width * 4, plane.rowStride, height) ?: return null
        val mutable = working?.takeIf { it.width == width && it.height == height } ?: run {
            working?.recycle()
            working = null
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { working = it }
        }
        mutable.copyPixelsFromBuffer(packed)
        workingScope = scope
        workingWindowGeneration = windowGeneration
        return mutable.copy(Bitmap.Config.ARGB_8888, false)
    }

    /** Drain any pending ImageReader frame for [scope] and return an independent immutable copy. */
    fun captureLatest(
        reader: ImageReader, scope: ExperimentalPhoneSession.Scope, windowGeneration: Long,
    ): Bitmap? {
        drain(reader, scope)
        take(scope)?.use { image ->
            return copy(image, scope.width, scope.height, scope, windowGeneration)
        }
        val cached = working ?: return null
        if (workingScope !== scope || workingWindowGeneration != windowGeneration ||
            cached.width != scope.width || cached.height != scope.height) return null
        return cached.copy(Bitmap.Config.ARGB_8888, false)
    }

    /** The listener is detached first. Finish an in-flight Image read before closing its storage. */
    fun closeOnWorker(reader: ImageReader, worker: HandlerThread) {
        val close = Runnable {
            try {
                pending?.close()
                pending = null
                runCatching { reader.close() }
            } finally {
                working?.recycle()
                working = null
                workingScope = null
                workingWindowGeneration = -1L
                pixels.clear()
            }
        }
        if (worker.looper?.let { Handler(it).post(close) } != true) close.run()
        worker.quitSafely()
    }

    companion object {
        /** First frame must contain real presentation content, not a blank initial buffer. */
        fun hasPresentationContent(bitmap: Bitmap): Boolean {
            val base = bitmap.getPixel(0, 0)
            for (y in bitmap.height / 4 until bitmap.height * 3 / 4 step 4) {
                for (x in bitmap.width / 8 until bitmap.width * 7 / 8 step 4) {
                    val pixel = bitmap.getPixel(x, y)
                    if (pixel != base) return true
                }
            }
            return false
        }
    }
}

/** Keep the CPU copy path's existing layout/color interpretation, reusing only private storage. */
internal class BackgroundPhonePixels {
    private var scratch: ByteBuffer? = null

    fun pack(buffer: ByteBuffer, rowBytes: Int, rowStride: Int, height: Int): ByteBuffer? {
        if (rowStride < rowBytes) return null
        val source = buffer.duplicate()
        val required = (height - 1) * rowStride.toLong() + rowBytes
        if (source.remaining().toLong() < required) return null
        if (rowStride == rowBytes) return source

        val size = rowBytes * height
        val packed = scratch?.takeIf { it.capacity() >= size }
            ?: ByteBuffer.allocateDirect(size).also { scratch = it }
        packed.clear()
        val start = source.position()
        // ImageReader may pad rows or omit the last row's padding. Copy only valid pixels.
        for (row in 0 until height) {
            val offset = start + row * rowStride
            source.limit(offset + rowBytes)
            source.position(offset)
            packed.put(source)
        }
        packed.flip()
        return packed
    }

    fun clear() { scratch = null }
}
