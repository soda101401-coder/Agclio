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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.map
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
    client: okhttp3.OkHttpClient = http, block: suspend (okhttp3.Response) -> T): T {
    val job = checkNotNull(currentCoroutineContext()[Job])
    val call = client.newCall(request)
    call.timeout().timeout(if (metadata) 20L else 20L * 60, TimeUnit.SECONDS)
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
        throw failure
    } finally {
        synchronized(lock) { if (activeCalls[job] === call) activeCalls.remove(job) }
    }
}

private data class RegistrySource(
    val label: String,
    val registryBase: String,
    val tokenUrl: String?,
    val preference: LinuxImageSourcePreference,
)

private fun LinuxEnvironmentManager.registrySources(repo: String): List<RegistrySource> = listOf(
    RegistrySource("Docker Hub", "https://registry-1.docker.io",
        "https://auth.docker.io/token?service=registry.docker.io&scope=repository:$repo:pull",
        LinuxImageSourcePreference.DOCKER_HUB),
    RegistrySource("GCR Mirror", "https://mirror.gcr.io", null,
        LinuxImageSourcePreference.GCR),
)

private suspend fun LinuxEnvironmentManager.fetchToken(source: RegistrySource): String? {
    val url = source.tokenUrl ?: return null
    val json = JSONObject(String(readSmall(url), Charsets.UTF_8))
    return json.optString("token").ifBlank { json.optString("access_token") }
        .takeIf(String::isNotBlank) ?: throw IOException("Missing registry token")
}

internal suspend fun LinuxEnvironmentManager.provision(context: Context, distro: LinuxTerminalRuntime, stage: Path): String {
    require(Files.isDirectory(stage, NOFOLLOW_LINKS))
    val repo = "library/" + distro.image.substringBefore(':')
    val allRegistries = registrySources(repo)
    val domesticOfficial = LinuxImageSources.domestic(distro)
    val domesticLxc = LinuxImageSources.domesticLxcFallback(distro)
    val internationalArchives = LinuxImageSources.international(distro)
    val selectedPref = imageSourcePreference(context)

    // Stagger probe starts in priority order, without shutting down a slow but viable source.
    // Probes do not touch disk. Only the single consumer may append/extract.
    fun archive(source: LinuxImageSources.Source) = LinuxImageRoute(source.label) {
        val candidate = resolveArchive(source)
        suspend { installArchive(context, distro, stage, candidate) }
    }
    fun registries(sources: List<RegistrySource>) = sources.map { source ->
        LinuxImageRoute(source.label) {
            val image = resolveRegistry(context, repo, distro, source)
            suspend { installRegistry(context, distro, stage, image) to null }
        }
    }

    val explicitRoutes: List<LinuxImageRoute<suspend () -> Pair<String, String?>>> =
        if (selectedPref == LinuxImageSourcePreference.AUTO) emptyList()
        else {
            val matchedArchives = (domesticOfficial + domesticLxc + internationalArchives)
                .filter { it.preference == selectedPref }
                .map(::archive)
            val matchedRegistries = registries(allRegistries.filter { it.preference == selectedPref })
            matchedArchives + matchedRegistries
        }

    val (autoRoutes, autoFallback) = if (LinuxImageSources.preferDomestic()) {
        (domesticOfficial.map(::archive) + domesticLxc.map(::archive) +
            registries(allRegistries) + internationalArchives.drop(1).map(::archive)) to
            archive(internationalArchives.first())
    } else {
        (internationalArchives.dropLast(1).map(::archive) + registries(allRegistries) +
            listOf(archive(internationalArchives.last())) + domesticOfficial.map(::archive)) to
            domesticLxc.firstOrNull()?.let(::archive)
    }

    val (routes, fallback) = if (explicitRoutes.isNotEmpty()) {
        val preferredLabels = explicitRoutes.mapTo(mutableSetOf()) { it.label }
        (explicitRoutes + autoRoutes.filterNot { it.label in preferredLabels }) to
            autoFallback?.takeUnless { it.label in preferredLabels }
    } else {
        autoRoutes to autoFallback
    }

    val testingDetail = if (explicitRoutes.size == 1) "${explicitRoutes.first().label} · connecting"
        else "Testing image sources"
    update(distro, LinuxInstallStatus(LinuxInstallPhase.DOWNLOADING, detail = testingDetail))
    val (image, source) = raceLinuxImageRoutes(
        routes = routes,
        cancelCalls = { job -> synchronized(lock) { activeCalls[job]?.cancel() } },
        fallback = fallback,
    ) { install ->
        try {
            install()
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val root = stage.resolve("rootfs")
            if (Files.exists(root, NOFOLLOW_LINKS)) {
                runCatching { deleteStage(root) }.exceptionOrNull()?.let { cleanup ->
                    failure.addSuppressed(cleanup)
                    throw IOException("Could not clean interrupted image extraction", failure)
                }
            }
            throw failure
        }
    }
    finishProvision(context, distro, stage, image, source)
    return image
}

