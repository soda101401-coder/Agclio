package ai.antigem.domain.util

import java.security.MessageDigest

private val HEX_CHARS = "0123456789abcdef".toCharArray()

/** Encodes raw bytes as a lowercase hexadecimal string without locale dependence. */
fun ByteArray.toHexString(): String {
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        out[i * 2] = HEX_CHARS[v ushr 4]
        out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
    }
    return String(out)
}

/** Returns the lowercase SHA-256 hex digest of [bytes]. */
fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

/** Returns the lowercase SHA-256 hex digest of [text] encoded as UTF-8. */
fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))
