package ai.antigem.data.local

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Path

/** Equal-size path rewriting from the old Termux importer, restricted to staged usr members.
 *  Do not rewrite Java package tokens, archive contents, user files or installed packages. */
internal object PinnedTermuxPrefix {
    private val appPackage = "com.agclio".toByteArray(Charsets.US_ASCII)
    private val priorPackages = listOf("com.termux", "ai.antigem", "ai.antigcn").map { it.toByteArray(Charsets.US_ASCII) }
    internal val archivePrefixes = listOf("/data/data", "/data/user/0").flatMap { base ->
        (priorPackages.map { String(it, Charsets.US_ASCII) } + String(appPackage, Charsets.US_ASCII))
            .map { Path.of("$base/$it/files/usr") }
    }
    private val skipFormats = setOf("apk", "jar", "zip", "aar", "whl", "dex", "jmod")
    private const val CHUNK = 256 * 1024
    private val slash = '/'.code.toByte()

    fun relocate(file: File) {
        if (file.extension.lowercase() in skipFormats) return
        val length = file.length()
        val patternSize = appPackage.size
        if (length < patternSize + 2) return
        val offsets = ArrayList<Long>()
        check(priorPackages.all { it.size == patternSize })
        // Small staged members do not need a full chunk; keep overlap for larger files.
        val bytes = ByteArray(minOf(length, (CHUNK + patternSize + 1).toLong()).toInt())
        RandomAccessFile(file, "r").use { reader ->
            var base = 0L
            var len = 0
            while (true) {
                val n = reader.read(bytes, len, bytes.size - len)
                val eof = n < 0
                if (!eof) len += n
                var i = 0
                while (i < len - patternSize - 1) {
                    if (bytes[i] == slash && bytes[i + patternSize + 1] == slash &&
                        priorPackages.any { packageName -> packageName.indices.all { bytes[i + 1 + it] == packageName[it] } }
                    ) offsets += base + i + 1
                    i++
                }
                if (eof) break
                System.arraycopy(bytes, i, bytes, 0, len - i)
                len -= i
                base += i
            }
        }
        if (offsets.isNotEmpty()) RandomAccessFile(file, "rw").use { writer ->
            offsets.forEach {
                writer.seek(it)
                writer.write(appPackage)
            }
        }
    }
}
