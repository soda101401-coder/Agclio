package ai.antigem.data.local

import android.content.Context
import android.system.Os
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject
import java.util.zip.GZIPInputStream
import org.tukaani.xz.XZInputStream

/** Track the entire response-body lifetime, not just receipt of headers.
 * Cancellation closes the actual socket; the lease is retained until the
 * blocked reader unwinds and transaction recovery finishes. */
private class RegistryTransportFailure(host: String, cause: IOException) :
    IOException("Registry transfer failed ($host): ${cause.javaClass.simpleName}", cause)

// Only retry transport failures, never digest, architecture, storage or TLS identity errors.
private fun LinuxEnvironmentManager.transportFailure(host: String, cause: IOException): IOException =
    if (cause is javax.net.ssl.SSLHandshakeException || cause is javax.net.ssl.SSLPeerUnverifiedException)
        IOException("Registry TLS verification failed ($host)", cause)
    else RegistryTransportFailure(host, cause)

private suspend fun <T> LinuxEnvironmentManager.withRegistryResponse(request: Request, metadata: Boolean = false,
    metadataTimeout: Long = 10, transfer: LinuxMirrorTransfer? = null, block: suspend (okhttp3.Response) -> T): T {
    val job = checkNotNull(currentCoroutineContext()[Job])
    val call = (transfer?.client ?: http).newCall(request)
    if (metadata) call.timeout().timeout(metadataTimeout, TimeUnit.SECONDS)
    synchronized(lock) {
        job.ensureActive()
        check(job !in activeCalls)
        activeCalls[job] = call
    }
    try {
        val response = try { call.execute() } catch (failure: IOException) {
            job.ensureActive()
            throw transportFailure(request.url.host, failure)
        }
        return response.use { block(it) }
    } catch (failure: IOException) {
        job.ensureActive()
        transfer?.recordFailure(failure)
        throw failure
    } finally {
        synchronized(lock) { if (activeCalls[job] === call) activeCalls.remove(job) }
    }
}

private data class RegistrySource(val label: String, val registryBase: String, val tokenUrl: String?)

private fun LinuxEnvironmentManager.registrySources(repo: String): List<RegistrySource> = listOf(
    RegistrySource("DaoCloud Mirror", "https://docker.m.daocloud.io",
        "https://m.daocloud.io/auth/token?service=docker.m.daocloud.io&scope=repository:$repo:pull"),
    RegistrySource("Docker Hub", "https://registry-1.docker.io",
        "https://auth.docker.io/token?service=registry.docker.io&scope=repository:$repo:pull"),
    RegistrySource("GCR Mirror", "https://mirror.gcr.io", null),
    RegistrySource("1ms Mirror", "https://docker.1ms.run",
        "https://docker.1ms.run/openapi/v1/auth/token?service=docker.1ms.run&scope=repository:$repo:pull"),
)

private suspend fun LinuxEnvironmentManager.fetchToken(source: RegistrySource, transfer: LinuxMirrorTransfer): String? {
    val url = source.tokenUrl ?: return null
    return JSONObject(String(readSmall(url, transfer = transfer), Charsets.UTF_8)).getString("token")
}

