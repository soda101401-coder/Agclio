package ai.antigem.data.remote

import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Request
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.remote.services.AgyProjectService
import android.util.LruCache

/**
 * App media access and preview caching. Use the shared filesystem first;
 * retain AGY Hub ReadFile only for legacy Agent-specific artifacts.
 */
object HubMediaResolver {
    private const val TAG = "HubMediaResolver"
    private val FLUSH_RETRY_BACKOFFS_MS = longArrayOf(150L, 400L)

    // Store raw binary bytes and MIME type only; synthesize data: URIs on demand for legacy callers
    // so cached images never inflate RAM with duplicate UTF-16 Base64 strings.
    private class CachedImage(
        val bytes: ByteArray,
        val mime: String,
        val hubDocument: Boolean = false
    ) {
        fun toDataUri(): String = "data:$mime;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}"
    }

    private val imageRamCache: LruCache<String, CachedImage> by lazy {
        object : LruCache<String, CachedImage>(32 * 1024 * 1024) {
            override fun sizeOf(key: String, value: CachedImage): Int =
                cacheWeight(key, value.mime, value.bytes.size)
        }
    }
    private val documentRamCache: LruCache<String, String> by lazy {
        object : LruCache<String, String>(8 * 1024 * 1024) {
            override fun sizeOf(key: String, value: String): Int = cacheWeight(key, value)
        }
    }

    private fun cacheWeight(key: String, text: String, bytes: Int = 0): Int =
        (128L + 2L * key.length + 2L * text.length + bytes).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    // Bound the lock count while letting unrelated media resolve concurrently.
    private val mediaDownloadLocks = Array(16) { Mutex() }
    private val imageDownloadLocks = Array(16) { Mutex() }
    private fun lockFor(locks: Array<Mutex>, key: String): Mutex =
        locks[(key.hashCode() and Int.MAX_VALUE) % locks.size]

    private fun cacheScope(): String = RustPublicServices.mediaCacheScope()
    private fun cacheKey(path: String, scope: String = cacheScope()): String =
        scope + "\n" + normalizeKey(path)

    private fun sha256Hex(input: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private val externalDownloadClient by lazy {
        SharedHttpClient.root.newBuilder().connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(10, java.util.concurrent.TimeUnit.MINUTES).build()
    }

    fun normalizeKey(uriOrPath: String): String {
        return uriOrPath.trim().removePrefix("file://")
    }

    /**
     * Produces a bounded, deterministic disk cache key for [source].
     * Data URIs are SHA-256 hashed so huge inline payloads never become giant cache filenames.
     */
    fun stableDiskCacheKey(source: String): String =
        scopedDiskCacheKey(source, if (source.isBlank() || source.trimStart().startsWith("data:", true)) "" else cacheScope())

    internal fun scopedDiskCacheKey(source: String, scope: String): String {
        val trimmed = source.trim()
        if (trimmed.isBlank()) return ""
        if (trimmed.startsWith("data:", ignoreCase = true)) {
            return "data|" + sha256Hex(trimmed)
        }
        return "media|" + sha256Hex(scope + "\n" + normalizeKey(trimmed))
    }

    /**
     * Returns true when Coil's default HTTP/File fetchers cannot reliably fetch [source] on their own
     * (bridge attachments, bridge HTTP URLs, or non-directly-readable managed/remote/hub paths).
     */
    fun needsCustomFetch(source: String): Boolean {
        val s = source.trim()
        if (s.isBlank()) return false
        if (isBridgeFileUrl(s)) return true
        if (s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true)) {
            return AuthPreferences.isBridgeUrl(AuthPreferences.rebaseBridgeUrl(s))
        }
        if (s.startsWith("content://", ignoreCase = true) || s.startsWith("data:", ignoreCase = true)) {
            return false
        }
        // Translate file:// through the same owner-aware path resolver as downloads.
        return s.startsWith("file://") || "://" !in s
    }

    fun invalidateDocument(path: String) {
        val key = cacheKey(path)
        documentRamCache.remove(key)
        imageRamCache.remove(key)
    }