private data class RegistryImage(
    val label: String, val layerUrl: String, val token: String?, val digest: String, val size: Long,
)

private suspend fun LinuxEnvironmentManager.resolveRegistry(
    context: Context, repo: String, distro: LinuxTerminalRuntime, source: RegistrySource,
): RegistryImage {
    val digest = distro.image.substringAfter('@')
    require(repo.matches(Regex("library/[a-z]+")) && validDigest(digest))
    val token = imageStage("authentication") { fetchToken(source) }
    val registry = "${source.registryBase}/v2/$repo"
    val manifest = imageStage("manifest") { verifiedJson("$registry/manifests/$digest", token, digest, manifest = true) }
    imageStage("configuration") {
        val descriptor = manifest.getJSONObject("config")
        val cfgDigest = descriptor.getString("digest")
        if (!descriptor.has("data")) {
            verifiedJson("$registry/blobs/$cfgDigest", token, cfgDigest)
        } else {
            val bytes = android.util.Base64.decode(descriptor.getString("data"), android.util.Base64.DEFAULT)
            require(descriptor.getLong("size") == bytes.size.toLong() && digest(bytes) == cfgDigest) {
                "Inline image configuration mismatch"
            }
            JSONObject(bytes.toString(Charsets.UTF_8))
        }.also {
            require(it.getString("architecture") == "arm64" && it.getString("os") == "linux") {
                "Image is not Linux ARM64"
            }
        }
    }
    val (sha, size) = imageStage("manifest") { singleGzipLayer(manifest) }
    val layerUrl = "$registry/blobs/$sha"
    // If a complete or partial layer is cached, let downloadVerified check or resume it.
    // Otherwise prove the redirect/CDN is serving bytes, not just that metadata is available.
    val cache = File(context.cacheDir, "linux-image-cache-v1/${distro.container}")
    val archive = File(cache, sha.substringAfter(':') + ".blob")
    val partial = File(cache, archive.name + ".partial")
    if (!Files.isRegularFile(archive.toPath(), NOFOLLOW_LINKS) &&
        !Files.isRegularFile(partial.toPath(), NOFOLLOW_LINKS)) {
        imageStage("layer probe") {
            probeImageBytes(layerUrl, token) { LinuxImageSources.gzipHeader(it) }.also {
                require(it == size) { "Layer probe size mismatch" }
            }
        }
    }
    return RegistryImage(source.label, layerUrl, token, sha, size)
}

private suspend fun LinuxEnvironmentManager.installRegistry(
    context: Context, distro: LinuxTerminalRuntime, stage: Path, image: RegistryImage,
): String {
    val cache = imageCache(context, distro)
    val archive = File(cache, image.digest.substringAfter(':') + ".blob")
    val retained = listOf(archive, File(cache, archive.name + ".partial"))
        .filter { Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }
        .maxOfOrNull { it.length().coerceIn(0L, image.size) } ?: 0L
    val remaining = image.size - retained
    val headroom = 64L * 1024 * 1024
    val sameDevice = Os.stat(stage.toString()).st_dev == Os.stat(cache.path).st_dev
    require(stage.toFile().usableSpace >= MAX_EXPANDED + headroom + (if (sameDevice) remaining else 0L) &&
        cache.usableSpace >= remaining + headroom) { "Insufficient storage for verified layer and bounded extraction" }
    receiveImage(distro, image.label, image.layerUrl, image.token, image.digest, image.size, archive)
    update(distro, LinuxInstallStatus(LinuxInstallPhase.EXTRACTING))
    val root = Files.createDirectory(stage.resolve("rootfs"))
    extract(archive, root)
    retainVerifiedImage(cache, archive)
    require(rootfsProblem(root.toFile(), distro) == null) { rootfsProblem(root.toFile(), distro) ?: "Invalid guest" }
    return distro.image
}

