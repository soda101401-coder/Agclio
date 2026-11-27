package ai.antigem.data.local

import android.content.Context
import android.os.Build
import android.system.Os
import android.util.AtomicFile
import ai.antigem.data.local.chroot.ChrootManager
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject
import java.util.zip.GZIPInputStream

/** Requirements are bound before starting the requested command. */
enum class LinuxExecPolicy { DEFAULT, KERNEL_EXEC }

enum class LinuxInstallPhase { DOWNLOADING, EXTRACTING, READY, FAILED, CANCELLED }
data class LinuxInstallStatus(val phase: LinuxInstallPhase, val percent: Int = 0, val error: String? = null)

/**
 * Independent official single-layer OCI rootfs provisioning.
 * Existing PRoot-Distro directories are never modified. No guest code runs during installation.
 * Only the fixed official images in LinuxTerminalRuntime are accepted, not arbitrary OCI imports.
 */
object LinuxEnvironmentManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val jobs = mutableMapOf<LinuxTerminalRuntime, Job>()
    private val _states = MutableStateFlow<Map<LinuxTerminalRuntime, LinuxInstallStatus>>(emptyMap())
    val states = _states.asStateFlow()
    private val http = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS).build()
    private const val MAX_COMPRESSED = 200L * 1024 * 1024
    private const val MAX_EXPANDED = 2L * 1024 * 1024 * 1024
    private const val MAX_ENTRIES = 250_000

    private fun base(context: Context) = File(context.filesDir, "linux-runtimes")
    private fun location(context: Context, distro: LinuxTerminalRuntime) = File(base(context), distro.container)
    internal fun rootfs(context: Context, distro: LinuxTerminalRuntime) = File(location(context, distro), "rootfs")

    // Installation is independent of the currently packaged compatibility executor.
    fun canInstall(): Boolean = Build.SUPPORTED_ABIS.contains("arm64-v8a")

    fun supported(context: Context): Boolean =
        canInstall() && LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.CREST)

    fun installed(context: Context, distro: LinuxTerminalRuntime): Boolean = runCatching {
        val dir = location(context, distro).toPath()
        val marker = dir.resolve("image")
        Files.isDirectory(dir, NOFOLLOW_LINKS) &&
            Files.isDirectory(dir.resolve("rootfs"), NOFOLLOW_LINKS) &&
            Files.isRegularFile(marker, NOFOLLOW_LINKS) &&
            Files.size(marker) in 1..256 && Files.readString(marker).trim() == distro.image
    }.getOrDefault(false)

    private fun update(distro: LinuxTerminalRuntime, status: LinuxInstallStatus) = synchronized(lock) {
        _states.value = _states.value + (distro to status)
    }

    fun start(context: Context, distro: LinuxTerminalRuntime) {
        val app = context.applicationContext
        synchronized(lock) {
            if (jobs.containsKey(distro) || installed(app, distro)) return
            if (!canInstall()) {
                update(distro, LinuxInstallStatus(LinuxInstallPhase.FAILED, error = "Linux ARM64 is required"))
                return
            }
            update(distro, LinuxInstallStatus(LinuxInstallPhase.DOWNLOADING))
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    provision(app, distro)
                    update(distro, LinuxInstallStatus(LinuxInstallPhase.READY, 100))
                } catch (cancelled: CancellationException) {
                    update(distro, LinuxInstallStatus(LinuxInstallPhase.CANCELLED))
                    throw cancelled
                } catch (failure: Exception) {
                    update(distro, LinuxInstallStatus(LinuxInstallPhase.FAILED, error = failure.message ?: "Installation failed"))
                }
            }
            jobs[distro] = job
            job.invokeOnCompletion {
                synchronized(lock) {
                    if (jobs[distro] === job) {
                        jobs.remove(distro)
                        if (job.isCancelled && _states.value[distro]?.phase == LinuxInstallPhase.DOWNLOADING)
                            update(distro, LinuxInstallStatus(LinuxInstallPhase.CANCELLED))
                    }
                }
            }
            job.start()
        }
    }

    fun cancel(distro: LinuxTerminalRuntime) { synchronized(lock) { jobs[distro]?.cancel() } }

    private suspend fun provision(context: Context, distro: LinuxTerminalRuntime) {
        val parent = base(context).toPath()
        Files.createDirectories(parent)
        val destination = location(context, distro).toPath()
        if (Files.exists(destination, NOFOLLOW_LINKS)) throw IOException("Existing environment is preserved; installation cannot overwrite it")
        val stage = Files.createDirectory(parent.resolve(".stage-" + UUID.randomUUID()))
        Os.chmod(stage.toString(), 448)
        try {
            val repo = "library/" + distro.image.substringBefore(':')
            val digest = distro.image.substringAfter('@')
            require(repo.matches(Regex("library/[a-z]+")) && validDigest(digest))
            val tokenUrl = "https://auth.docker.io/token?service=registry.docker.io&scope=repository:$repo:pull"
            val token = JSONObject(String(readSmall(tokenUrl), Charsets.UTF_8)).getString("token")
            val registry = "https://registry-1.docker.io/v2/$repo"
            val manifest = verifiedJson("$registry/manifests/$digest", token, digest, true)
            val layer = singleGzipLayer(manifest)
            val configDigest = manifest.getJSONObject("config").getString("digest")
            val config = verifiedJson("$registry/blobs/$configDigest", token, configDigest)
            require(config.getString("architecture") == "arm64" && config.getString("os") == "linux") {
                "Image is not Linux ARM64"
            }
            val archive = stage.resolve("layer.tar.gz").toFile()
            download("$registry/blobs/${layer.first}", token, layer.first, layer.second, archive, distro)
            update(distro, LinuxInstallStatus(LinuxInstallPhase.EXTRACTING))
            val root = Files.createDirectory(stage.resolve("rootfs"))
            extract(archive, root)
            Files.delete(archive.toPath())
            Files.writeString(stage.resolve("image"), distro.image + "\n")
            currentCoroutineContext().ensureActive()
            // Both paths are within the same private directory. Publish only a completed install.
            Files.move(stage, destination, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            if (Files.exists(stage, NOFOLLOW_LINKS)) runCatching { deleteStage(stage) }
        }
    }

    internal fun validDigest(value: String) = value.matches(Regex("sha256:[0-9a-f]{64}"))
    private fun digest(bytes: ByteArray) = "sha256:" + MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun request(url: String, token: String? = null, manifest: Boolean = false): Request =
        Request.Builder().url(url).apply {
            if (token != null) header("Authorization", "Bearer $token")
            if (manifest) header("Accept", "application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json")
            header("Accept-Encoding", "identity")
        }.build()

    private fun readSmall(url: String, token: String? = null, manifest: Boolean = false): ByteArray =
        http.newCall(request(url, token, manifest)).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Registry HTTP ${response.code}")
            val bytes = response.body?.byteStream()?.readNBytes(1024 * 1024 + 1) ?: throw IOException("Empty response")
            require(bytes.size <= 1024 * 1024) { "Registry metadata is too large" }
            bytes
        }

    private fun verifiedJson(url: String, token: String, expected: String, manifest: Boolean = false): JSONObject {
        require(validDigest(expected))
        val bytes = readSmall(url, token, manifest)
        require(digest(bytes) == expected) { "Registry metadata SHA-256 mismatch" }
        return JSONObject(String(bytes, Charsets.UTF_8))
    }

    internal fun singleGzipLayer(manifest: JSONObject): Pair<String, Long> {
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

    private suspend fun download(url: String, token: String, expected: String, size: Long, file: File, distro: LinuxTerminalRuntime) {
        val hash = MessageDigest.getInstance("SHA-256")
        var received = 0L
        var lastPercent = -1
        http.newCall(request(url, token)).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Registry HTTP ${response.code}")
            val body = response.body ?: throw IOException("Empty image layer")
            body.byteStream().use { input ->
                file.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        received += count
                        require(received <= size) { "Image exceeds declared size" }
                        hash.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        val percent = (received * 100 / size).toInt()
                        if (percent != lastPercent) {
                            update(distro, LinuxInstallStatus(LinuxInstallPhase.DOWNLOADING, percent))
                            lastPercent = percent
                        }
                    }
                }
            }
        }
        val actual = "sha256:" + hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        require(received == size && actual == expected) { "Image layer size or SHA-256 mismatch" }
    }

    // No absolute archive paths, traversal, or OCI whiteouts. Absolute guest symlink TARGETS
    // are valid, but symlinks are created last and never traversed by the installer.
    internal fun archivePath(raw: String): String {
        require(!raw.startsWith("/") && !raw.contains('\\') && !raw.contains('\u0000'))
        val pieces = raw.split('/').filter { it.isNotEmpty() && it != "." }
        require(pieces.none { it == ".." || it.startsWith(".wh.") }) { "Unsafe archive entry: $raw" }
        return pieces.joinToString("/")
    }

    private data class Link(val path: Path, val target: String, val hard: Boolean)
    private suspend fun extract(archive: File, root: Path) {
        val links = mutableListOf<Link>()
        val modes = mutableMapOf<Path, Int>()
        val occupied = mutableSetOf<Path>()
        var entries = 0
        var expanded = 0L
        TarArchiveInputStream(GZIPInputStream(archive.inputStream().buffered())).use { tar ->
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

    private fun deleteStage(root: Path) {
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

    /** Direct host launch, not a Termux session. The Rust owned PTY wraps this launch spec. */
    internal fun terminalLaunch(context: Context, distro: LinuxTerminalRuntime, workspace: File? = null): LocalPtyLaunch =
        launchPlan(context, distro, listOf("/bin/sh"), workspace, interactive = true)

    /** Same guest command construction and supervisor for PTY and noninteractive execution. */
    fun startStdio(
        context: Context, distro: LinuxTerminalRuntime, argv: List<String>,
        redirectErrorStream: Boolean = false, workspace: File? = null,
        policy: LinuxExecPolicy = LinuxExecPolicy.DEFAULT
    ): RuntimeExecutionHandle =
        AndroidHostRuntime.startStdio(context, launchPlan(context, distro, argv, workspace, policy), redirectErrorStream)

    // Probe only a fixed no-op in this rootfs. The requested argv is passed to
    // exactly one exec, and its exit code is never a reason to retry it.
    internal val crestSelectionScript = """
        crest=${'$'}1
        rootfs=${'$'}2
        workspace=${'$'}3
        resolver=${'$'}4
        shift 4
        probe=${'$'}(timeout 5 "${'$'}crest" --probe 2>&1) || { printf '%s\n' "${'$'}probe" >&2; exit 125; }
        printf '%s\n' "${'$'}probe" | grep -q 'filter RET_ERRNO    WORKS' ||
            { printf '%s\n' 'Crest-Chroot seccomp probe failed' "${'$'}probe" >&2; exit 125; }
        cwd=/root
        if [ -n "${'$'}workspace" ]; then cwd=/workspace; fi
        set -- --work-dir "${'$'}cwd" --env HOME=/root \
            --env "PATH=${'$'}{AGCLIO_GUEST_TOOL_PATH:-/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin}" \
            --env TERM=xterm-256color --env TMPDIR=/tmp "${'$'}rootfs" "${'$'}@"
        if [ -n "${'$'}workspace" ]; then set -- --bind "${'$'}workspace:/workspace" "${'$'}@"; fi
        if [ -n "${'$'}resolver" ]; then set -- --bind "${'$'}resolver:/etc/resolv.conf:ro" "${'$'}@"; fi
        if [ -n "${'$'}{AGCLIO_GUEST_JAVA_HOME:-}" ]; then
            set -- --env "JAVA_HOME=${'$'}AGCLIO_GUEST_JAVA_HOME" "${'$'}@"
        fi
        if [ -n "${'$'}{AGCLIO_GUEST_GIT_ROOT:-}" ]; then
            set -- --env "GIT_EXEC_PATH=${'$'}AGCLIO_GUEST_GIT_ROOT/libexec/git-core" \
                --env "GIT_TEMPLATE_DIR=${'$'}AGCLIO_GUEST_GIT_ROOT/share/git-core/templates" \
                --env "GIT_SSL_CAINFO=${'$'}AGCLIO_GUEST_GIT_ROOT/ssl/cacert.pem" "${'$'}@"
        fi
        if [ -n "${'$'}{AGCLIO_GUEST_ANDROID_SDK:-}" ]; then
            set -- --env "ANDROID_HOME=${'$'}AGCLIO_GUEST_ANDROID_SDK" --env "ANDROID_SDK_ROOT=${'$'}AGCLIO_GUEST_ANDROID_SDK" "${'$'}@"
        fi
        if [ -n "${'$'}{AGCLIO_GUEST_ANDROID_NDK:-}" ]; then
            set -- --env "ANDROID_NDK_HOME=${'$'}AGCLIO_GUEST_ANDROID_NDK" "${'$'}@"
        fi
        oldifs=${'$'}IFS
        IFS='
'
        set -f
        for mount in ${'$'}{AGCLIO_GUEST_TOOL_MOUNTS:-}; do
            set -- --bind "${'$'}mount:ro" "${'$'}@"
        done
        IFS=${'$'}oldifs
        set +f
        if timeout 5 "${'$'}crest" --file-backed "${'$'}rootfs" /bin/sh -c ':' >/dev/null 2>&1; then
            set -- --file-backed "${'$'}@"
        elif ! timeout 5 "${'$'}crest" "${'$'}rootfs" /bin/sh -c ':' >/dev/null 2>&1; then
            printf '%s\n' 'Neither Crest-Chroot mapping mode can start this Linux environment.' >&2
            exit 125
        fi
        exec "${'$'}crest" "${'$'}@"
    """.trimIndent()

    private const val GUEST_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

    private fun prootPlan(
        context: Context, root: File, argv: List<String>, workspace: String, resolver: String
    ): LocalPtyLaunch {
        val native = File(context.applicationInfo.nativeLibraryDir)
        val executable = File(native, "libagclio_proot.so")
        val loader = File(native, "libagclio_proot_loader.so")
        check(executable.canExecute() && loader.canExecute() &&
            File(native, "libagclio_proot_talloc.so").isFile &&
            File(native, "libagclio_proot_shmem.so").isFile
        ) { "This command requires the packaged Linux kernel-exec backend" }

        val args = buildList {
            addAll(listOf("proot", "-r", root.absolutePath, "-b", "/dev", "-b", "/proc"))
            if (workspace.isNotEmpty()) addAll(listOf("-b", "$workspace:/workspace"))
            if (resolver.isNotEmpty()) addAll(listOf("-b", "$resolver:/etc/resolv.conf"))
            addAll(listOf("-w", if (workspace.isEmpty()) "/root" else "/workspace",
                "/usr/bin/env", "-i", "HOME=/root", "PATH=$GUEST_PATH", "TMPDIR=/tmp", "TERM=xterm-256color"))
            addAll(argv)
        }
        val environment = AndroidHostRuntime.environment(context) + mapOf(
            "PROOT_LOADER" to loader.absolutePath,
            "PROOT_TMP_DIR" to context.cacheDir.absolutePath,
            "LD_LIBRARY_PATH" to native.absolutePath
        )
        return LocalPtyLaunch(executable.absolutePath, context.filesDir.absolutePath,
            args.toTypedArray(), environment.map { "${it.key}=${it.value}" }.toTypedArray())
    }

    private fun resolverOverride(context: Context, root: File): String {
        // Preserve existing guest DNS configuration. The generated file
        // belongs to this environment and stays outside the guest root.
        if (Files.exists(root.toPath().resolve("etc/resolv.conf"), NOFOLLOW_LINKS)) return ""
        val servers = ChrootManager.androidDns(context).distinct().take(3)
        if (servers.isEmpty()) return ""
        val file = File(checkNotNull(root.parentFile), "android-resolv.conf")
        return synchronized(lock) {
            val owner = AtomicFile(file)
            val output = owner.startWrite()
            try {
                output.write(servers.joinToString("\n", postfix = "\n") { "nameserver $it" }.toByteArray())
                owner.finishWrite(output)
                file.absolutePath
            } catch (error: IOException) {
                owner.failWrite(output)
                throw error
            }
        }
    }

    private fun launchPlan(
        context: Context, distro: LinuxTerminalRuntime, argv: List<String>, workspace: File?,
        policy: LinuxExecPolicy = LinuxExecPolicy.DEFAULT,
        interactive: Boolean = false
    ): LocalPtyLaunch {
        require(argv.isNotEmpty() && argv.first().startsWith("/")) { "Absolute guest executable required" }
        require(installed(context, distro) && RustProcessRuntime.packaged(context)) {
            "Linux environment or host supervisor unavailable"
        }
        val root = rootfs(context, distro)
        val mappedWorkspace = workspace?.let {
            require(it.isAbsolute) { "Absolute workspace path required" }
            it.canonicalFile.also { path ->
                require(path.parentFile != null && path.isDirectory && path.canExecute() &&
                    ':' !in path.path && '\n' !in path.path) { "Workspace cannot be mapped" }
            }.path
        }.orEmpty()
        val resolver = resolverOverride(context, root)
        val tools = SharedTools.binding(context, distro, policy)
        // Use the same frozen tool selection for the shell mode, mounts and PATH.
        val command = if (interactive) argv + if (tools.mounts.isEmpty()) "-l" else "-i" else argv
        if (policy == LinuxExecPolicy.KERNEL_EXEC) return prootPlan(context, root, command, mappedWorkspace, resolver)
        require(supported(context)) { "Crest-Chroot is unavailable" }
        val guestPath = tools.path(GUEST_PATH)
        val args = arrayOf("sh", "-c", crestSelectionScript, "sh", distro.crestExecutable(context).absolutePath,
            root.absolutePath, mappedWorkspace, resolver) + command.toTypedArray()
        val environment = AndroidHostRuntime.environment(context) + mapOf(
            "AGCLIO_GUEST_TOOL_PATH" to guestPath,
            "AGCLIO_GUEST_TOOL_MOUNTS" to tools.encodedMounts(),
            "AGCLIO_GUEST_JAVA_HOME" to tools.guestRoot(SharedTool.JAVA),
            "AGCLIO_GUEST_GIT_ROOT" to tools.guestRoot(SharedTool.GIT),
            "AGCLIO_GUEST_ANDROID_SDK" to tools.sdk?.guestRoot.orEmpty(),
            "AGCLIO_GUEST_ANDROID_NDK" to tools.sdk?.guestNdkBuild.orEmpty()
        )
        return LocalPtyLaunch("/system/bin/sh", context.filesDir.absolutePath, args,
            environment.map { "${it.key}=${it.value}" }.toTypedArray())
    }
}
