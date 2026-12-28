package com.agclio.data.automation.background

import android.graphics.Bitmap
import android.media.Image
import java.nio.ByteBuffer

/** Convert only the actual display Surface output; never read the physical/default display. */
internal object BackgroundPhoneFrameReader {
    fun copy(image: Image, width: Int, height: Int): Bitmap? {
        val plane = image.planes.singleOrNull() ?: return null
        if (image.width != width || image.height != height || plane.pixelStride != 4) return null
        val rowBytes = width * 4
        if (plane.rowStride < rowBytes) return null
        val source = plane.buffer.duplicate()
        val required = (height - 1) * plane.rowStride.toLong() + rowBytes
        if (source.remaining().toLong() < required) return null
        val pixels = if (plane.rowStride == rowBytes) {
            source
        } else {
            // ImageReader may pad each row. Copy only the valid pixels into a tightly packed buffer.
            val start = source.position()
            ByteBuffer.allocateDirect(rowBytes * height).also { packed ->
                for (row in 0 until height) {
                    val offset = start + row * plane.rowStride
                    source.limit(offset + rowBytes)
                    source.position(offset)
                    packed.put(source)
                }
                packed.flip()
            }
        }
        val mutable = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            mutable.copyPixelsFromBuffer(pixels)
            mutable.copy(Bitmap.Config.ARGB_8888, false)
        } finally {
            mutable.recycle()
        }
    }

    /** First frame must contain our real presentation content, not a blank initial buffer. */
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
