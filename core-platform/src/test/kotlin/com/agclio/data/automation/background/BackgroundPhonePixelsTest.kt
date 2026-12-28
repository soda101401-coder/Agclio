package com.agclio.data.automation.background

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class BackgroundPhonePixelsTest {
    @Test fun tightlyPackedPixelsUseOriginalStorageWithoutChangingSourcePosition() {
        val input = ByteBuffer.allocateDirect(16)
        for (i in 0 until 16) input.put(i, i.toByte())
        input.position(4)
        val pixels = BackgroundPhonePixels().pack(input, 4, 4, 3)!!
        assertEquals(4, input.position())
        assertEquals((4..15).map { it.toByte() }, ByteArray(12).also(pixels::get).toList())
        input.put(4, 99.toByte())
        assertEquals(99.toByte(), pixels.get(4))
    }

    @Test fun paddedRowsReuseStorageAndOverwriteEveryByte() {
        val packing = BackgroundPhonePixels()
        val first = ByteBuffer.allocateDirect(16)
        val second = ByteBuffer.allocateDirect(16)
        for (i in 0 until 16) {
            first.put(i, i.toByte())
            second.put(i, (100 + i).toByte())
        }
        first.position(2); first.limit(14)
        second.position(2); second.limit(14)
        val one = packing.pack(first, 4, 8, 2)!!
        assertEquals(listOf<Byte>(2, 3, 4, 5, 10, 11, 12, 13), ByteArray(8).also(one::get).toList())
        val two = packing.pack(second, 4, 8, 2)!!
        assertSame(one, two)
        assertEquals(listOf<Byte>(102, 103, 104, 105, 110, 111, 112, 113), ByteArray(8).also(two::get).toList())
        assertEquals(2, first.position())
        assertEquals(14, second.limit())
    }

    @Test fun invalidAndShortPlanesAreRejectedBeforeReuse() {
        val packing = BackgroundPhonePixels()
        val input = ByteBuffer.allocateDirect(11)
        assertNull(packing.pack(input, 4, 8, 2))
        assertNull(packing.pack(input, 4, 3, 2))
        assertNotNull(packing.pack(ByteBuffer.allocateDirect(12), 4, 8, 2))
        assertNull(packing.pack(input, 4, 8, 2))
    }

    @Test fun sessionsDoNotShareScratchAndCloseDropsPreviousStorage() {
        val first = BackgroundPhonePixels()
        val second = BackgroundPhonePixels()
        val input = ByteBuffer.allocateDirect(12)
        val old = first.pack(input, 4, 8, 2)!!
        assertNotSame(old, second.pack(input, 4, 8, 2))
        first.clear()
        assertNotSame(old, first.pack(input, 4, 8, 2))
    }
}