internal suspend fun LinuxEnvironmentManager.provision(context: Context, distro: LinuxTerminalRuntime, stage: Path): String {
    require(Files.isDirectory(stage, NOFOLLOW_LINKS))
    val domestic = LinuxImageSources.preferDomestic()
    val repo = "library/" + distro.image.substringBefore(':')
    val (localRegistries, globalRegistries) = registrySources(repo).partition {
        it.label in setOf("DaoCloud Mirror", "1ms Mirror")
    }
    val domesticMinimal = LinuxImageSources.domestic(distro)
    val domesticFallback = LinuxImageSources.domesticLxcFallback(distro)
    val routes: List<suspend (LinuxMirrorTransfer) -> Pair<String, String?>> = buildList {
        val domesticRoutes: List<suspend (LinuxMirrorTransfer) -> Pair<String, String?>> = buildList {
            val (major, other) = domesticMinimal.partition { it.label in setOf("Aliyun", "Huawei Cloud") }
            if (major.isNotEmpty()) add { provisionArchives(context, distro, stage, major, it) }
            add { provisionRegistry(context, distro, stage, localRegistries, it) to null }
            if (other.isNotEmpty()) add { provisionArchives(context, distro, stage, other, it) }
            add { provisionArchives(context, distro, stage, domesticFallback, it) }
        }
        val internationalRoutes: List<suspend (LinuxMirrorTransfer) -> Pair<String, String?>> = listOf(
            { provisionRegistry(context, distro, stage, globalRegistries, it) to null },
            { provisionArchives(context, distro, stage, LinuxImageSources.international(distro), it) },
        )
        addAll(if (domestic) domesticRoutes + internationalRoutes else internationalRoutes + domesticRoutes)
    }
    var last: Exception? = null
    suspend fun attempt(
        route: suspend (LinuxMirrorTransfer) -> Pair<String, String?>,
        transfer: LinuxMirrorTransfer,
    ): Pair<String, String?>? {
        currentCoroutineContext().ensureActive()
        return try {
            route(transfer)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            last = failure
            android.util.Log.w("LinuxEnvironmentManager", "Image route failed", failure)
            val root = stage.resolve("rootfs")
            if (Files.exists(root, NOFOLLOW_LINKS)) deleteStage(root)
            null
        }
    }
    val fast = LinuxMirrorTransfer(http, fast = true)
    val timedOut = mutableListOf<suspend (LinuxMirrorTransfer) -> Pair<String, String?>>()
    var result: Pair<String, String?>? = null
    for (route in routes) {
        result = attempt(route, fast)
        if (result != null) break
        if (fast.takeTimeout()) timedOut += route
    }
    // One slow connection must not prevent trying other mirrors. If every fast
    // route failed, retry only groups which timed out, in the original order.
    if (result == null && timedOut.isNotEmpty()) {
        val recovery = LinuxMirrorTransfer(http, fast = false)
        for (route in timedOut) {
            result = attempt(route, recovery)
            if (result != null) break
        }
    }
    val (image, source) = result ?: throw (last ?: IOException("All image sources failed"))
    finishProvision(context, distro, stage, image, source)
    return image
}

