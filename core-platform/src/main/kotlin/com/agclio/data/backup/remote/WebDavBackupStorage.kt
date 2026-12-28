package com.agclio.data.backup.remote

import android.util.Xml
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.net.URLDecoder
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser

data class WebDavBackupConfig(
    val baseUrl: String,
    val directory: String = "agclio-backups",
    val username: String,
    val password: String,
)

/**
 * WebDAV remote backup storage supporting HTTP 207 Multi-Status, namespace-aware XML parsing,
 * proper URL path-segment encoding, and percent-decoded `href` extraction.
 */
class WebDavBackupStorage(
    private val config: WebDavBackupConfig,
    private val client: OkHttpClient = defaultBackupHttpClient(),
) : BackupRemoteStorage {

    private val authHeader: String
        get() = Credentials.basic(config.username, config.password, Charsets.UTF_8)

    override fun testConnection(): Result<Unit> = runCatching {
        val url = buildDirectoryUrl(fileName = null)
        val req = Request.Builder()
            .url(url)
            .method("PROPFIND", EMPTY_PROPFIND_BODY.toRequestBody(XML_MEDIA_TYPE))
            .header("Authorization", authHeader)
            .header("Depth", "0")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 207) {
                throw IOException("WebDAV connection test failed: HTTP ${resp.code}")
            }
        }
    }

    override fun upload(name: String, source: File): Result<Unit> = runCatching {
        ensureDirectoryExists()
        val url = buildDirectoryUrl(fileName = name)
        val req = Request.Builder()
            .url(url)
            .put(source.asRequestBody("application/octet-stream".toMediaType()))
            .header("Authorization", authHeader)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("WebDAV upload failed: HTTP ${resp.code}")
            }
        }
    }

    override fun list(): Result<List<RemoteBackupItem>> = runCatching {
        val url = buildDirectoryUrl(fileName = null)
        val req = Request.Builder()
            .url(url)
            .method("PROPFIND", LIST_PROPFIND_BODY.toRequestBody(XML_MEDIA_TYPE))
            .header("Authorization", authHeader)
            .header("Depth", "1")
            .build()
        val xml = client.newCall(req).execute().use { resp ->
            if (resp.code == 404) return@runCatching emptyList()
            if (!resp.isSuccessful && resp.code != 207) {
                throw IOException("WebDAV list failed: HTTP ${resp.code}")
            }
            resp.body?.string().orEmpty()
        }
        parsePropfindXml(xml)
    }

    override fun download(name: String, target: File): Result<Unit> = runCatching {
        val url = buildDirectoryUrl(fileName = name)
        val req = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", authHeader)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("WebDAV download failed: HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IOException("Empty WebDAV response body")
            target.parentFile?.mkdirs()
            body.byteStream().use { input ->
                target.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            }
        }
    }

    override fun delete(name: String): Result<Unit> = runCatching {
        val url = buildDirectoryUrl(fileName = name)
        val req = Request.Builder()
            .url(url)
            .delete()
            .header("Authorization", authHeader)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 404) {
                throw IOException("WebDAV delete failed: HTTP ${resp.code}")
            }
        }
    }

    private fun ensureDirectoryExists() {
        val dir = config.directory.trim().trim('/')
        if (dir.isEmpty()) return
        val url = buildDirectoryUrl(fileName = null)
        val req = Request.Builder()
            .url(url)
            .method("MKCOL", ByteArray(0).toRequestBody(null))
            .header("Authorization", authHeader)
            .build()
        client.newCall(req).execute().use { resp ->
            // 201 Created, 405 Method Not Allowed (already exists), 301/409 acceptable when parent exists
            if (!resp.isSuccessful && resp.code != 405 && resp.code != 301) {
                throw IOException("WebDAV MKCOL failed: HTTP ${resp.code}")
            }
        }
    }

    private fun buildDirectoryUrl(fileName: String?): HttpUrl {
        val base = config.baseUrl.trim().trimEnd('/').toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid WebDAV URL")
        val builder = base.newBuilder()
        config.directory.trim().trim('/').split('/').filter { it.isNotEmpty() }.forEach {
            builder.addPathSegment(it)
        }
        if (!fileName.isNullOrBlank()) {
            val clean = fileName.trim().trimStart('/')
            require(!clean.contains('/') && !clean.contains("..")) { "Invalid WebDAV file name" }
            builder.addPathSegment(clean)
        }
        return builder.build()
    }

    private fun parsePropfindXml(xml: String): List<RemoteBackupItem> {
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(StringReader(xml))
        }
        val items = mutableListOf<RemoteBackupItem>()
        var inResponse = false
        var inResourceType = false
        var isCollection = false
        var href = ""
        var contentLength = 0L
        var modifiedMs = 0L
        var currentTag: String? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name
                    when (tag) {
                        "response" -> {
                            inResponse = true
                            inResourceType = false
                            isCollection = false
                            href = ""
                            contentLength = 0L
                            modifiedMs = 0L
                        }
                        "resourcetype" -> if (inResponse) inResourceType = true
                        "collection" -> if (inResourceType) isCollection = true
                        else -> if (inResponse) currentTag = tag
                    }
                }
                XmlPullParser.TEXT -> if (inResponse && currentTag != null) {
                    val text = parser.text.orEmpty()
                    when (currentTag) {
                        "href" -> href += text
                        "getcontentlength" -> contentLength = text.trim().toLongOrNull() ?: contentLength
                        "getlastmodified" -> modifiedMs = parseRfc1123(text.trim()).takeIf { it > 0L } ?: modifiedMs
                    }
                }
                XmlPullParser.END_TAG -> {
                    val tag = parser.name
                    when (tag) {
                        "resourcetype" -> inResourceType = false
                        "response" -> {
                            inResponse = false
                            val cleanHref = href.trim()
                            if (!isCollection && cleanHref.isNotEmpty()) {
                                val rawName = cleanHref.trimEnd('/').substringAfterLast('/')
                                val decoded = runCatching {
                                    URLDecoder.decode(rawName, "UTF-8")
                                }.getOrDefault(rawName)
                                if (decoded.isNotEmpty() && isSupportedBackupFile(decoded)) {
                                    items.add(
                                        RemoteBackupItem(
                                            name = decoded,
                                            sizeBytes = contentLength,
                                            lastModifiedMs = modifiedMs,
                                        )
                                    )
                                }
                            }
                        }
                    }
                    currentTag = null
                }
            }
            event = parser.next()
        }
        return items.sortedByDescending { it.lastModifiedMs }
    }

    private fun parseRfc1123(value: String): Long = runCatching {
        ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }.getOrDefault(0L)

    companion object {
        private val XML_MEDIA_TYPE = "application/xml; charset=utf-8".toMediaType()
        private const val EMPTY_PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>"""
        private const val LIST_PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/><D:getlastmodified/></D:prop></D:propfind>"""
    }
}