    fun getImageBytes(uriOrPath: String): ByteArray? =
        imageRamCache.get(cacheKey(uriOrPath))?.bytes

    /** A file served by the IDE bridge (Claude chat attachments): needs the bridge's auth header, so Coil cannot load it. */
    fun isBridgeFileUrl(uri: String): Boolean =
        uri.startsWith(ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/claude/attachments/") ||
            uri.startsWith(ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/attachments/project/")

    /** Downloads a bridge file with the authenticated client (null when it is gone or the bridge is offline). */
    suspend fun fetchBridgeFile(url: String): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            BridgeHttpClient.client.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.bytes() else null
            }
        }.getOrNull()
    }

    /** Saves a bridge file into the app cache (to open it with another app or the file viewer), straight to disk. */
    suspend fun downloadBridgeFile(context: Context, url: String, name: String): File? = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "claude-attachments/" + java.util.UUID.randomUUID()).apply { mkdirs() }
        val safeName = name.substringAfterLast('/').substringAfterLast('\\').takeUnless {
            it.isBlank() || it == "." || it == ".."
        } ?: "attachment"
        val target = File(dir, safeName)
        if (streamToFile(url, target) { }) {
            ai.antigem.data.files.CacheJanitor.trimAll(context)
            target
        } else {
            dir.delete()
            null
        }
    }

    /** How to play or read a media file without copying it first: a file or link the app opens itself, or a bridge stream. */
    data class MediaStream(
        val uri: android.net.Uri,
        val headers: Map<String, String>,
        val viaBridge: Boolean,
        val connectionScope: String? = if (viaBridge) RustPublicServices.editorConnectionScope() else null
    )

    /** Android's native media APIs do not use the OkHttp routing interceptor.
     * Resolve the same authenticated file request on IO before native playback or metadata extraction. */
    suspend fun nativeMediaStream(stream: MediaStream): MediaStream = withContext(Dispatchers.IO) {
        if (!stream.viaBridge) return@withContext stream
        val scope = stream.connectionScope
            ?: throw IOException("文件所属连接不可用。")
        if (scope != RustPublicServices.editorConnectionScope())
            throw IOException("媒体所属连接已切换，请重新打开文件。")
        val url = stream.uri.toString()
        if (!AuthPreferences.isBridgeUrl(url))
            throw IOException("媒体所属连接已切换，请重新打开文件。")
        val request = Request.Builder().url(url)
            .tag(RustPublicServices.EditorRequest::class.java, RustPublicServices.EditorRequest(scope))
            .apply { stream.headers.forEach { (name, value) -> header(name, value) } }
            .get().build()
        val routed = RustPublicServices.route(request)
        if (routed == null) {
            if (!AuthPreferences.isRemoteEndpoint() && request.url.encodedPath == "/api/fs/raw")
                throw IOException("本地文件服务不可用。")
            return@withContext stream
        }
        val headers = routed.headers.names().associateWith { name -> routed.header(name).orEmpty() }
        stream.copy(uri = android.net.Uri.parse(routed.url.toString()), headers = headers)
    }

    /** The security headers every bridge request needs (also for players that fetch the stream themselves). */
    fun bridgeHeaders(): Map<String, String> = buildMap {
        put(ai.antigem.data.preferences.AuthPreferences.currentFramedHeader, "true")
        ai.antigem.data.preferences.AuthPreferences.edgeHeader()?.let { (n, v) -> put(n, v) }
    }

    private fun bridgeRawUrl(path: String): String =
        ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl.trimEnd('/') +
            "/api/fs/raw?path=" + java.net.URLEncoder.encode(path, "UTF-8")

    private fun localPathOf(source: String): String =
        if (source.startsWith("file://")) runCatching { android.net.Uri.parse(source).path }.getOrNull() ?: source.removePrefix("file://")
        else source

    /** Shared projects and ordinary Android files can be read without starting any Agent.
     * Private managed paths must retain their file-service identity. */
    private fun directMediaFile(path: String): File? {
        if (AuthPreferences.isRemoteEndpoint()) return null
        RustPublicServices.sharedReadableFile(path)?.let { return it }
        if (RustPublicServices.isManagedFilePath(path)) return null
        return File(path).takeIf { it.isFile && it.canRead() }
    }

    /**
     * Where to play [source] from. A web link, `content://` uri or a file this phone can read is used directly. Anything
     * else is a file only the bridge sees (Server mode, or a Linux distro in local mode): it is streamed from
     * `/api/fs/raw`, which supports seeking and never loads the whole file into the bridge's memory.
     */
    fun mediaStreamFor(source: String): MediaStream {
        val s = source.trim()
        if (s.startsWith("http://") || s.startsWith("https://")) {
            val fixed = ai.antigem.data.preferences.AuthPreferences.rebaseBridgeUrl(s)
            if (!ai.antigem.data.preferences.AuthPreferences.isBridgeUrl(fixed)) return MediaStream(android.net.Uri.parse(s), emptyMap(), false)
            // /api/file/read loads the whole file into the bridge's memory; /api/fs/raw streams it
            val u = android.net.Uri.parse(fixed)
            val streamed = if (u.path?.endsWith("/api/file/read") == true) u.getQueryParameter("path")?.let(::bridgeRawUrl) else null
            return MediaStream(android.net.Uri.parse(streamed ?: fixed), bridgeHeaders(), true)
        }
        if (s.startsWith("content://")) return MediaStream(android.net.Uri.parse(s), emptyMap(), false)
        val path = localPathOf(s)
        directMediaFile(path)?.let {
            return MediaStream(android.net.Uri.fromFile(it), emptyMap(), false)
        }
        return MediaStream(android.net.Uri.parse(bridgeRawUrl(path)), bridgeHeaders(), true)
    }

    /** A readable file name for [source] (a path, a link, or a bridge link carrying `?path=`). */
    fun displayNameOf(source: String): String {
        val s = source.trim()
        val inner = runCatching { android.net.Uri.parse(s).getQueryParameter("path") }.getOrNull()
        val raw = (inner ?: s).substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')
        return runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw).ifBlank { "video" }
    }

    /** Copy one source into a caller-owned private staging file. HTTP and Hub files
     * stay binary and stream directly to disk; only legacy data URIs decode in RAM. */
    suspend fun copySourceTo(context: Context, source: String, target: File): Boolean = withContext(Dispatchers.IO) {
        val s = source.trim()
        if (s.isBlank()) return@withContext false
        val scope = cacheScope()
        val hubUrl = AuthPreferences.currentHubUrl
        val cached = getImageBytes(normalizeKey(s))
        if (cached != null) {
            return@withContext copyInputToFile(cached.inputStream(), target, cached.size.toLong()) {}
        }
        if (s.startsWith("data:", ignoreCase = true)) {
            val split = s.indexOf(',')
            if (split < 0 || !s.substring(0, split).endsWith(";base64", ignoreCase = true)) return@withContext false
            val bytes = try { Base64.decode(s.substring(split + 1), Base64.DEFAULT) } catch (_: IllegalArgumentException) { return@withContext false }
            return@withContext copyInputToFile(bytes.inputStream(), target, bytes.size.toLong()) {}
        }
        if (s.startsWith("content://", ignoreCase = true)) {
            val input = context.contentResolver.openInputStream(android.net.Uri.parse(s)) ?: return@withContext false
            return@withContext copyInputToFile(input, target, -1) {}
        }
        if (s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true)) {
            return@withContext streamToFile(AuthPreferences.rebaseBridgeUrl(s), target) {}
        }
        val path = localPathOf(s)
        suspend fun tryDirectOrBridge(): Boolean {
            if (scope != cacheScope()) return false
            val local = directMediaFile(path)
            if (local != null && local.length() > 0L) {
                return try {
                    copyInputToFile(local.inputStream(), target, local.length()) {}
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: IOException) {
                    Log.w(TAG, "Direct media copy failed: " + e.javaClass.simpleName)
                    false
                }
            }
            if (path.startsWith("/") && streamToFile(bridgeRawUrl(path), target) {}) {
                return true
            }
            return false
        }

        if (tryDirectOrBridge()) return@withContext true
        // Transient flush-race retry for newly generated model images still settling on disk.
        for (backoffMs in FLUSH_RETRY_BACKOFFS_MS) {
            if (scope != cacheScope()) return@withContext false
            delay(backoffMs)
            if (tryDirectOrBridge()) return@withContext true
        }
        if (scope != cacheScope() || RustPublicServices.isManagedFilePath(path)) return@withContext false
        // Binary AGY Hub fallback without Base64 encode/decode roundtrip.
        val hubBytes = try {
            AgyProjectService.instance.readFileBytes("file://$path", hubUrl).getOrNull()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Hub media unavailable: " + e.javaClass.simpleName)
            null
        }
        if (scope == cacheScope() && hubBytes != null && hubBytes.isNotEmpty()) {
            return@withContext copyInputToFile(hubBytes.inputStream(), target, hubBytes.size.toLong()) {}
        }
        false
    }

    /** Copy to a unique sibling and publish only a complete file. */
    private suspend fun copyInputToFile(input: InputStream, target: File, total: Long,
        onProgress: (Float?) -> Unit): Boolean {
        val ctx = kotlin.coroutines.coroutineContext
        var part: File? = null
        try {
            input.use { stream ->
                val tmp = File.createTempFile(".agclio-media-", ".part", target.absoluteFile.parentFile)
                part = tmp
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastPct = -1
                    while (true) {
                        ctx.ensureActive()
                        val n = stream.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total >= 0 && done > total) throw IOException("File size changed")
                        if (total > 0) {
                            val pct = (done.toDouble() * 100 / total).toInt()
                            if (pct != lastPct) { lastPct = pct; onProgress(pct / 100f) }
                        }
                    }
                    if (total >= 0 && done != total) throw IOException("Incomplete file")
                    out.fd.sync()
                }
                ctx.ensureActive()
                android.system.Os.rename(tmp.absolutePath, target.absolutePath)
            }
            return true
        } finally { part?.delete() }
    }

    /** Copies HTTP content without whole-file buffering. Use credentials only
     * on the configured bridge; arbitrary external URLs use a separate client. */
    private suspend fun streamToFile(url: String, target: File, onProgress: (Float?) -> Unit): Boolean {
        try {
            val client = if (AuthPreferences.isBridgeUrl(url)) ai.antigem.data.files.FileExplorerApi.transferClient
                else externalDownloadClient
            client.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful || resp.code == 206) return false
                val body = resp.body ?: return false
                return copyInputToFile(body.byteStream(), target, body.contentLength(), onProgress)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Media download failed: " + e.javaClass.simpleName)
            return false
        }
    }

    /**
     * Where the bridge serves [source] from, or null when the app can use it directly: a normal link, a `content://`
     * uri, or (local mode) a file on this phone. A link to the bridge needs its security header, and in Server mode a
     * plain path such as `/home/me/clip.mp4` is a file on the SERVER, so it is read through the bridge as well.
     */
    fun bridgeUrlFor(source: String): String? {
        val s = source.trim()
        if (s.isEmpty()) return null
        if (s.startsWith("http://") || s.startsWith("https://")) {
            val fixed = ai.antigem.data.preferences.AuthPreferences.rebaseBridgeUrl(s)
            return fixed.takeIf { AuthPreferences.isRemoteEndpoint() && AuthPreferences.isBridgeUrl(it) }
        }
        if (s.startsWith("content://")) return null
        if (!ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) return null
        val path = s.removePrefix("file://")
        // a file that exists on this phone (for example a video you attached) is always used directly
        if (runCatching { File(path).canRead() }.getOrDefault(false)) return null
        val base = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl.trimEnd('/')
        return "$base/api/file/read?path=" + java.net.URLEncoder.encode(path, "UTF-8")
    }

    private fun mediaCacheFile(context: Context, url: String, scope: String = cacheScope()): File {
        val dir = File(context.cacheDir, "bridge-media").apply { mkdirs() }
        val hash = java.security.MessageDigest.getInstance("SHA-1").digest(cacheKey(url, scope).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(24)
        val ext = java.net.URLDecoder.decode(url, "UTF-8").substringBefore('#').substringAfterLast('.', "")
            .takeIf { it.length in 2..5 && it.all { c -> c.isLetterOrDigit() } } ?: "bin"
        return File(dir, "$hash.$ext")
    }

    /**
     * Copies a bridge file (video) into the app cache, chunk by chunk, trying [url] then each of [alternatives] (an older
     * bridge may lack the streaming endpoint). Reused next time; the cache is trimmed afterwards. Null on failure.
     * Concurrent requests for the same resource share a lock; unrelated resources may download in parallel.
     */
    suspend fun downloadBridgeMedia(
        context: Context,
        url: String,
        alternatives: List<String> = emptyList(),
        onProgress: (Float?) -> Unit = {}
    ): File? = withContext(Dispatchers.IO) {
        val scope = cacheScope()
        lockFor(mediaDownloadLocks, cacheKey(url, scope)).withLock {
            if (scope != cacheScope()) return@withLock null
            val target = mediaCacheFile(context, url, scope)
            if (target.isFile && target.length() > 0) {
                ai.antigem.data.files.CacheJanitor.touch(target)
                return@withLock target
            }
            val ok = (listOf(url) + alternatives).distinct().any {
                scope == cacheScope() && streamToFile(it, target, onProgress)
            }
            if (scope != cacheScope()) {
                if (ok) target.delete()
                return@withLock null
            }
            if (ok) ai.antigem.data.files.CacheJanitor.trim(target.parentFile!!)
            target.takeIf { ok && it.exists() }
        }
    }

    fun clearRamCache() {
        imageRamCache.evictAll()
        documentRamCache.evictAll()
    }

    /**
     * Checks if the URI is already local or already cached in RAM memory.
     */
    fun isLocalOrCached(context: Context, uriOrPath: String): Boolean {
        if (uriOrPath.isBlank()) return false
        if (isBridgeFileUrl(uriOrPath)) return imageRamCache.get(cacheKey(uriOrPath)) != null
        if (uriOrPath.startsWith("data:image/") || uriOrPath.startsWith("http://") || uriOrPath.startsWith("https://") || uriOrPath.startsWith("content://")) {
            return true
        }
        val key = normalizeKey(uriOrPath)
        if (imageRamCache.get(cacheKey(key)) != null) {
            return true
        }
        return directMediaFile(key) != null
    }

    /**
     * Synchronously returns the in-RAM cached data URI or local URI if present,
     * otherwise returns the original URI.
     */
    fun getResolvedUriSync(context: Context, uriOrPath: String): String {
        if (uriOrPath.isBlank()) return ""
        if (isBridgeFileUrl(uriOrPath)) return imageRamCache.get(cacheKey(uriOrPath))?.toDataUri() ?: ""
        if (uriOrPath.startsWith("data:image/") || uriOrPath.startsWith("http://") || uriOrPath.startsWith("https://") || uriOrPath.startsWith("content://")) {
            return uriOrPath
        }
        val key = normalizeKey(uriOrPath)
        imageRamCache.get(cacheKey(key))?.toDataUri()?.let { return it }

        directMediaFile(key)?.let { return android.net.Uri.fromFile(it).toString() }

        return uriOrPath
    }

    /**
     * Asynchronously downloads file data into in-RAM cache from daemon LanguageServerService/ReadFile.
     * Stores only raw binary bytes in RAM and returns an on-demand data:image/... URI for legacy callers.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun resolveMediaUri(
        context: Context,
        rawUri: String,
        agyHubClient: AgyHubClient = AgyHubClient(),
        hubUrl: String = ai.antigem.data.preferences.AuthPreferences.currentHubUrl
    ): String = withContext(Dispatchers.IO) {
        if (rawUri.isBlank()) return@withContext ""
        val scope = cacheScope()
        val entryKey = cacheKey(rawUri, scope)
        if (isBridgeFileUrl(rawUri)) {
            imageRamCache.get(entryKey)?.toDataUri()?.let { return@withContext it }
            return@withContext lockFor(imageDownloadLocks, entryKey).withLock {
                if (scope != cacheScope()) return@withLock ""
                imageRamCache.get(entryKey)?.toDataUri()?.let { return@withLock it }
                val bytes = fetchBridgeFile(rawUri) ?: return@withLock ""
                if (scope != cacheScope()) return@withLock ""
                val mime = java.net.URLConnection.guessContentTypeFromName(rawUri.substringAfterLast("%2F")) ?: "image/jpeg"
                val entry = CachedImage(bytes, mime)
                imageRamCache.put(entryKey, entry)
                entry.toDataUri()
            }
        }
        if (rawUri.startsWith("data:image/") || rawUri.startsWith("http://") || rawUri.startsWith("https://") || rawUri.startsWith("content://")) {
            return@withContext rawUri
        }

        val key = normalizeKey(rawUri)
        imageRamCache.get(entryKey)?.toDataUri()?.let { return@withContext it }

        directMediaFile(key)?.let { return@withContext android.net.Uri.fromFile(it).toString() }

        lockFor(imageDownloadLocks, entryKey).withLock {
            if (scope != cacheScope()) return@withContext ""
            imageRamCache.get(entryKey)?.toDataUri()?.let { return@withContext it }

            // The common filesystem handles normal local and remote paths for every Agent.
            viaBridge(key, scope, entryKey)?.let { return@withContext it }
            if (scope != cacheScope()) return@withContext ""
            // A known managed file must not fall back to another Agent or environment.
            if (RustPublicServices.isManagedFilePath(key)) return@withContext ""

            try {
                val formattedUri = "file://$key"
                Log.d("ANTI_MEDIA", "HubMediaResolver: Fetching $formattedUri from AGY Hub ($hubUrl)")
                val res = AgyProjectService.instance.readFileBytes(formattedUri, hubUrl)
                res.onSuccess { bytes ->
                    if (scope != cacheScope()) return@withContext ""
                    if (bytes.isNotEmpty()) {
                        val ext = key.substringAfterLast('.', "jpg").lowercase()
                        val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "image/jpeg"
                        val entry = CachedImage(bytes, mime, hubDocument = true)
                        documentRamCache.remove(entryKey)
                        imageRamCache.put(entryKey, entry)
                        Log.d("ANTI_MEDIA", "HubMediaResolver: Cached binary in RAM for $rawUri (${bytes.size} bytes)")
                        return@withContext entry.toDataUri()
                    }
                }.onFailure { err ->
                    Log.w("ANTI_MEDIA", "HubMediaResolver: Failed to read file from hub: $rawUri: ${err.message}")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("ANTI_MEDIA", "HubMediaResolver: Error resolving media $rawUri: ${e.message}")
            }
        }

        return@withContext rawUri
    }

    /** Reads a file from the bridge's machine (`/api/fs/raw`) into the RAM cache; null when it cannot. */
    private suspend fun viaBridge(path: String, scope: String, entryKey: String): String? {
        if (!path.startsWith("/")) return null
        val bytes = try {
            ai.antigem.data.files.FileExplorerApi.transferClient.newCall(
                Request.Builder().url(bridgeRawUrl(path)).get().build()
            ).execute().use { response ->
                if (response.isSuccessful) response.body?.bytes() else null
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IOException) {
            null
        }?.takeIf { it.isNotEmpty() } ?: return null
        if (scope != cacheScope()) return null
        val ext = path.substringAfterLast('.', "").lowercase()
        val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: if (ext == "svg") "image/svg+xml" else "image/png"
        val entry = CachedImage(bytes, mime)
        imageRamCache.put(entryKey, entry)
        Log.d("ANTI_MEDIA", "HubMediaResolver: read $path through the bridge (${bytes.size} bytes)")
        return entry.toDataUri()
    }
}