private suspend fun LinuxEnvironmentManager.provisionRegistry(
    context: Context, distro: LinuxTerminalRuntime, stage: Path, sources: List<RegistrySource>, transfer: LinuxMirrorTransfer
): String {
        val repo = "library/" + distro.image.substringBefore(':')
        val digest = distro.image.substringAfter('@')
        require(repo.matches(Regex("library/[a-z]+")) && validDigest(digest))
        fun stage(detail: String, percent: Int = 0) =
            update(distro, LinuxInstallStatus(LinuxInstallPhase.DOWNLOADING, percent, detail = detail))
        var activeSource: RegistrySource? = null
        var token: String? = null
        var manifest: JSONObject? = null
        var config: JSONObject? = null
        var lastMetadataError: IOException? = null
        for (source in sources) {
            currentCoroutineContext().ensureActive()
            try {
                val tok = if (source.tokenUrl != null) {
                    stage("${source.label} · authentication")
                    fetchToken(source, transfer)
                } else null
                val registry = "${source.registryBase}/v2/$repo"
                stage("${source.label} · image manifest")
                val m = verifiedJson("$registry/manifests/$digest", tok, digest, manifest = true, transfer = transfer)
                val cfgDigest = m.getJSONObject("config").getString("digest")
                stage("${source.label} · image configuration")
                val c = verifiedJson("$registry/blobs/$cfgDigest", tok, cfgDigest, transfer = transfer)
                activeSource = source
                token = tok
                manifest = m
                config = c
                break
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                lastMetadataError = failure
                android.util.Log.w("LinuxEnvironmentManager", "Registry ${source.label} failed: ${failure.message}")
            }
        }
        val chosen = activeSource ?: throw (lastMetadataError ?: IOException("All image registries failed"))
        val resolvedManifest = checkNotNull(manifest)
        val resolvedConfig = checkNotNull(config)
        val layer = singleGzipLayer(resolvedManifest)
        require(resolvedConfig.getString("architecture") == "arm64" && resolvedConfig.getString("os") == "linux") {
            "Image is not Linux ARM64"
        }
        val cache = imageCache(context, distro)
        val archive = File(cache, layer.first.substringAfter(':') + ".blob")
        val retained = listOf(archive, File(cache, archive.name + ".partial"))
            .filter { Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
            .maxOfOrNull { it.length().coerceIn(0L, layer.second) } ?: 0L
        val remaining = layer.second - retained
        val headroom = 64L * 1024 * 1024
        val sameDevice = Os.stat(stage.toString()).st_dev == Os.stat(cache.path).st_dev
        require(stage.toFile().usableSpace >= MAX_EXPANDED + headroom + (if (sameDevice) remaining else 0L) &&
            cache.usableSpace >= remaining + headroom) {
            "Insufficient storage for verified layer and bounded extraction"
        }
        val downloadOrder = listOf(chosen) + sources.filter { it != chosen }
        var lastLayerError: IOException? = null
        var downloaded = false
        for (source in downloadOrder) {
            currentCoroutineContext().ensureActive()
            val partial = File(cache, archive.name + ".partial")
            val initialPct = (partial.length().coerceIn(0L, layer.second) * 100 / layer.second).toInt()
            stage("${source.label} · connecting to layer storage", initialPct)
            val sourceToken = try {
                if (source == chosen) token else fetchToken(source, transfer)
            } catch (failure: IOException) {
                lastLayerError = failure
                continue
            }
            val layerUrl = "${source.registryBase}/v2/$repo/blobs/${layer.first}"
            var resumed = false
            val bytesBeforeSource = partial.length()
            try {
                while (true) {
                    try {
                        downloadVerified(layerUrl, sourceToken, layer.first, layer.second, archive, transfer) { percent ->
                            stage(if (resumed) "${source.label} · resuming layer" else "${source.label} · image layer", percent)
                        }
                        downloaded = true
                        break
                    } catch (failure: RegistryTransportFailure) {
                        currentCoroutineContext().ensureActive()
                        // Only retry the same registry when it actually made progress;
                        // otherwise fail over immediately to the next mirror instead of stalling at 0%.
                        if (transfer.fast || resumed || partial.length() <= bytesBeforeSource) throw failure
                        resumed = true
                        val pct = (partial.length().coerceIn(0L, layer.second) * 100 / layer.second).toInt()
                        stage("${source.label} · reconnecting", pct)
                    }
                }
                if (downloaded) break
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                lastLayerError = failure
                android.util.Log.w("LinuxEnvironmentManager", "Layer download from ${source.label} failed: ${failure.message}")
            }
        }
        if (!downloaded) throw (lastLayerError ?: IOException("Image layer download failed"))
        update(distro, LinuxInstallStatus(LinuxInstallPhase.EXTRACTING))
        val root = Files.createDirectory(stage.resolve("rootfs"))
        extract(archive, root)
        // Keep the verified layer for reset/retry; remove only recognized old cache entries.
        cache.listFiles()?.filter { it.name != archive.name &&
            it.name.matches(Regex("[a-f0-9]{64}\\.blob(\\.partial)?")) &&
            Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }?.forEach { Files.deleteIfExists(it.toPath()) }
        require(rootfsProblem(root.toFile(), distro) == null) { rootfsProblem(root.toFile(), distro) ?: "Invalid guest" }
        return distro.image
}

private suspend fun LinuxEnvironmentManager.finishProvision(context: Context, distro: LinuxTerminalRuntime, stage: Path,
    image: String, source: String?) {
        update(distro, LinuxInstallStatus(LinuxInstallPhase.VERIFYING))
        val guest = stage.resolve("rootfs").toFile()
        LinuxSystemBindings.prepareGuestDevices(guest)
        prepareCertificates(guest)
        LinuxGuestDnsFiles.writePolicy(guest, null)
        val network = LinuxGuestDns.initialNetwork(context)
        val servers = network.directServers(null)
        if (servers.isNotEmpty()) {
            // A freshly extracted official image has no user DNS choice.
            // Adopt its resolver once, saving the original entry for restore.
            when (LinuxGuestDnsFiles.resolver(guest)) {
                LinuxGuestDnsFiles.Resolver.MISSING -> LinuxGuestDnsFiles.update(guest, servers, network.searchDomains)
                LinuxGuestDnsFiles.Resolver.FILE, LinuxGuestDnsFiles.Resolver.LINK,
                LinuxGuestDnsFiles.Resolver.BROKEN_LINK, LinuxGuestDnsFiles.Resolver.SYSTEMD_STUB ->
                    LinuxGuestDnsFiles.takeover(guest, servers, network.searchDomains)
                LinuxGuestDnsFiles.Resolver.UNSAFE -> Unit
                else -> Unit
            }
        }
        LinuxInstalledImageReceipt.create(stage, distro, image, archiveSource = source)
        LinuxInstalledImageReceipt.writeMarker(stage, image)
        currentCoroutineContext().ensureActive()
}


private suspend fun LinuxEnvironmentManager.resolveArchive(source: LinuxImageSources.Source, transfer: LinuxMirrorTransfer): LinuxImageSources.Candidate {
    val directory = source.base + source.directory
    val paths = if (source.rolling) LinuxImageSources.snapshots(
        readSmall(directory, timeout = 5, transfer = transfer).toString(Charsets.UTF_8)).map { directory + it + "/" }
    else listOf(directory)
    var last: Exception? = null
    for (path in paths) {
        try {
            val sha = LinuxImageSources.checksum(readSmall(path + source.checksum, timeout = 5, transfer = transfer).toString(Charsets.UTF_8), source.filename)
                ?: throw IOException("Missing or ambiguous SHA-256")
            val url = path + source.filename
            val started = System.nanoTime()
            val req = request(url).newBuilder().header("Range", "bytes=0-262143").build()
            return withRegistryResponse(req, metadata = true, metadataTimeout = 6, transfer = transfer) { response ->
                val body = response.body ?: throw IOException("Missing archive")
                val size = when (response.code) {
                    206 -> {
                        val range = Regex("""bytes 0-(\d+)/(\d+)""").matchEntire(response.header("Content-Range").orEmpty())
                            ?: throw IOException("Invalid archive range")
                        val total = range.groupValues[2].toLong()
                        require(range.groupValues[1].toLong() == minOf(total - 1, 262143L))
                        total
                    }
                    200 -> body.contentLength()
                    else -> throw IOException("Archive HTTP " + response.code)
                }
                require(size in 1..MAX_COMPRESSED)
                val sample = body.byteStream().readNBytes(minOf(size, 262144L).toInt())
                require(sample.size == minOf(size, 262144L).toInt()) { "Incomplete archive probe" }
                LinuxImageSources.Candidate(source, url, sha, size,
                    (System.nanoTime() - started).coerceAtLeast(1), sample.size)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            last = failure
        }
    }
    throw last ?: IOException("No matching ARM64 archive: " + source.label)
}

private suspend fun LinuxEnvironmentManager.provisionArchives(context: Context, distro: LinuxTerminalRuntime, stage: Path,
    sources: List<LinuxImageSources.Source>, transfer: LinuxMirrorTransfer): Pair<String, String?> {
    if (sources.isEmpty()) throw IOException("No configured image archive sources")
    update(distro, LinuxInstallStatus(LinuxInstallPhase.DOWNLOADING, detail = "Testing image sources"))
    val candidates = coroutineScope {
        val channel = Channel<LinuxImageSources.Candidate?>(sources.size)
        val probeJobs = sources.map { source ->
            launch(Dispatchers.IO) {
                val result = try { resolveArchive(source, transfer) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    android.util.Log.w("LinuxEnvironmentManager", "Archive unavailable: " + source.label, failure)
                    null
                }
                channel.trySend(result)
            }
        }
        val collected = mutableListOf<LinuxImageSources.Candidate>()
        var completed = 0
        try {
            // Phase 1: wait for the first usable mirror (or until all probes finish)
            while (completed < sources.size && collected.isEmpty()) {
                val item = channel.receive()
                completed++
                if (item != null) collected += item
            }
            // Phase 2: once one fast mirror responds, wait at most 1s for other fast mirrors instead of blocking on slow timeouts
            if (collected.isNotEmpty() && completed < sources.size) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
                while (completed < sources.size) {
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                    if (remainingMs <= 0L) break
                    val got = withTimeoutOrNull(remainingMs) {
                        val item = channel.receive()
                        completed++
                        if (item != null) collected += item
                        true
                    }
                    if (got == null) break
                }
            }
            if (completed < sources.size) transfer.markStalled()
        } finally {
            synchronized(lock) {
                probeJobs.forEach { job ->
                    job.cancel()
                    activeCalls[job]?.cancel()
                }
            }
            channel.close()
        }
        collected.sortedByDescending { it.sampleBytes.toDouble() / it.sampleNanos }
    }
    var last: Exception? = null
    val cache = imageCache(context, distro)
    for (candidate in candidates) {
        currentCoroutineContext().ensureActive()
        val source = candidate.source
        val archive = File(cache, candidate.digest.substringAfter(':') + ".blob")
        val root = stage.resolve("rootfs")
        try {
            val extra = if (source.format == LinuxImageSources.Format.OCI) MAX_EXPANDED else 0L
            check(stage.toFile().usableSpace >= MAX_EXPANDED + extra + candidate.size + 64L * 1024 * 1024 &&
                cache.usableSpace >= candidate.size + 64L * 1024 * 1024) { "Insufficient archive storage" }
            val partial = File(cache, archive.name + ".partial")
            val before = partial.length()
            fun progress(percent: Int) = update(distro, LinuxInstallStatus(LinuxInstallPhase.DOWNLOADING,
                percent, detail = source.label + " · image archive"))
            try {
                downloadVerified(candidate.url, null, candidate.digest, candidate.size, archive, transfer, ::progress)
            } catch (failure: RegistryTransportFailure) {
                currentCoroutineContext().ensureActive()
                if (transfer.fast || partial.length() <= before) throw failure
                downloadVerified(candidate.url, null, candidate.digest, candidate.size, archive, transfer, ::progress)
            }
            update(distro, LinuxInstallStatus(LinuxInstallPhase.EXTRACTING, detail = source.label))
            Files.createDirectory(root)
            if (source.format == LinuxImageSources.Format.OCI) extractOciArchive(archive, root)
            else extract(archive, root, allowGuestDevices = true)
            val release = LinuxRootfsIdentity.resolve(root.toFile(), "/etc/os-release")
            require(release != null && release.isFile && release.length() in 1..16384 &&
                LinuxImageSources.releaseMatches(distro, release.readText())) { "Archive distribution/release mismatch" }
            val problem = rootfsProblem(root.toFile(), distro)
            require(problem == null) { problem ?: "Invalid guest" }
            cache.listFiles()?.filter { it.name != archive.name &&
                it.name.matches(Regex("[a-f0-9]{64}\\.blob(\\.partial)?")) &&
                Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }?.forEach { Files.deleteIfExists(it.toPath()) }
            return LinuxImageSources.archiveImage(distro, candidate.digest) to source.label
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            last = failure
            android.util.Log.w("LinuxEnvironmentManager", "Archive failed: " + source.label, failure)
            if (Files.exists(root, NOFOLLOW_LINKS)) deleteStage(root)
        }
    }
    throw last ?: IOException("No HTTPS image archive passed the network probe")
}

private fun LinuxEnvironmentManager.openImageArchive(file: File): java.io.InputStream {
    val input = file.inputStream().buffered()
    try {
        input.mark(6)
        val magic = input.readNBytes(6)
        input.reset()
        return when {
            magic.size >= 2 && magic[0] == 0x1f.toByte() && magic[1] == 0x8b.toByte() -> GZIPInputStream(input)
            magic.contentEquals(byteArrayOf(0xfd.toByte(), 0x37, 0x7a, 0x58, 0x5a, 0x00)) -> XZInputStream(input, 128 * 1024)
            else -> input
        }
    } catch (failure: Exception) {
        input.close()
        throw failure
    }
}

/** Unwrap a distribution-issued OCI layout, checking its manifest, config and layer. */
private suspend fun LinuxEnvironmentManager.extractOciArchive(archive: File, root: Path) {
    val layout = Files.createTempDirectory(root.parent, ".oci-")
    try {
        var total = 0L
        var count = 0
        TarArchiveInputStream(openImageArchive(archive)).use { tar ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val entry = tar.nextTarEntry ?: break
                require(++count <= 1024)
                val name = archivePath(entry.name)
                if (entry.isDirectory) continue
                require(entry.isFile && !entry.isSparse && !entry.isLink && !entry.isSymbolicLink)
                require(entry.size in 0..(MAX_EXPANDED - total))
                total += entry.size
                if (name != "index.json" && !name.matches(Regex("blobs/sha256/[a-f0-9]{64}"))) continue
                val target = layout.resolve(name)
                Files.createDirectories(target.parent)
                Files.newOutputStream(target, java.nio.file.StandardOpenOption.CREATE_NEW).buffered().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var remaining = entry.size
                    while (remaining > 0) {
                        currentCoroutineContext().ensureActive()
                        val n = tar.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                        require(n > 0) { "Truncated OCI archive" }
                        out.write(buffer, 0, n)
                        remaining -= n
                    }
                }
            }
        }
        fun json(file: File): JSONObject {
            require(file.length() in 1..(1024 * 1024L))
            return JSONObject(file.readText())
        }
        suspend fun blob(descriptor: JSONObject): File {
            val sha = descriptor.getString("digest")
            val size = descriptor.getLong("size")
            require(validDigest(sha) && size in 1..MAX_EXPANDED)
            val file = layout.resolve("blobs/sha256/" + sha.substringAfter(':')).toFile()
            require(verifiedFile(file, sha, size)) { "OCI archive blob checksum mismatch" }
            return file
        }
        val manifests = json(layout.resolve("index.json").toFile()).getJSONArray("manifests")
        val descriptors = (0 until manifests.length()).map { manifests.getJSONObject(it) }
        val descriptor = descriptors.firstOrNull {
            it.optJSONObject("platform")?.optString("architecture") == "arm64" &&
                it.optJSONObject("platform")?.optString("os") == "linux"
        } ?: descriptors.single()
        val manifest = json(blob(descriptor))
        require(manifest.getInt("schemaVersion") == 2)
        val config = json(blob(manifest.getJSONObject("config")))
        require(config.getString("architecture") == "arm64" && config.getString("os") == "linux")
        val layers = manifest.getJSONArray("layers")
        require(layers.length() == 1) { "Unsupported multi-layer archive" }
        val layer = layers.getJSONObject(0)
        require(layer.getString("mediaType") in listOf("application/vnd.oci.image.layer.v1.tar+gzip",
            "application/vnd.docker.image.rootfs.diff.tar.gzip", "application/vnd.oci.image.layer.v1.tar"))
        extract(blob(layer), root, allowGuestDevices = true)
    } finally {
        deleteStage(layout)
    }
}

