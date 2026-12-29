package com.agclio.data.backup.remote

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Drive resumable upload receipts report a cumulative *inclusive* Range.
 * A sent request is not a receipt. If the transport loses one, query status
 * before sending more bytes, and require a 200/201 completion receipt.
 */
internal class DriveResumableUpload(
    client: OkHttpClient,
    private val chunkSize: Int = 8 * 1024 * 1024,
) {
    // The protocol, not OkHttp's generic retries, owns replay after unknown results.
    private val http = client.newBuilder().retryOnConnectionFailure(false).build()

    private data class Ack(val code: Int, val range: String?)

    fun upload(sessionUri: String, source: File, total: Long) {
        require(chunkSize > 0 && chunkSize % (256 * 1024) == 0)
        require(total >= 0)
        val buffer = ByteArray(chunkSize)
        RandomAccessFile(source, "r").use { input ->
            if (input.length() != total) throw IOException("Google Drive 上传源大小已变化")
            var confirmed = 0L
            var attemptedEnd = 0L
            var stalled = 0
            while (true) {
                val ack = if (total > 0 && confirmed == total) {
                    // All bytes acknowledged but no final receipt yet.
                    queryStatus(sessionUri, total)
                } else {
                    val length = minOf(chunkSize.toLong(), total - confirmed).toInt()
                    input.seek(confirmed)
                    // Premature EOF is a failure; never silently publish a short file.
                    input.readFully(buffer, 0, length)
                    attemptedEnd = maxOf(attemptedEnd, confirmed + length)
                    val range = if (total == 0L) "bytes */0" else
                        "bytes $confirmed-${confirmed + length - 1}/$total"
                    val sent = try {
                        put(sessionUri, range, buffer, length)
                    } catch (_: IOException) {
                        // Receipt lost; determine exactly what the native service received.
                        queryStatus(sessionUri, total)
                    }
                    if (isTransient(sent.code)) queryStatus(sessionUri, total) else sent
                }

                when (ack.code) {
                    200, 201 -> {
                        if (attemptedEnd != total || input.length() != total) {
                            throw IOException("Google Drive 返回了无法确认的提前完成回执")
                        }
                        return
                    }
                    308 -> {
                        val next = confirmedOffset(ack.range, total)
                        if (next < confirmed || next > attemptedEnd) {
                            throw IOException("Google Drive 返回了与已发送数据不符的 Range")
                        }
                        stalled = if (next == confirmed) stalled + 1 else 0
                        if (stalled >= MAX_NO_PROGRESS) throw IOException("Google Drive 上传未确认进度")
                        confirmed = next
                    }
                    else -> throw IOException("Google Drive 分片上传失败 (HTTP ${ack.code})")
                }
            }
        }
    }

    private fun queryStatus(uri: String, total: Long): Ack {
        var last: IOException? = null
        repeat(MAX_NO_PROGRESS) {
            try {
                val ack = put(uri, "bytes */$total", ByteArray(0), 0)
                if (!isTransient(ack.code)) return ack
                last = IOException("Google Drive 查询上传状态失败 (HTTP ${ack.code})")
            } catch (e: IOException) {
                last = e
            }
        }
        throw last ?: IOException("Google Drive 上传结果无法确认")
    }

    private fun put(uri: String, range: String, buffer: ByteArray, length: Int): Ack {
        val req = Request.Builder().url(uri)
            .header("Content-Range", range)
            .put(buffer.toRequestBody(OCTET_MEDIA_TYPE, 0, length)).build()
        return http.newCall(req).execute().use { response ->
            Ack(response.code, response.header("Range"))
        }
    }

    companion object {
        private const val MAX_NO_PROGRESS = 3
        private val OCTET_MEDIA_TYPE = "application/octet-stream".toMediaType()
        private val RANGE = Regex("bytes=0-([0-9]+)")

        private fun isTransient(code: Int) = code == 408 || code == 429 || code in 500..599

        /** Drive specifies no Range in 308 = no bytes received. */
        internal fun confirmedOffset(range: String?, total: Long): Long {
            if (range == null) return 0L
            val last = RANGE.matchEntire(range.trim())?.groupValues?.getOrNull(1)?.toLongOrNull()
                ?: throw IOException("Google Drive 返回了无效上传 Range")
            if (last < 0 || last >= total) throw IOException("Google Drive 返回了越界上传 Range")
            return last + 1
        }
    }
}
