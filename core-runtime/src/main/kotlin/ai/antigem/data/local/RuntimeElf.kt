package ai.antigem.data.local

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The Android launchers in this project support little-endian 64-bit ELF. */
internal data class RuntimeElf(val abi: String, val interpreter: String?) {
    val libc: RuntimeLibc? get() = when {
        interpreter == null -> null
        interpreter.startsWith("/system/bin/linker") || interpreter.startsWith("/apex/com.android.runtime/bin/linker") ->
            RuntimeLibc.BIONIC
        "ld-musl" in interpreter -> RuntimeLibc.MUSL
        "ld-linux" in interpreter -> RuntimeLibc.GLIBC
        else -> null
    }

    companion object {
        fun read(file: File): RuntimeElf? = RandomAccessFile(file, "r").use { input ->
            if (input.length() < 4 || input.readInt() != 0x7f454c46) return null
            require(input.length() >= 64)
            input.seek(0)
            val header = ByteArray(64).also(input::readFully).littleEndian()
            require(header[4].toInt() == 2 && header[5].toInt() == 1) { "Expected 64-bit little-endian ELF" }
            val abi = when (header.getShort(18).toInt()) {
                183 -> "arm64-v8a"
                62 -> "x86_64"
                else -> throw IllegalArgumentException("Unsupported ELF machine")
            }
            val offset = header.getLong(32)
            val entrySize = header.getShort(54).toInt() and 0xffff
            val count = header.getShort(56).toInt() and 0xffff
            require(offset >= 0 && entrySize >= 56 && count in 1..1024 &&
                offset <= input.length() - entrySize.toLong() * count) { "Invalid ELF program headers" }
            val bytes = ByteArray(56)
            repeat(count) { i ->
                input.seek(offset + i * entrySize.toLong())
                input.readFully(bytes)
                val ph = bytes.littleEndian()
                if (ph.getInt(0) == 3) {
                    val start = ph.getLong(8)
                    val size = ph.getLong(32)
                    require(start >= 0 && size in 2..4096 && start <= input.length() - size)
                    input.seek(start)
                    val name = ByteArray(size.toInt()).also(input::readFully)
                    require(name.last() == 0.toByte())
                    return RuntimeElf(abi, name.decodeToString(0, name.lastIndex))
                }
            }
            RuntimeElf(abi, null)
        }

        private fun ByteArray.littleEndian() = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
    }
}
