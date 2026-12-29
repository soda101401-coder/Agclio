package com.agclio.data.backup.remote

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class BackupDecryptionException(message: String, cause: Throwable? = null) : IOException(message, cause)
class BackupPassphraseRequiredException : IOException("检测到加密备份，需要输入解密口令")

/**
 * Streaming chunked AES-256-GCM backup encryption (256 KiB chunks).
 *
 * Avoids Android Conscrypt's full-buffer OOM on large archives by finalizing each chunk
 * independently with deterministic `nonceBase || chunkIndex` nonces and binding the
 * `isLast` flag as AAD to prevent truncation, reordering, or splicing attacks.
 */
object BackupCrypto {
    private val MAGIC = "AGCLBK02".toByteArray(Charsets.US_ASCII)
    private const val FORMAT_VERSION: Byte = 0x02
    private const val PBKDF2_ITERATIONS = 210_000
    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val NONCE_BASE_BYTES = 8
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8
    private const val CHUNK_SIZE = 256 * 1024
    private const val MAX_CHUNKS = 0xFFFFFFFFL

    fun encryptFile(source: File, target: File, passphrase: CharArray, checkActive: () -> Unit = {}) {
        require(passphrase.isNotEmpty()) { "Backup passphrase must not be empty" }
        BufferedInputStream(source.inputStream(), CHUNK_SIZE).use { input ->
            BufferedOutputStream(target.outputStream(), CHUNK_SIZE).use { output ->
                encryptStream(input, output, passphrase, checkActive)
            }
        }
    }

    fun decryptFile(source: File, target: File, passphrase: CharArray) {
        require(passphrase.isNotEmpty()) { "Backup passphrase must not be empty" }
        BufferedInputStream(source.inputStream(), CHUNK_SIZE).use { input ->
            BufferedOutputStream(target.outputStream(), CHUNK_SIZE).use { output ->
                decryptStream(input, output, passphrase)
            }
        }
    }

    fun encryptStream(input: InputStream, output: OutputStream, passphrase: CharArray, checkActive: () -> Unit = {}) {
        checkActive()
        val rng = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(rng::nextBytes)
        val nonceBase = ByteArray(NONCE_BASE_BYTES).also(rng::nextBytes)
        val key = deriveKey(passphrase, salt)
        checkActive()

        val out = DataOutputStream(output)
        out.write(MAGIC)
        out.writeByte(FORMAT_VERSION.toInt())
        out.write(salt)
        out.write(nonceBase)

        val buf = ByteArray(CHUNK_SIZE)
        var pendingByte = input.read()
        var chunkIndex = 0L

        if (pendingByte == -1) {
            writeEncryptedChunk(out, key, nonceBase, 0L, buf, 0, isLast = true)
            out.flush()
            return
        }

        while (pendingByte != -1) {
            checkActive()
            if (chunkIndex > MAX_CHUNKS) {
                throw IOException("Backup exceeds maximum chunk count")
            }
            buf[0] = pendingByte.toByte()
            val filled = 1 + readFullyUpTo(input, buf, 1, CHUNK_SIZE - 1)
            val nextByte = if (filled == CHUNK_SIZE) input.read() else -1
            val isLast = nextByte == -1
            writeEncryptedChunk(out, key, nonceBase, chunkIndex, buf, filled, isLast)
            chunkIndex++
            pendingByte = nextByte
        }
        out.flush()
    }

    /** Classification uses the binary envelope, not just the user-visible file name. */
    fun hasEncryptedHeader(source: File): Boolean = source.inputStream().use { input ->
        val header = input.readNBytes(MAGIC.size)
        header.contentEquals(MAGIC)
    }

    fun decryptStream(input: InputStream, output: OutputStream, passphrase: CharArray) {
        val dis = DataInputStream(input)
        val magic = ByteArray(MAGIC.size)
        try {
            dis.readFully(magic)
        } catch (e: EOFException) {
            throw BackupDecryptionException("Encrypted backup header is truncated", e)
        }
        if (!magic.contentEquals(MAGIC)) {
            throw BackupDecryptionException("Unsupported encrypted backup header")
        }
        val version = dis.readByte()
        if (version != FORMAT_VERSION) {
            throw BackupDecryptionException("Unsupported encrypted backup version: $version")
        }
        val salt = ByteArray(SALT_BYTES).also { dis.readFully(it) }
        val nonceBase = ByteArray(NONCE_BASE_BYTES).also { dis.readFully(it) }
        val key = deriveKey(passphrase, salt)

        var chunkIndex = 0L
        var sawLast = false
        while (!sawLast) {
            val flagByte = dis.read()
            if (flagByte == -1) {
                throw BackupDecryptionException("Encrypted backup truncated before final chunk")
            }
            if (flagByte != 0 && flagByte != 1) {
                throw BackupDecryptionException("Corrupt chunk flag: $flagByte")
            }
            val isLast = flagByte == 1
            val cipherLen = try {
                dis.readInt()
            } catch (e: EOFException) {
                throw BackupDecryptionException("Truncated chunk length", e)
            }
            if (cipherLen < TAG_BYTES || cipherLen > CHUNK_SIZE + TAG_BYTES) {
                throw BackupDecryptionException("Invalid encrypted chunk length: $cipherLen")
            }
            val cipherBytes = ByteArray(cipherLen)
            try {
                dis.readFully(cipherBytes)
            } catch (e: EOFException) {
                throw BackupDecryptionException("Truncated encrypted chunk payload", e)
            }
            val plain = try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, chunkNonce(nonceBase, chunkIndex)))
                cipher.updateAAD(byteArrayOf(flagByte.toByte()))
                cipher.doFinal(cipherBytes)
            } catch (e: GeneralSecurityException) {
                throw BackupDecryptionException("Invalid passphrase or corrupted backup chunk #$chunkIndex", e)
            }
            output.write(plain)
            chunkIndex++
            sawLast = isLast
        }

        if (dis.read() != -1) {
            throw BackupDecryptionException("Unexpected trailing bytes after final encrypted chunk")
        }
        output.flush()
    }

    private fun writeEncryptedChunk(
        out: DataOutputStream,
        key: SecretKeySpec,
        nonceBase: ByteArray,
        chunkIndex: Long,
        plain: ByteArray,
        length: Int,
        isLast: Boolean,
    ) {
        val flagByte: Byte = if (isLast) 1 else 0
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, chunkNonce(nonceBase, chunkIndex)))
        cipher.updateAAD(byteArrayOf(flagByte))
        val encrypted = cipher.doFinal(plain, 0, length)
        out.writeByte(flagByte.toInt())
        out.writeInt(encrypted.size)
        out.write(encrypted)
    }

    private fun chunkNonce(nonceBase: ByteArray, chunkIndex: Long): ByteArray {
        val buf = ByteBuffer.allocate(NONCE_BASE_BYTES + 4).order(ByteOrder.BIG_ENDIAN)
        buf.put(nonceBase)
        buf.putInt(chunkIndex.toInt())
        return buf.array()
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, PBKDF2_ITERATIONS, KEY_BITS)
        return try {
            val skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            SecretKeySpec(skf.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    private fun readFullyUpTo(input: InputStream, dest: ByteArray, offset: Int, maxLen: Int): Int {
        var total = 0
        while (total < maxLen) {
            val n = input.read(dest, offset + total, maxLen - total)
            if (n == -1) break
            total += n
        }
        return total
    }
}
