package com.agclio.data.backup.remote

import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import okhttp3.HttpUrl

/**
 * AWS Signature Version 4 request signer for S3-compatible endpoints (AWS S3, Cloudflare R2,
 * MinIO, Ceph RGW). Uses RFC 3986 encoding, streaming 64 KiB file SHA-256, and includes the
 * mandatory blank line between canonical headers and signed headers.
 */
internal object S3SigV4 {
    private val AMZ_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US).withZone(ZoneOffset.UTC)
    private val DATE_STAMP_FMT = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.US).withZone(ZoneOffset.UTC)
    private const val STREAM_BUFFER_BYTES = 64 * 1024

    fun signHeaders(
        method: String,
        url: HttpUrl,
        canonicalQuery: String,
        payloadSha256: String,
        accessKey: String,
        secretKey: String,
        region: String,
        sessionToken: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        now: Instant = Instant.now(),
    ): Map<String, String> {
        val amzDate = AMZ_DATE_FMT.format(now)
        val dateStamp = DATE_STAMP_FMT.format(now)
        val service = "s3"

        val headers = linkedMapOf<String, String>()
        headers["host"] = hostHeader(url)
        headers["x-amz-content-sha256"] = payloadSha256
        headers["x-amz-date"] = amzDate
        if (!sessionToken.isNullOrBlank()) {
            headers["x-amz-security-token"] = sessionToken.trim()
        }
        for ((k, v) in extraHeaders) {
            headers[k.lowercase(Locale.US).trim()] = v.trim()
        }

        val sorted = headers.entries.sortedBy { it.key }
        val canonicalHeaders = buildString {
            for ((k, v) in sorted) {
                append(k).append(':').append(v).append('\n')
            }
        }
        val signedHeaders = sorted.joinToString(";") { it.key }
        val canonicalUri = canonicalUri(url)

        // Blank line after canonicalHeaders (canonicalHeaders already ends with '\n') is mandatory.
        val canonicalRequest = buildString {
            append(method.uppercase(Locale.US)).append('\n')
            append(canonicalUri).append('\n')
            append(canonicalQuery).append('\n')
            append(canonicalHeaders).append('\n')
            append(signedHeaders).append('\n')
            append(payloadSha256)
        }

        val credentialScope = "$dateStamp/$region/$service/aws4_request"
        val stringToSign = buildString {
            append("AWS4-HMAC-SHA256\n")
            append(amzDate).append('\n')
            append(credentialScope).append('\n')
            append(sha256Hex(canonicalRequest.toByteArray(Charsets.UTF_8)))
        }

        val kDate = hmacSha256("AWS4$secretKey".toByteArray(Charsets.UTF_8), dateStamp)
        val kRegion = hmacSha256(kDate, region)
        val kService = hmacSha256(kRegion, service)
        val kSigning = hmacSha256(kService, "aws4_request")
        val signature = hmacSha256(kSigning, stringToSign).toHexLower()

        val authorization =
            "AWS4-HMAC-SHA256 Credential=$accessKey/$credentialScope, SignedHeaders=$signedHeaders, Signature=$signature"

        val result = linkedMapOf<String, String>()
        result["x-amz-content-sha256"] = payloadSha256
        result["x-amz-date"] = amzDate
        if (!sessionToken.isNullOrBlank()) {
            result["x-amz-security-token"] = sessionToken.trim()
        }
        for ((k, v) in extraHeaders) {
            result[k] = v.trim()
        }
        result["Authorization"] = authorization
        return result
    }

    fun buildCanonicalQuery(params: Map<String, String>): String =
        params.entries
            .map { (k, v) -> uriEncode(k) to uriEncode(v) }
            .sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
            .joinToString("&") { "${it.first}=${it.second}" }

    fun uriEncode(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size * 2)
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            val isUnreserved = (b in 'A'.code..'Z'.code) ||
                (b in 'a'.code..'z'.code) ||
                (b in '0'.code..'9'.code) ||
                b == '-'.code || b == '_'.code || b == '.'.code || b == '~'.code
            if (isUnreserved) {
                sb.append(b.toChar())
            } else {
                sb.append('%')
                sb.append(HEX_UPPER[(b ushr 4) and 0x0F])
                sb.append(HEX_UPPER[b and 0x0F])
            }
        }
        return sb.toString()
    }

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().toHexLower()
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexLower()

    internal fun canonicalUri(url: HttpUrl): String {
        val segments = url.pathSegments
        if (segments.isEmpty() || (segments.size == 1 && segments[0].isEmpty())) return "/"
        val joined = segments.joinToString("/") { uriEncode(it) }
        return "/$joined"
    }

    internal fun hostHeader(url: HttpUrl): String {
        val defaultPort = (url.scheme == "https" && url.port == 443) || (url.scheme == "http" && url.port == 80)
        return if (defaultPort) url.host else "${url.host}:${url.port}"
    }

    private fun hmacSha256(key: ByteArray, data: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
    }

    private fun ByteArray.toHexLower(): String {
        val sb = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_LOWER[(v ushr 4) and 0x0F])
            sb.append(HEX_LOWER[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX_UPPER = "0123456789ABCDEF".toCharArray()
    private val HEX_LOWER = "0123456789abcdef".toCharArray()
}