private fun LinuxEnvironmentManager.imageCache(context: Context, distro: LinuxTerminalRuntime): File {
    val base = File(context.cacheDir.canonicalFile, "linux-image-cache-v1")
    val dir = File(base, distro.container)
    for (path in listOf(base, dir)) {
        require(path.canonicalFile == path.absoluteFile)
        if (!path.mkdir()) require(Files.isDirectory(path.toPath(), NOFOLLOW_LINKS))
    }
    return dir
}

internal fun LinuxEnvironmentManager.validDigest(value: String) = value.matches(Regex("sha256:[0-9a-f]{64}"))
private fun LinuxEnvironmentManager.digest(bytes: ByteArray) = "sha256:" + MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

private fun LinuxEnvironmentManager.request(url: String, token: String? = null, manifest: Boolean = false): Request =
    Request.Builder().url(url).apply {
        if (token != null) header("Authorization", "Bearer $token")
        if (manifest) header("Accept", "application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json")
        header("Accept-Encoding", "identity")
    }.build()

private suspend fun LinuxEnvironmentManager.readSmall(url: String, token: String? = null, manifest: Boolean = false,
    timeout: Long = 10, transfer: LinuxMirrorTransfer? = null): ByteArray =
    withRegistryResponse(request(url, token, manifest), metadata = true, metadataTimeout = timeout, transfer = transfer) { response ->
        if (!response.isSuccessful) throw IOException("Registry HTTP ${response.code} (${response.request.url.host})")
        val body = response.body ?: throw IOException("Empty registry metadata")
        val bytes = try { body.byteStream().readNBytes(1024 * 1024 + 1) }
            catch (failure: IOException) { throw transportFailure(response.request.url.host, failure) }
        require(bytes.size <= 1024 * 1024) { "Registry metadata is too large" }
        bytes
    }

