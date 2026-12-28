package com.agclio.data.backup.remote

import java.io.File
import java.nio.file.Files
import java.time.Instant
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BackupCryptoAndSigV4Test {

    @Test
    fun multiChunkEncryptDecryptRoundTrip() {
        val dir = Files.createTempDirectory("agclio-bk-test").toFile()
        try {
            val plain = File(dir, "plain.bin")
            val enc = File(dir, "enc.agclbk")
            val dec = File(dir, "dec.bin")
            // 600 KiB spans 3 chunks (256 KiB + 256 KiB + 88 KiB)
            val data = ByteArray(600 * 1024) { i -> ((i * 31 + 7) and 0xff).toByte() }
            plain.writeBytes(data)

            BackupCrypto.encryptFile(plain, enc, "correct-horse-battery".toCharArray())
            BackupCrypto.decryptFile(enc, dec, "correct-horse-battery".toCharArray())

            assertArrayEquals(data, dec.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun wrongPassphraseAndTruncatedStreamFailAuthentication() {
        val dir = Files.createTempDirectory("agclio-bk-fail").toFile()
        try {
            val plain = File(dir, "plain.bin")
            val enc = File(dir, "enc.agclbk")
            val dec = File(dir, "dec.bin")
            plain.writeBytes(ByteArray(300 * 1024) { it.toByte() })

            BackupCrypto.encryptFile(plain, enc, "secret-passphrase-1".toCharArray())

            try {
                BackupCrypto.decryptFile(enc, dec, "wrong-passphrase-2".toCharArray())
                fail("Expected BackupDecryptionException with wrong passphrase")
            } catch (_: BackupDecryptionException) {
                // expected
            }

            // Truncate final chunk to verify isLast AAD prevents silent truncation
            val truncated = File(dir, "trunc.agclbk")
            val all = enc.readBytes()
            truncated.writeBytes(all.copyOf(all.size - 1024))
            try {
                BackupCrypto.decryptFile(truncated, dec, "secret-passphrase-1".toCharArray())
                fail("Expected BackupDecryptionException on truncated ciphertext")
            } catch (_: BackupDecryptionException) {
                assertTrue(true)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sigV4EncodesRfc3986AndStripsDefaultPort() {
        assertEquals("a%20b~c_d-e.f", S3SigV4.uriEncode("a b~c_d-e.f"))
        val query = S3SigV4.buildCanonicalQuery(
            mapOf("prefix" to "agclio backups/test", "list-type" to "2", "max-keys" to "0")
        )
        assertEquals("list-type=2&max-keys=0&prefix=agclio%20backups%2Ftest", query)

        val url = "https://s3.us-east-1.amazonaws.com:443/my-bucket/file:1".toHttpUrl()
        assertEquals("s3.us-east-1.amazonaws.com", S3SigV4.hostHeader(url))
        assertEquals("/my-bucket/file%3A1", S3SigV4.canonicalUri(url))

        val headers = S3SigV4.signHeaders(
            method = "GET",
            url = url,
            canonicalQuery = query,
            payloadSha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            accessKey = "AKIAEXAMPLE",
            secretKey = "SECRETEXAMPLE",
            region = "us-east-1",
            now = Instant.parse("2026-12-28T12:00:00Z"),
        )
        val auth = headers["Authorization"]!!
        assertTrue(auth.startsWith("AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/20261228/us-east-1/s3/aws4_request,"))
        assertTrue(auth.contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date,"))
    }
}
