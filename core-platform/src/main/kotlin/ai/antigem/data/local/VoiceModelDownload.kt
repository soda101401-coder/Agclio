package ai.antigem.data.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** App-owned model transfer with real HTTP completion, cancellation and same-directory publication. */
internal object VoiceModelDownload {
    suspend fun download(
        client: OkHttpClient,
        sources: List<String>,
        target: File,
        expectedSha256: String?,
        minBytes: Long,
        estimatedBytes: Long,
        onProgress: (Long, Long?) -> Unit,
        onRetry: () -> Unit,
    ) = withContext(Dispatchers.IO) {
        require(sources.isNotEmpty())
        val failures = mutableListOf<String>()
        for ((index, url) in sources.distinct().withIndex()) {
            currentCoroutineContext().ensureActive()
            if (index > 0) onRetry()
            try {
                transfer(client, url, target, expectedSha256, minBytes, estimatedBytes, onProgress)
                return@withContext
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failures += "Source ${index + 1}: ${failure.message ?: failure.javaClass.simpleName}"
            }
        }
        throw IOException(failures.joinToString("; "))
    }

    private suspend fun transfer(
        client: OkHttpClient, url: String, target: File,
        expectedSha256: String?, minBytes: Long, estimatedBytes: Long,
        onProgress: (Long, Long?) -> Unit,
    ) = coroutineScope {
        val parent = checkNotNull(target.parentFile)
        if (!parent.isDirectory) check(parent.mkdirs()) { "Unable to create the model directory." }
        val part = File(parent, "${target.name}.part")
        val digest = expectedSha256?.let { MessageDigest.getInstance("SHA-256") }
        val call = client.newCall(Request.Builder().url(url).get().build())
        // A blocked network read must be cancelled by an independent child, not
        // merely by polling isActive after the next network packet arrives.
        val guard = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        var downloaded = 0L
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val body = response.body ?: throw IOException("Empty model response.")
                val contentBytes = body.contentLength().takeIf { it >= 0 }
                val progressTotal = contentBytes ?: estimatedBytes.takeIf { it > 0 }
                onProgress(0L, progressTotal)
                FileOutputStream(part).use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var lastPct = -1
                        var lastReported = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (n == 0) continue
                            out.write(buffer, 0, n)
                            digest?.update(buffer, 0, n)
                            downloaded += n
                            val pct = progressTotal?.takeIf { it > 0 }
                                ?.let { ((downloaded * 100L) / it).toInt().coerceIn(0, 99) }
                            if ((pct != null && pct != lastPct) ||
                                (pct == null && downloaded - lastReported >= 256 * 1024L)) {
                                if (pct != null) lastPct = pct
                                lastReported = downloaded
                                onProgress(downloaded, progressTotal)
                            }
                        }
                    }
                    out.fd.sync()
                }
                currentCoroutineContext().ensureActive()
                if (downloaded < minBytes || (contentBytes != null && downloaded != contentBytes)) {
                    throw IOException("Incomplete model download ($downloaded bytes).")
                }
            }
            if (digest != null) {
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(expectedSha256, ignoreCase = true)) throw IOException("Model checksum mismatch.")
            }
            currentCoroutineContext().ensureActive()
            // Never delete a completed previous model before a replacement verifies.
            try {
                Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            onProgress(downloaded, downloaded)
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            throw failure
        } finally {
            guard.cancel()
            call.cancel()
            part.delete()
        }
    }
}