private suspend fun LinuxEnvironmentManager.verifiedJson(url: String, token: String?, expected: String, manifest: Boolean = false,
    transfer: LinuxMirrorTransfer): JSONObject {
    require(validDigest(expected))
    val bytes = readSmall(url, token, manifest, transfer = transfer)
    require(digest(bytes) == expected) { "Registry metadata SHA-256 mismatch" }
    return JSONObject(String(bytes, Charsets.UTF_8))
}

internal fun LinuxEnvironmentManager.singleGzipLayer(manifest: JSONObject): Pair<String, Long> {
    require(manifest.getInt("schemaVersion") == 2)
    val layers = manifest.getJSONArray("layers")
    require(layers.length() == 1) { "Only pinned single-layer base images are supported" }
    val layer = layers.getJSONObject(0)
    require(layer.getString("mediaType") in listOf("application/vnd.oci.image.layer.v1.tar+gzip",
        "application/vnd.docker.image.rootfs.diff.tar.gzip"))
    val sha = layer.getString("digest")
    val size = layer.getLong("size")
    require(validDigest(sha) && size in 1..MAX_COMPRESSED)
    return sha to size
}

internal fun LinuxEnvironmentManager.validRange(value: String?, start: Long, size: Long): Boolean =
    start in 1 until size && value == "bytes $start-${size - 1}/$size"

