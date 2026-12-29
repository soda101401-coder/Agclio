package com.agclio.data.local

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response

/** One logical route may resume only the same selected HTTP representation. */
internal object VerifiedHttpDownload {
    private val CONTENT_RANGE = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)
    private data class Range(val start: Long, val end: Long, val total: Long) {
        val count get() = end - start + 1
    }
    private data class Validator(val header: String, val value: String) {
        fun isCompatible(response: Response) = response.header(header)?.let { it == value } ?: true
    }

    fun downloadRoute(
        client: OkHttpClient,
        url: String,
        destination: File,
        userAgent: String,
        progress: ((Long, Long) -> Unit)?,
    ) {
        val parent = destination.absoluteFile.parentFile ?: throw IOException("Missing download directory")
        val stage = File.createTempFile(".github-", ".part", parent)
        try {
            var offset = 0L
            var total: Long? = null
            var validator: Validator? = null
            var restarted = false
            while (true) {
                val request = Request.Builder().url(url).header("User-Agent", userAgent)
                    .header("Accept-Encoding", "identity").apply {
                        if (offset > 0) {
                            header("Range", "bytes=$offset-")
                            header("If-Range", checkNotNull(validator).value)
                        }
                    }.build()
                val complete = client.newCall(request).execute().use { response ->
                    if (response.code == 416 && offset > 0 && !restarted) {
                        // The representation may have changed. Request a fresh body,
                        // never accept an unconfirmed local prefix as completed.
                        restarted = true
                        offset = 0
                        total = null
                        validator = null
                        stage.writeBytes(byteArrayOf())
                        return@use false
                    }
                    if (response.code != 200 && response.code != 206) throw IOException("HTTP ${response.code}")
                    if (response.header("Content-Encoding")?.equals("identity", true) == false) {
                        throw IOException("Unexpected content encoding")
                    }
                    val body = response.body ?: throw IOException("Empty response body")
                    if (response.code == 200) {
                        // A server ignoring Range (or failing If-Range) returns a
                        // full representation. Discard the old prefix, not append.
                        val length = body.contentLength()
                        if (length < 0 && response.protocol in setOf(Protocol.HTTP_1_0, Protocol.HTTP_1_1) &&
                            !response.header("Transfer-Encoding").orEmpty().equals("chunked", true)) {
                            throw IOException("Response has no confirmed message length")
                        }
                        writeBody(stage, false, body.byteStream(), length, 0, length, progress)
                        return@use true
                    }

                    val range = parseRange(response.header("Content-Range"))
                    if (range.start != offset || total?.let { it != range.total } == true ||
                        (body.contentLength() >= 0 && body.contentLength() != range.count)) {
                        throw IOException("HTTP 206 Content-Range mismatch")
                    }
                    if (offset > 0 && validator?.isCompatible(response) != true) {
                        throw IOException("HTTP download representation changed")
                    }
                    if (range.end < range.total - 1 && offset == 0L) {
                        // A strong validator is protocol evidence for combining
                        // bytes; don't stitch two unidentifiable representations.
                        validator = strongValidator(response)
                            ?: throw IOException("HTTP 206 has no resume validator")
                    }
                    if (stage.length() != offset) throw IOException("Download prefix changed")
                    writeBody(stage, offset > 0, body.byteStream(), range.count, offset, range.total, progress)
                    offset = range.end + 1
                    total = range.total
                    offset == range.total
                }
                if (complete) {
                    Files.move(stage.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    return
                }
            }
        } finally {
            stage.delete()
        }
    }

    private fun parseRange(value: String?): Range {
        val fields = value?.trim()?.let(CONTENT_RANGE::matchEntire)?.groupValues
            ?: throw IOException("HTTP 206 missing or invalid Content-Range")
        val start = fields[1].toLongOrNull() ?: throw IOException("Invalid range start")
        val end = fields[2].toLongOrNull() ?: throw IOException("Invalid range end")
        val total = fields[3].toLongOrNull() ?: throw IOException("Invalid range total")
        if (start > end || end >= total) throw IOException("Invalid Content-Range bounds")
        return Range(start, end, total)
    }

    private fun strongValidator(response: Response): Validator? {
        response.header("ETag")?.trim()?.takeIf {
            it.length >= 2 && it.startsWith('"') && it.endsWith('"')
        }?.let { return Validator("ETag", it) }
        // RFC 9110: Last-Modified can be used as a strong validator when the
        // origin Date is at least 60s later than the modification instant.
        val modified = response.header("Last-Modified") ?: return null
        val date = response.header("Date") ?: return null
        val seconds = runCatching {
            java.time.Duration.between(
                ZonedDateTime.parse(modified, DateTimeFormatter.RFC_1123_DATE_TIME),
                ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME)
            ).seconds
        }.getOrNull() ?: return null
        return if (seconds >= 60) Validator("Last-Modified", modified) else null
    }

    private fun writeBody(
        stage: File, append: Boolean, input: java.io.InputStream, expected: Long,
        offset: Long, total: Long, progress: ((Long, Long) -> Unit)?,
    ) {
        var received = 0L
        val buffer = ByteArray(64 * 1024)
        input.use { src ->
            FileOutputStream(stage, append).use { out ->
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("Download interrupted")
                    val read = src.read(buffer)
                    if (read < 0) break
                    if (expected >= 0 && read.toLong() > expected - received) throw IOException("Response exceeds range length")
                    out.write(buffer, 0, read)
                    received += read
                    progress?.invoke(offset + received, total)
                }
            }
        }
        if (expected >= 0 && received != expected) throw IOException("Incomplete HTTP response")
    }
}