private suspend fun LinuxEnvironmentManager.receiveImage(
    distro: LinuxTerminalRuntime, label: String, url: String, token: String?, digest: String, size: Long, archive: File,
) = imageStage("download") {
    update(distro, LinuxInstallStatus(LinuxInstallPhase.DOWNLOADING, detail = "$label · connecting to image storage"))
    val partial = File(archive.parentFile, archive.name + ".partial")
    val before = partial.length()
    fun progress(percent: Int, downloaded: Long? = null, total: Long? = null) = update(
        distro,
        LinuxInstallStatus(
            phase = LinuxInstallPhase.DOWNLOADING,
            percent = percent,
            detail = "$label · receiving image",
            downloadedBytes = downloaded,
            totalBytes = total
        )
    )
    val reportBytes: (Long, Long) -> Unit = { received, total ->
        val pct = if (total > 0L) ((received * 100L) / total).toInt().coerceIn(0, 100) else 0
        progress(pct, received, total)
    }
    var zeroByteRetries = 0
    var resumeRetries = 0
    var lastBefore = before
    while (true) {
        try {
            downloadVerified(url, token, digest, size, archive, client = http, onBytes = reportBytes) {}
            return@imageStage
        } catch (failure: RegistryTransportFailure) {
            currentCoroutineContext().ensureActive()
            val after = partial.length()
            if (after > lastBefore && resumeRetries < 2) {
                resumeRetries++
                lastBefore = after
                delay(500L * resumeRetries)
            } else if (after <= lastBefore && zeroByteRetries < 2) {
                zeroByteRetries++
                delay(700L * zeroByteRetries)
            } else {
                throw failure
            }
        }
    }
}

private fun retainVerifiedImage(cache: File, archive: File) {
    cache.listFiles()?.filter { it.name != archive.name &&
        it.name.matches(Regex("[a-f0-9]{64}\\.blob(\\.partial)?")) &&
        Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) }?.forEach { Files.deleteIfExists(it.toPath()) }
}

internal suspend fun LinuxEnvironmentManager.finishProvision(context: Context, distro: LinuxTerminalRuntime, stage: Path,
    image: String, source: String?, localArchive: Boolean = false) {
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
        LinuxInstalledImageReceipt.create(stage, distro, image, archiveSource = source, localArchive = localArchive)
        LinuxInstalledImageReceipt.writeMarker(stage, image)
        currentCoroutineContext().ensureActive()
}


private suspend fun LinuxEnvironmentManager.resolveArchive(source: LinuxImageSources.Source): LinuxImageSources.Candidate {
    val directory = source.base + source.directory
    val paths = if (source.rolling) imageStage("listing") {
        LinuxImageSources.snapshots(readSmall(directory).toString(Charsets.UTF_8)).map { directory + it + "/" }
    } else listOf(directory)
    var last: Exception? = null
    for (path in paths) {
        try {
            val sha = imageStage("checksum") {
                LinuxImageSources.checksum(readSmall(path + source.checksum).toString(Charsets.UTF_8), source.filename)
                    ?: throw IOException("Missing or ambiguous SHA-256")
            }
            val url = path + source.filename
            val size = imageStage("archive probe") {
                probeImageBytes(url, null) { LinuxImageSources.archiveHeader(source, it) }
            }
            return LinuxImageSources.Candidate(source, url, sha, size)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            last = failure
        }
    }
    throw last ?: IOException("No ARM64 archive snapshot")
}

private suspend fun LinuxEnvironmentManager.probeImageBytes(
    url: String, token: String?, looksLikeArchive: (ByteArray) -> Boolean,
): Long {
    val req = request(url, token).newBuilder().header("Range", "bytes=0-31").build()
    return withRegistryResponse(req, metadata = true) { response ->
        val body = response.body ?: throw IOException("Missing image body")
        val size = when (response.code) {
            206 -> linuxProbeRangeSize(response.header("Content-Range")) ?: throw IOException("Invalid image range")
            200 -> body.contentLength()
            else -> throw IOException("Image HTTP " + response.code)
        }
        require(size in 1..MAX_COMPRESSED) { "Invalid image size" }
        val sample = body.byteStream().readNBytes(minOf(size, 32L).toInt())
        require(sample.size == minOf(size, 32L).toInt() && looksLikeArchive(sample)) { "Unexpected image archive header" }
        size
    }
}

