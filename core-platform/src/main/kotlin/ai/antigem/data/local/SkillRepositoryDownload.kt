package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Android owns ephemeral downloads, not another installed extension repository. */
internal object SkillRepositoryDownload {
    private const val LIMIT = 256L * 1024 * 1024
    private val client: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectionPool(GitHubNetworkHelper.sharedConnectionPool)
            .dns(GitHubNetworkHelper.ipv4PreferredDns)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.MINUTES)
            .build()
    }

    data class Source(val repo: String, val ref: String, val subpath: String) {
        init {
            require(repo.split('/').size == 2 && repo.split('/').all {
                it.matches(Regex("[A-Za-z0-9_.-]{1,100}")) && it != "." && it != ".."
            }) { "Invalid GitHub repository" }
            require(safePath(ref) && safePath(subpath)) { "Invalid repository path or ref" }
        }
    }

    private fun safePath(value: String): Boolean = value.isEmpty() ||
        (value.length <= 4096 && value.split('/').all {
            it.isNotEmpty() && it != "." && it != ".." && it.none { ch ->
                ch == '\\' || ch == ':' || ch.isISOControl()
            }
        })

    fun parse(input: String): Source {
        val raw = input.trim().substringBefore('?').substringBefore('#').trimEnd('/')
            .replace(Regex("^(?:https?://)?(?:www\\.)?github\\.com/", RegexOption.IGNORE_CASE), "")
        val link = Regex("^([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)/(tree|blob)/([^/]+)(?:/(.*))?$").matchEntire(raw)
        if (link != null) {
            val path = link.groupValues[4].trim('/')
            return Source(link.groupValues[1], link.groupValues[3],
                if (link.groupValues[2] == "blob") path.substringBeforeLast('/', "") else path)
        }
        val repo = raw.substringBefore('@').removeSuffix(".git")
        val ref = raw.substringAfter('@', "")
        require(!raw.contains('@') || ref.isNotBlank())
        return Source(repo, ref, "")
    }

    class Stage(val token: String, private val file: File) : AutoCloseable {
        override fun close() { Files.deleteIfExists(file.toPath()) }
    }

    suspend fun fetch(context: Context, source: Source): Stage {
        val root = File(context.filesDir.canonicalFile, ".extension-staging")
        if (!root.mkdir()) check(Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
        check(root.canonicalFile == root.absoluteFile) { "Unsafe extension staging directory" }
        val token = UUID.randomUUID().toString().replace("-", "")
        val file = File(root, token + ".zip")
        val url = HttpUrl.Builder().scheme("https").host("codeload.github.com")
            .addPathSegments(source.repo).addPathSegment("zip")
            .addPathSegments(source.ref.ifEmpty { "HEAD" }).build()
        val call = client.newCall(Request.Builder().url(url).header("User-Agent", "Agclio").build())
        try {
            suspendCancellableCoroutine<Unit> { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use {
                                check(it.isSuccessful) { "GitHub archive download failed: HTTP " + it.code }
                                val body = checkNotNull(it.body)
                                check(body.contentLength() <= LIMIT) { "Repository archive too large" }
                                Files.newOutputStream(file.toPath(), CREATE_NEW, WRITE, NOFOLLOW_LINKS).buffered(64 * 1024).use { output ->
                                    body.byteStream().use { input ->
                                        val buffer = ByteArray(64 * 1024)
                                        var total = 0L
                                        while (true) {
                                            check(continuation.isActive) { "Extension download cancelled" }
                                            val count = input.read(buffer)
                                            if (count < 0) break
                                            total += count
                                            check(total <= LIMIT) { "Repository archive too large" }
                                            output.write(buffer, 0, count)
                                        }
                                    }
                                }
                            }
                            if (continuation.isActive) continuation.resume(Unit)
                            else Files.deleteIfExists(file.toPath())
                        } catch (failure: Exception) {
                            runCatching { Files.deleteIfExists(file.toPath()) }
                            if (continuation.isActive) continuation.resumeWithException(failure)
                        }
                    }
                })
            }
            return Stage(token, file)
        } catch (failure: Throwable) {
            call.cancel()
            runCatching { Files.deleteIfExists(file.toPath()) }
            throw failure
        }
    }
}
