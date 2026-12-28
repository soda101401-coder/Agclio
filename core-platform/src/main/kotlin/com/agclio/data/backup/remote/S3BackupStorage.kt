package com.agclio.data.backup.remote

import android.util.Xml
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.time.Instant
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.xmlpull.v1.XmlPullParser

data class RemoteBackupItem(
    val name: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
)

interface BackupRemoteStorage {
    fun testConnection(): Result<Unit>
    fun upload(name: String, source: File): Result<Unit>
    fun list(): Result<List<RemoteBackupItem>>
    fun download(name: String, target: File): Result<Unit>
    fun delete(name: String): Result<Unit>
}

data class S3BackupConfig(
    val endpoint: String,
    val bucket: String,
    val region: String = "auto",
    val prefix: String = "agclio-backups",
    val accessKey: String,
    val secretKey: String,
    val sessionToken: String? = null,
    val pathStyle: Boolean = true,
)

/**
 * S3-compatible remote backup storage (AWS S3, Cloudflare R2, MinIO, Ceph RGW).
 * Signs `Content-Type` on PUT for Ceph RGW compatibility and verifies credentials via
 * `ListObjectsV2` with `max-keys=0`.
 */
class S3BackupStorage(
    private val config: S3BackupConfig,
    private val client: OkHttpClient = defaultBackupHttpClient(),
) : BackupRemoteStorage {

    override fun testConnection(): Result<Unit> = runCatching {
        val query = S3SigV4.buildCanonicalQuery(mapOf("list-type" to "2", "max-keys" to "0"))
        val url = buildBucketUrl(objectKey = null, canonicalQuery = query)
        val headers = S3SigV4.signHeaders(
            method = "GET",
            url = url,
            canonicalQuery = query,
            payloadSha256 = EMPTY_SHA256,
            accessKey = config.accessKey,
            secretKey = config.secretKey,
            region = config.region.ifBlank { "auto" },
            sessionToken = config.sessionToken,
        )
        val req = Request.Builder().url(url).get().apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("S3 connection test failed: HTTP ${resp.code}")
            }
        }
    }

    override fun upload(name: String, source: File): Result<Unit> = runCatching {
        val key = objectKeyFor(name)
        val url = buildBucketUrl(objectKey = key, canonicalQuery = "")
        val payloadHash = S3SigV4.sha256Hex(source)
        val contentType = "application/octet-stream"
        val headers = S3SigV4.signHeaders(
            method = "PUT",
            url = url,
            canonicalQuery = "",
            payloadSha256 = payloadHash,
            accessKey = config.accessKey,
            secretKey = config.secretKey,
            region = config.region.ifBlank { "auto" },
            sessionToken = config.sessionToken,
            extraHeaders = mapOf("Content-Type" to contentType),
        )
        val req = Request.Builder()
            .url(url)
            .put(source.asRequestBody(contentType.toMediaType()))
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("S3 upload failed: HTTP ${resp.code}")
            }
        }
    }

    override fun list(): Result<List<RemoteBackupItem>> = runCatching {
        val prefix = normalizedPrefix()
        val params = linkedMapOf("list-type" to "2")
        if (prefix.isNotEmpty()) params["prefix"] = prefix
        val query = S3SigV4.buildCanonicalQuery(params)
        val url = buildBucketUrl(objectKey = null, canonicalQuery = query)
        val headers = S3SigV4.signHeaders(
            method = "GET",
            url = url,
            canonicalQuery = query,
            payloadSha256 = EMPTY_SHA256,
            accessKey = config.accessKey,
            secretKey = config.secretKey,
            region = config.region.ifBlank { "auto" },
            sessionToken = config.sessionToken,
        )
        val req = Request.Builder().url(url).get().apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        val xml = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("S3 list failed: HTTP ${resp.code}")
            }
            resp.body?.string().orEmpty()
        }
        parseListXml(xml, prefix)
    }

    override fun download(name: String, target: File): Result<Unit> = runCatching {
        val key = objectKeyFor(name)
        val url = buildBucketUrl(objectKey = key, canonicalQuery = "")
        val headers = S3SigV4.signHeaders(
            method = "GET",
            url = url,
            canonicalQuery = "",
            payloadSha256 = EMPTY_SHA256,
            accessKey = config.accessKey,
            secretKey = config.secretKey,
            region = config.region.ifBlank { "auto" },
            sessionToken = config.sessionToken,
        )
        val req = Request.Builder().url(url).get().apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("S3 download failed: HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IOException("Empty S3 response body")
            target.parentFile?.mkdirs()
            body.byteStream().use { input ->
                target.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            }
        }
    }

    override fun delete(name: String): Result<Unit> = runCatching {
        val key = objectKeyFor(name)
        val url = buildBucketUrl(objectKey = key, canonicalQuery = "")
        val headers = S3SigV4.signHeaders(
            method = "DELETE",
            url = url,
            canonicalQuery = "",
            payloadSha256 = EMPTY_SHA256,
            accessKey = config.accessKey,
            secretKey = config.secretKey,
            region = config.region.ifBlank { "auto" },
            sessionToken = config.sessionToken,
        )
        val req = Request.Builder().url(url).delete().apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 404) {
                throw IOException("S3 delete failed: HTTP ${resp.code}")
            }
        }
    }

    private fun normalizedPrefix(): String {
        val clean = config.prefix.trim().trim('/')
        return if (clean.isEmpty()) "" else "$clean/"
    }

    private fun objectKeyFor(name: String): String {
        val safeName = name.trim().trimStart('/')
        require(safeName.isNotEmpty() && !safeName.contains("..")) { "Invalid backup object name" }
        return normalizedPrefix() + safeName
    }

    private fun buildBucketUrl(objectKey: String?, canonicalQuery: String): HttpUrl {
        val base = config.endpoint.trim().trimEnd('/').toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid S3 endpoint URL")
        val bucket = config.bucket.trim()
        require(bucket.isNotEmpty()) { "S3 bucket name is required" }

        val builder = base.newBuilder()
        if (config.pathStyle) {
            builder.addPathSegment(bucket)
        } else {
            builder.host("$bucket.${base.host}")
        }
        if (!objectKey.isNullOrEmpty()) {
            objectKey.split('/').filter { it.isNotEmpty() }.forEach { builder.addPathSegment(it) }
        }
        if (canonicalQuery.isNotEmpty()) {
            builder.encodedQuery(canonicalQuery)
        }
        return builder.build()
    }

    private fun parseListXml(xml: String, prefix: String): List<RemoteBackupItem> {
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(StringReader(xml))
        }
        val items = mutableListOf<RemoteBackupItem>()
        var inContents = false
        var key = ""
        var size = 0L
        var modifiedMs = 0L
        var currentTag: String? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name
                    if (tag == "Contents") {
                        inContents = true
                        key = ""
                        size = 0L
                        modifiedMs = 0L
                    } else if (inContents) {
                        currentTag = tag
                    }
                }
                XmlPullParser.TEXT -> if (inContents && currentTag != null) {
                    val text = parser.text.orEmpty()
                    when (currentTag) {
                        "Key" -> key += text
                        "Size" -> size = text.trim().toLongOrNull() ?: size
                        "LastModified" -> modifiedMs = runCatching { Instant.parse(text.trim()).toEpochMilli() }.getOrDefault(modifiedMs)
                    }
                }
                XmlPullParser.END_TAG -> {
                    val tag = parser.name
                    if (tag == "Contents") {
                        inContents = false
                        val name = key.trim().removePrefix(prefix)
                        if (name.isNotEmpty() && !name.contains('/') && isSupportedBackupFile(name)) {
                            items.add(RemoteBackupItem(name = name, sizeBytes = size, lastModifiedMs = modifiedMs))
                        }
                    }
                    currentTag = null
                }
            }
            event = parser.next()
        }
        return items.sortedByDescending { it.lastModifiedMs }
    }

    companion object {
        private val EMPTY_SHA256 = S3SigV4.sha256Hex(ByteArray(0))
    }
}

internal fun isSupportedBackupFile(name: String): Boolean =
    name.endsWith(".agclbk", ignoreCase = true) ||
        name.endsWith(".agclio-linux", ignoreCase = true) ||
        name.endsWith(".zip", ignoreCase = true) ||
        name.endsWith(".tar.gz", ignoreCase = true)

internal fun defaultBackupHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(120, TimeUnit.SECONDS)
    .writeTimeout(120, TimeUnit.SECONDS)
    .followRedirects(false)
    .build()