private suspend fun LinuxEnvironmentManager.verifiedFile(file: File, expected: String, size: Long): Boolean {
    if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() != size) return false
    val hash = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            hash.update(buffer, 0, n)
        }
    }
    return "sha256:" + hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == expected
}

internal suspend fun LinuxEnvironmentManager.downloadVerified(
    url: String, token: String?, expected: String, size: Long, file: File,
    transfer: LinuxMirrorTransfer? = null, progress: (Int) -> Unit
) {
    require(size in 1..MAX_COMPRESSED && validDigest(expected))
    val path = file.toPath()
    val partial = File(file.parentFile, file.name + ".partial")
    val part = partial.toPath()
    for (p in listOf(path, part)) require(Files.notExists(p, NOFOLLOW_LINKS) ||
        Files.isRegularFile(p, NOFOLLOW_LINKS)) { "Unsafe layer cache path" }
    if (verifiedFile(file, expected, size)) { progress(100); return }
    Files.deleteIfExists(path)
    if (partial.length() > size || partial.length() == size && !verifiedFile(partial, expected, size))
        Files.deleteIfExists(part)
    if (partial.length() < size) {
        var received = partial.length()
        progress((received * 100 / size).toInt())
        var retry: Boolean
        do {
            currentCoroutineContext().ensureActive()
            val req = request(url, token).newBuilder().apply {
                if (received > 0) header("Range", "bytes=$received-")
            }.build()
            retry = false
            withRegistryResponse(req, transfer = transfer) { response ->
                if (received > 0 && response.code == 416) {
                    Files.deleteIfExists(part)
                    received = 0
                    retry = true
                    return@withRegistryResponse
                }
                val append = response.code == 206
                if (append) require(validRange(response.header("Content-Range"), received, size)) {
                    "Unexpected registry Content-Range"
                }
                else {
                    if (response.code != 200) throw IOException("Registry HTTP ${response.code} (${response.request.url.host})")
                    received = 0
                }
                val body = response.body ?: throw IOException("Empty image layer")
                require(body.contentLength() == -1L || body.contentLength() == size - received) {
                    "Registry layer content length mismatch"
                }
                val options = if (append) arrayOf<java.nio.file.OpenOption>(java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.APPEND, NOFOLLOW_LINKS)
                else arrayOf<java.nio.file.OpenOption>(java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE,
                    java.nio.file.StandardOpenOption.TRUNCATE_EXISTING, NOFOLLOW_LINKS)
                body.byteStream().use { input ->
                    Files.newOutputStream(part, *options).buffered().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var last = -1
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = try { input.read(buffer) }
                                catch (failure: IOException) { throw transportFailure(response.request.url.host, failure) }
                            if (count < 0) break
                            require(count.toLong() <= size - received) { "Image exceeds declared size" }
                            output.write(buffer, 0, count)
                            received += count
                            val percent = (received * 100 / size).toInt()
                            if (percent != last) { progress(percent); last = percent }
                        }
                    }
                }
                if (received != size) throw RegistryTransportFailure(response.request.url.host,
                    java.io.EOFException("Incomplete image layer; partial retained for retry"))
            }
        } while (retry)
    }
    currentCoroutineContext().ensureActive()
    if (!verifiedFile(partial, expected, size)) {
        Files.deleteIfExists(part)
        throw IOException("Image layer SHA-256 mismatch")
    }
    java.nio.channels.FileChannel.open(part, java.nio.file.StandardOpenOption.WRITE, NOFOLLOW_LINKS)
        .use { it.force(true) }
    Files.move(part, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    progress(100)
}

