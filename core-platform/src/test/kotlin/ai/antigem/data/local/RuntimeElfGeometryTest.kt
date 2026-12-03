package ai.antigem.data.local

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class RuntimeElfGeometryTest {
    private fun observed(alignment: Long, address: Long = 0x4000): RuntimeElf {
        val data = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        data.put(byteArrayOf(0x7f, 69, 76, 70, 2, 1, 1))
        data.putShort(18, 183)
        data.putLong(32, 64)
        data.putShort(54, 56)
        data.putShort(56, 2)
        // Interpreter precedes PT_LOAD: the old early return missed later headers.
        data.putInt(64, 3)
        val linker = "/system/bin/linker64\u0000".toByteArray()
        data.putLong(72, 256)
        data.putLong(96, linker.size.toLong())
        data.position(256); data.put(linker)
        data.putInt(120, 1)
        data.putLong(128, 0)
        data.putLong(136, address)
        data.putLong(152, 512)
        data.putLong(160, 512)
        data.putLong(168, alignment)
        val path = Files.createTempFile("agclio-elf", ".bin")
        return try {
            Files.write(path, data.array())
            checkNotNull(RuntimeElf.read(path.toFile()))
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test fun interpreterDoesNotHideLoadGeometry() {
        val elf = observed(16384)
        assertEquals("/system/bin/linker64", elf.interpreter)
        assertEquals(true, elf.loadGeometry16k)
        assertEquals(false, observed(4096).loadGeometry16k)
        assertEquals(false, observed(16384, 0x5000).loadGeometry16k)
    }
}