private suspend fun LinuxEnvironmentManager.installArchive(
    context: Context, distro: LinuxTerminalRuntime, stage: Path, candidate: LinuxImageSources.Candidate,
): Pair<String, String?> {
    val cache = imageCache(context, distro)
    val source = candidate.source
    val archive = File(cache, candidate.digest.substringAfter(':') + ".blob")
    val root = stage.resolve("rootfs")
    val extra = if (source.format == LinuxImageSources.Format.OCI) MAX_EXPANDED else 0L
    check(stage.toFile().usableSpace >= MAX_EXPANDED + extra + candidate.size + 64L * 1024 * 1024 &&
        cache.usableSpace >= candidate.size + 64L * 1024 * 1024) { "Insufficient archive storage" }
    // The tiny readiness request has already closed; this is the only full-body GET.
    // The digest-keyed cache resumes partials and verifies before publication.
    receiveImage(distro, source.label, candidate.url, null, candidate.digest, candidate.size, archive)
    update(distro, LinuxInstallStatus(LinuxInstallPhase.EXTRACTING, detail = source.label))
    Files.createDirectory(root)
    if (source.format == LinuxImageSources.Format.OCI) extractOciArchive(archive, root)
    else extract(archive, root, allowGuestDevices = true)
    verifyArchiveRelease(root, distro)
    val problem = rootfsProblem(root.toFile(), distro)
    require(problem == null) { problem ?: "Invalid guest" }
    retainVerifiedImage(cache, archive)
    return LinuxImageSources.archiveImage(distro, candidate.digest) to source.label
}

internal fun verifyArchiveRelease(root: Path, distro: LinuxTerminalRuntime) {
    val release = LinuxRootfsIdentity.resolve(root.toFile(), "/etc/os-release")
    require(release != null && release.isFile && release.length() in 1..16384 &&
        LinuxImageSources.releaseMatches(distro, release.readText())) { "Archive distribution/release mismatch" }
}

internal fun LinuxEnvironmentManager.openImageArchive(file: File): java.io.InputStream {
    val input = file.inputStream().buffered()
    try {
        input.mark(6)
        val magic = input.readNBytes(6)
        input.reset()
        return when {
            magic.size >= 2 && magic[0] == 0x1f.toByte() && magic[1] == 0x8b.toByte() -> GZIPInputStream(input, 64 * 1024)
            magic.contentEquals(byteArrayOf(0xfd.toByte(), 0x37, 0x7a, 0x58, 0x5a, 0x00)) -> XZInputStream(input, 128 * 1024)
            else -> input
        }
    } catch (failure: Exception) {
        input.close()
        throw failure
    }
}