// No absolute archive paths, traversal, or OCI whiteouts. Absolute guest symlink TARGETS
// are valid, but symlinks are created last and never traversed by the installer.
internal fun LinuxEnvironmentManager.archivePath(raw: String): String {
    require(!raw.startsWith("/") && !raw.contains('\\') && !raw.contains('\u0000'))
    val pieces = raw.split('/').filter { it.isNotEmpty() && it != "." }
    require(pieces.none { it == ".." || it.startsWith(".wh.") }) { "Unsafe archive entry: $raw" }
    return pieces.joinToString("/")
}

private data class Link(val path: Path, val target: String, val hard: Boolean)
private suspend fun LinuxEnvironmentManager.extract(archive: File, root: Path, allowGuestDevices: Boolean = false) {
    val links = mutableListOf<Link>()
    val modes = mutableMapOf<Path, Int>()
    val occupied = mutableSetOf<Path>()
    var entries = 0
    var expanded = 0L
    TarArchiveInputStream(openImageArchive(archive)).use { tar ->
        while (true) {
            currentCoroutineContext().ensureActive()
            val entry = tar.nextTarEntry ?: break
            require(++entries <= MAX_ENTRIES) { "Too many image entries" }
            val name = archivePath(entry.name)
            if (name.isEmpty()) { require(entry.isDirectory); continue }
            val path = root.resolve(name)
            require(path.startsWith(root))
            Files.createDirectories(path.parent)
            when {
                // LXC/base tarballs may carry standard guest devices; the existing
                // runtime binds these from Android. Never create privileged nodes.
                allowGuestDevices && entry.isCharacterDevice && name in setOf(
                    "dev/null", "dev/zero", "dev/full", "dev/random", "dev/urandom", "dev/tty", "dev/ptmx"
                ) -> Unit
                entry.isDirectory -> {
                    require(!occupied.contains(path))
                    Files.createDirectories(path)
                    modes[path] = entry.mode and 511
                }
                entry.isSymbolicLink || entry.isLink -> {
                    require(occupied.add(path) && !Files.exists(path, NOFOLLOW_LINKS))
                    val target = entry.linkName
                    require(target.isNotEmpty() && !target.contains('\u0000'))
                    links.add(Link(path, target, entry.isLink))
                }
                entry.isFile && !entry.isSparse -> {
                    require(occupied.add(path) && !Files.exists(path, NOFOLLOW_LINKS))
                    require(entry.size >= 0 && entry.size <= MAX_EXPANDED - expanded)
                    expanded += entry.size
                    Files.newOutputStream(path, java.nio.file.StandardOpenOption.CREATE_NEW).buffered().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        var remaining = entry.size
                        while (remaining > 0) {
                            currentCoroutineContext().ensureActive()
                            val count = tar.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                            if (count <= 0) throw IOException("Truncated tar entry")
                            out.write(buffer, 0, count)
                            remaining -= count
                        }
                    }
                    Os.chmod(path.toString(), entry.mode and 511)
                }
                else -> throw IOException("Unsupported image archive entry: $name")
            }
        }
    }
    // No symlinks exist yet. Android may reject real hardlinks; copy pinned base-file
    // contents instead. This does not promise shared-inode semantics inside the guest.
    val pending = links.filter { it.hard }.toMutableList()
    while (pending.isNotEmpty()) {
        currentCoroutineContext().ensureActive()
        val ready = pending.filter {
            Files.isRegularFile(root.resolve(archivePath(it.target)), NOFOLLOW_LINKS)
        }
        require(ready.isNotEmpty()) { "Unresolved archive hardlink" }
        ready.forEach {
            val target = root.resolve(archivePath(it.target))
            val size = Files.size(target)
            require(size <= MAX_EXPANDED - expanded)
            expanded += size
            Files.copy(target, it.path, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
            pending.remove(it)
        }
    }
    links.filterNot { it.hard }.forEach {
        currentCoroutineContext().ensureActive()
        Files.createSymbolicLink(it.path, java.nio.file.Paths.get(it.target))
    }
    require(Files.isDirectory(root.resolve("root"), NOFOLLOW_LINKS)) { "Missing guest root home" }
    modes.entries.sortedByDescending { it.key.nameCount }.forEach { (path, mode) -> Os.chmod(path.toString(), mode) }
}

internal fun LinuxEnvironmentManager.deleteStage(root: Path) {
    Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            Os.chmod(dir.toString(), 448)
            return FileVisitResult.CONTINUE
        }
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            Files.delete(file)
            return FileVisitResult.CONTINUE
        }
        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
            if (exc != null) throw exc
            Files.delete(dir)
            return FileVisitResult.CONTINUE
        }
    })
}