/** Unwrap a distribution-issued OCI layout, checking its manifest, config and layer. */
internal suspend fun LinuxEnvironmentManager.extractOciArchive(archive: File, root: Path, localArchive: Boolean = false) {
    val layout = Files.createTempDirectory(root.parent, ".oci-")
    try {
        var total = 0L
        var count = 0
        TarArchiveInputStream(openArchivePayload(archive, localArchive)).use { tar ->
            val buffer = ByteArray(64 * 1024)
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
        extract(blob(layer), root, allowGuestDevices = true, localArchive = localArchive)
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
): ByteArray =
    withRegistryResponse(request(url, token, manifest), metadata = true) { response ->
        if (!response.isSuccessful) throw IOException("Registry HTTP ${response.code} (${response.request.url.host})")
        val body = response.body ?: throw IOException("Empty registry metadata")
        val bytes = try { body.byteStream().readNBytes(1024 * 1024 + 1) }
            catch (failure: IOException) { throw transportFailure(response.request.url.host, failure) }
        require(bytes.size <= 1024 * 1024) { "Registry metadata is too large" }
        bytes
    }

private suspend fun LinuxEnvironmentManager.verifiedJson(url: String, token: String?, expected: String, manifest: Boolean = false): JSONObject {
    require(validDigest(expected))
    val bytes = readSmall(url, token, manifest)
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
    client: okhttp3.OkHttpClient = http,
    onBytes: ((Long, Long) -> Unit)? = null,
    progress: (Int) -> Unit
) {
    require(size in 1..MAX_COMPRESSED && validDigest(expected))
    val path = file.toPath()
    val partial = File(file.parentFile, file.name + ".partial")
    val part = partial.toPath()
    for (p in listOf(path, part)) require(Files.notExists(p, NOFOLLOW_LINKS) ||
        Files.isRegularFile(p, NOFOLLOW_LINKS)) { "Unsafe layer cache path" }
    if (verifiedFile(file, expected, size)) { onBytes?.invoke(size, size); progress(100); return }
    Files.deleteIfExists(path)
    val partialSize = partial.length()
    val verifiedCompletePartial = partialSize == size && verifiedFile(partial, expected, size)
    if (!verifiedCompletePartial && partialSize >= size)
        Files.deleteIfExists(part)
    if (!verifiedCompletePartial && partial.length() < size) {
        var received = partial.length()
        if (received > 0) { onBytes?.invoke(received, size); progress((received * 100 / size).toInt()) }
        var retry: Boolean
        do {
            currentCoroutineContext().ensureActive()
            val req = request(url, token).newBuilder().apply {
                if (received > 0) header("Range", "bytes=$received-")
            }.build()
            retry = false
            withRegistryResponse(req, client = client) { response ->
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
                    Files.newOutputStream(part, *options).buffered(64 * 1024).use { output ->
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
                            if (percent != last) { onBytes?.invoke(received, size); progress(percent); last = percent }
                        }
                    }
                }
                if (received != size) throw RegistryTransportFailure(response.request.url.host,
                    java.io.EOFException("Incomplete image layer; partial retained for retry"))
            }
        } while (retry)
    }
    currentCoroutineContext().ensureActive()
    if (!verifiedCompletePartial && !verifiedFile(partial, expected, size)) {
        Files.deleteIfExists(part)
        throw IOException("Image layer SHA-256 mismatch")
    }
    java.nio.channels.FileChannel.open(part, java.nio.file.StandardOpenOption.WRITE, NOFOLLOW_LINKS)
        .use { it.force(true) }
    Files.move(part, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    onBytes?.invoke(size, size)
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

private suspend fun LinuxEnvironmentManager.openArchivePayload(file: File, localArchive: Boolean): java.io.InputStream =
    openImageArchive(file).let { if (localArchive) boundedLocalArchive(it) else it }

private data class Link(val path: Path, val target: String, val hard: Boolean)
internal suspend fun LinuxEnvironmentManager.extract(
    archive: File, root: Path, allowGuestDevices: Boolean = false, localArchive: Boolean = false,
) {
    val links = mutableListOf<Link>()
    val modes = mutableMapOf<Path, Int>()
    val occupied = mutableSetOf<Path>()
    var entries = 0
    var expanded = 0L
    val buffer = ByteArray(64 * 1024)
    TarArchiveInputStream(openArchivePayload(archive, localArchive)).use { tar ->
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
    var pending = links.filter { it.hard }
    while (pending.isNotEmpty()) {
        currentCoroutineContext().ensureActive()
        val (ready, remaining) = pending.partition {
            Files.isRegularFile(root.resolve(archivePath(it.target)), NOFOLLOW_LINKS)
        }
        require(ready.isNotEmpty()) { "Unresolved archive hardlink" }
        ready.forEach {
            val target = root.resolve(archivePath(it.target))
            val size = Files.size(target)
            require(size <= MAX_EXPANDED - expanded)
            expanded += size
            if (localArchive) {
                Files.newInputStream(target, NOFOLLOW_LINKS).use { input ->
                    Files.newOutputStream(it.path, java.nio.file.StandardOpenOption.CREATE_NEW).use { output ->
                        require(copyLocalArchiveEntry(boundedLocalArchive(input, size), output, buffer) == size)
                    }
                }
                Os.chmod(it.path.toString(), Os.stat(target.toString()).st_mode and 511)
            } else {
                Files.copy(target, it.path, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
            }
        }
        pending = remaining
    }
    links.filterNot { it.hard }.forEach {
        currentCoroutineContext().ensureActive()
        Files.createSymbolicLink(it.path, java.nio.file.Paths.get(it.target))
    }
    if (!localArchive) require(Files.isDirectory(root.resolve("root"), NOFOLLOW_LINKS)) { "Missing guest root home" }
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
