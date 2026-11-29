package ai.antigem.data.local

import android.content.Context
import android.os.Build
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes
import java.io.IOException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class SharedTool(val id: String, val title: String, val source: String, val executable: String = id,
    val sdkData: Boolean = false) {
    NODE("node", "Node.js / npm", "nodejs.org"),
    PYTHON("python", "Python 3.12 / pip", "Astral python-build-standalone", "python3.12"),
    BUN("bun", "Bun", "oven-sh/bun"),
    GO("go", "Go", "go.dev"),
    RUST("rust", "Rust / Cargo", "static.rust-lang.org", "rustc"),
    JAVA("java", "Java 21 / JDK", "Eclipse Adoptium"),
    GIT("git", "Git / Git LFS", "GitHub Desktop · Dugite"),
    CODEX_ACP("codex-acp", "Codex ACP", "Agent Client Protocol"),
    RIPGREP("rg", "ripgrep", "BurntSushi/ripgrep"),
    JQ("jq", "jq", "jqlang/jq"),
    FD("fd", "fd", "sharkdp/fd"),
    UV("uv", "uv / uvx", "astral-sh/uv"),
    CMAKE("cmake", "CMake", "Kitware/CMake"),
    NINJA("ninja", "Ninja", "ninja-build/ninja"),
    GRADLE("gradle", "Gradle", "Gradle"),
    ANDROID_BUILD_TOOLS("android-build-tools", "Android ARM64 Build-tools 36", "Commit451 · AOSP rebuild", "aapt2"),
    ANDROID_PLATFORM_36("android-platform-36", "Android SDK Platform 36", "Google", "platforms/android-36/android.jar", true),
    ANDROID_PLATFORM_37_1("android-platform-37-1", "Android SDK Platform 37.1", "Google", "platforms/android-37.1/android.jar", true),
    ANDROID_JAVA_TOOLS("android-java-tools", "Android Build-tools 36 · D8 / apksigner", "Google", "build-tools/36.0.0/lib/d8.jar", true),
    ANDROID_NDK_28("android-ndk-28", "Android NDK 28.2 · C/C++", "Google + ARM64 rebuild", "ndk/28.2.13676358/source.properties", true);

    val entryPath: String get() = if (sdkData) executable else "bin/$executable"
    val onlineVersions: Boolean get() = this == NODE || this == GO
}

data class SharedToolState(val running: Boolean = false, val message: String = "", val failed: Boolean = false,
    val downloadedBytes: Long? = null, val inventoryRevision: Long = 0,
    val retryInstall: Boolean = false, val requestedVersion: String? = null)

data class SharedToolRelease(val version: String, val bytes: Long)
data class SharedToolInventory(val active: String?, val releases: List<SharedToolRelease>, val cacheBytes: Long = 0) {
    val bytes: Long get() = releases.sumOf { it.bytes }
}

/** Same on-disk releases and active indexes as Go components.Store. */
object SharedTools {
    private const val TARGET = "linux-arm64"
    private val segment = Regex("[a-zA-Z0-9][a-zA-Z0-9._+-]{0,127}")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val jobs = mutableMapOf<SharedTool, Job>()
    private val _states = MutableStateFlow<Map<SharedTool, SharedToolState>>(emptyMap())
    val states = _states.asStateFlow()

    internal fun root(context: Context) = File(context.filesDir, "components")
    fun supported(context: Context): Boolean =
        Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" &&
            AndroidHostRuntime.rustAvailable(context) &&
            RustLocalBridge.packaged(context)

    private fun target(root: File, componentId: String): File? = runCatching {
        val store = File(checkNotNull(root.parentFile).canonicalFile, root.name)
        if (!Files.isDirectory(store.toPath(), NOFOLLOW_LINKS)) return@runCatching null
        val target = File(store, "$componentId/$TARGET")
        target.takeIf { it.canonicalFile == it.absoluteFile && Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
    }.getOrNull()

    private fun verifiedRelease(target: File, tool: SharedTool, version: String): File? = runCatching {
        if (!segment.matches(version)) return@runCatching null
        val release = File(target, version)
        val executable = File(release, tool.entryPath)
        val marker = File(release, ".agclio-source-sha256")
        if (tool == SharedTool.CODEX_ACP && listOf("lib/index.mjs", "lib/codex-version").any { path ->
                val file = File(release, path)
                !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() == 0L ||
                    file.canonicalFile != file.absoluteFile
            }) return@runCatching null
        if (!Files.isDirectory(release.toPath(), NOFOLLOW_LINKS) ||
            !Files.isRegularFile(executable.toPath(), NOFOLLOW_LINKS) ||
            (if (tool.sdkData) executable.length() == 0L else !executable.canExecute()) ||
            !Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) || marker.length() !in 64L..65L ||
            !Regex("[a-f0-9]{64}").matches(marker.readText().trim()) ||
            release.canonicalFile != release.absoluteFile ||
            executable.canonicalFile != executable.absoluteFile) null else release
    }.getOrNull()

    private fun activeVersion(target: File): String? {
        val index = File(target, "active")
        if (!Files.isRegularFile(index.toPath(), NOFOLLOW_LINKS) || index.length() !in 1L..129L) return null
        return index.readText().trim().takeIf(segment::matches)
    }

    internal fun activeRelease(root: File, tool: SharedTool): File? = runCatching {
        val target = target(root, tool.id) ?: return@runCatching null
        val version = activeVersion(target) ?: return@runCatching null
        verifiedRelease(target, tool, version)
    }.getOrNull()

    // Go components.Store validates and publishes CLI releases before activating the version.
    private fun bindCli(root: File, id: String, libc: RuntimeLibc): Mount? = runCatching {
        val target = target(root, id) ?: return@runCatching null
        val version = activeVersion(target) ?: return@runCatching null
        val release = File(target, version)
        val relative = if (id == "codex") "bin/codex" else id
        val entry = File(release, relative)
        if (!Files.isDirectory(release.toPath(), NOFOLLOW_LINKS) ||
            !Files.isRegularFile(entry.toPath(), NOFOLLOW_LINKS) || !entry.canExecute() ||
            release.canonicalFile != release.absoluteFile || entry.canonicalFile != entry.absoluteFile ||
            ':' in release.path || '\n' in release.path) return@runCatching null
        val elf = RuntimeElf.read(entry) ?: return@runCatching null
        if (elf.abi != "arm64-v8a" || (elf.interpreter != null && elf.libc != libc)) return@runCatching null
        val guest = "/opt/agclio/cli/$id"
        Mount(release.absolutePath, guest, if (id == "codex") "$guest/bin" else guest)
    }.getOrNull()

    internal fun portableCliVersion(context: Context, id: String): String? =
        bindCli(root(context), id, RuntimeLibc.GLIBC)?.let { File(it.source).name }

    internal fun hasPortableCli(context: Context, id: String): Boolean = portableCliVersion(context, id) != null

    internal fun portableCodexBinary(context: Context, libc: RuntimeLibc): File? =
        bindCli(root(context), "codex", libc)?.let { File(it.source, "bin/codex") }

    internal suspend fun installPortableCli(
        context: Context, agent: String, reuseInstalled: Boolean, onOutput: (String) -> Unit
    ): String {
        if (reuseInstalled) portableCliVersion(context, agent)?.let {
            onOutput("Reusing the app's existing compatible CLI release.")
            return it
        }
        val binary = RustLocalBridge.componentExecutable(context)
        val handle = AndroidHostRuntime.startStdio(context,
            listOf(binary.absolutePath, "component-tool", root(context).absolutePath, agent),
            redirectErrorStream = true)
        val result = collectRuntimeCommand(handle, System.nanoTime(), 3600, false, onOutput)
        val version = portableCliVersion(context, agent)
        check(result.exitCode == 0 && version != null) {
            result.output.takeLast(2048).ifBlank { "CLI installation failed" }
        }
        return version
    }

    fun version(context: Context, tool: SharedTool): String? = activeRelease(root(context), tool)?.name

    private fun releaseBytes(release: File): Long {
        var bytes = 0L
        Files.walkFileTree(release.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) bytes += attrs.size()
                return FileVisitResult.CONTINUE
            }
        })
        return bytes
    }

    /** Inventory runs off the main thread; never traverses symlinks or another component. */
    internal fun inventory(root: File, tool: SharedTool): SharedToolInventory {
        val active = activeRelease(root, tool)?.name
        val cacheBytes = runCatching {
            val store = File(checkNotNull(root.parentFile).canonicalFile, root.name)
            val cache = File(store, ".tool-work/${tool.id}")
            val work = File(store, ".tool-work")
            if (store.canonicalFile != store.absoluteFile || work.canonicalFile != work.absoluteFile ||
                cache.canonicalFile != cache.absoluteFile || !Files.isDirectory(cache.toPath(), NOFOLLOW_LINKS)) 0L
            else cache.listFiles().orEmpty().filter {
                (it.name.startsWith("archive-") || it.name.startsWith(".partial-")) &&
                    Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS)
            }.sumOf { it.length() }
        }.getOrDefault(0L)
        val directory = target(root, tool.id) ?: return SharedToolInventory(null, emptyList(), cacheBytes)
        val releases = directory.listFiles().orEmpty().mapNotNull { file ->
            verifiedRelease(directory, tool, file.name)?.let {
                runCatching { SharedToolRelease(it.name, releaseBytes(it)) }.getOrNull()
            }
        }.sortedByDescending { it.version }
        return SharedToolInventory(active, releases, cacheBytes)
    }

    suspend fun inventory(context: Context): Map<SharedTool, SharedToolInventory> = withContext(Dispatchers.IO) {
        SharedTool.entries.associateWith { tool ->
            currentCoroutineContext().ensureActive()
            inventory(root(context), tool)
        }
    }

    /**
     * Change only the active index. In-use releases are deliberately never deleted:
     * existing processes can keep their immutable binding while new launches select another version.
     */
    internal fun selectRelease(root: File, tool: SharedTool, version: String?) {
        val directory = target(root, tool.id) ?: throw IOException("Component not installed")
        val active = File(directory, "active").toPath()
        if (version == null) {
            Files.deleteIfExists(active)
            return
        }
        require(verifiedRelease(directory, tool, version) != null) { "Invalid component release" }
        val tmp = Files.createTempFile(directory.toPath(), ".active-", ".tmp")
        try {
            Files.writeString(tmp, "$version\n")
            Files.move(tmp, active, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun update(tool: SharedTool, state: SharedToolState) = synchronized(lock) {
        val previous = _states.value[tool]?.inventoryRevision ?: 0L
        val revision = if (state.running) previous else previous + 1
        _states.value = _states.value + (tool to state.copy(inventoryRevision = revision))
    }

    private fun startJob(
        tool: SharedTool, failureState: SharedToolState = SharedToolState(), operation: suspend () -> Unit
    ) {
        synchronized(lock) {
            if (jobs.containsKey(tool)) return
            update(tool, SharedToolState(running = true))
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    operation()
                } catch (cancelled: CancellationException) {
                    update(tool, SharedToolState())
                    throw cancelled
                } catch (failure: Exception) {
                    update(tool, failureState.copy(
                        message = failure.message ?: failure.javaClass.simpleName, failed = true
                    ))
                }
            }
            jobs[tool] = job
            job.invokeOnCompletion { synchronized(lock) {
                if (jobs[tool] === job) {
                    jobs.remove(tool)
                    if (_states.value[tool]?.running == true) update(tool, SharedToolState())
                }
            } }
            job.start()
        }
    }

    fun select(context: Context, tool: SharedTool, version: String?) {
        val app = context.applicationContext
        startJob(tool) {
            selectRelease(root(app), tool, version)
            update(tool, SharedToolState())
        }
    }

    suspend fun onlineVersions(context: Context, tool: SharedTool): List<String> = withContext(Dispatchers.IO) {
        require(tool.onlineVersions && supported(context))
        val app = context.applicationContext
        val binary = RustLocalBridge.componentExecutable(app)
        val handle = AndroidHostRuntime.startStdio(app,
            listOf(binary.absolutePath, "component-tool", root(app).absolutePath, tool.id, "--list-versions"),
            redirectErrorStream = true)
        val result = collectRuntimeCommand(handle, System.nanoTime(), 120, false) { }
        if (result.exitCode != 0) throw IOException(result.output.takeLast(512))
        val choices = result.output.lineSequence().filter { it.startsWith("AGCLIO_TOOL_VERSION ") }
            .map { it.substringAfter(' ').trim() }.filter { segment.matches(it) }.distinct().take(20).toList()
        if (choices.isEmpty()) throw IOException("No compatible releases")
        choices
    }

    fun install(context: Context, tool: SharedTool, acceptedSdkLicense: Boolean = false,
        requestedVersion: String? = null) {
        val app = context.applicationContext
        if (!supported(app) || (tool.sdkData && !acceptedSdkLicense)) return
        if (requestedVersion != null && (!tool.onlineVersions || !segment.matches(requestedVersion))) return
        val failureState = SharedToolState(retryInstall = true, requestedVersion = requestedVersion)
        startJob(tool, failureState) {
            val binary = RustLocalBridge.componentExecutable(app)
            val handle = AndroidHostRuntime.startStdio(app,
                listOf(binary.absolutePath, "component-tool", root(app).absolutePath, tool.id) +
                    when {
                        tool.sdkData -> listOf("--accept-android-sdk-license")
                        requestedVersion != null -> listOf("--version=$requestedVersion")
                        else -> emptyList()
                    },
                redirectErrorStream = true)
            var progress = SharedToolState(running = true)
            val result = collectRuntimeCommand(handle, System.nanoTime(), 1800, false) { line ->
                val bytes = line.takeIf { it.startsWith("AGCLIO_DOWNLOAD_BYTES ") }
                    ?.substringAfter(' ')?.toLongOrNull()
                progress = if (bytes != null) progress.copy(downloadedBytes = bytes)
                    else progress.copy(message = line.take(512))
                update(tool, progress)
            }
            val selected = version(app, tool)
            val ok = result.exitCode == 0 && selected != null &&
                (requestedVersion == null || selected == requestedVersion)
            val message = result.output.lineSequence().filterNot { it.startsWith("AGCLIO_DOWNLOAD_BYTES ") }
                .joinToString("\n").takeLast(512)
            val outcome = if (ok) SharedToolState() else failureState.copy(failed = true)
            update(tool, outcome.copy(message = message.ifBlank {
                if (ok) "" else "Component installation failed (exit ${result.exitCode})"
            }))
        }
    }

    fun clearDownloadCache(context: Context, tool: SharedTool) {
        val app = context.applicationContext
        if (!supported(app)) return
        startJob(tool) {
            val binary = RustLocalBridge.componentExecutable(app)
            val handle = AndroidHostRuntime.startStdio(app,
                listOf(binary.absolutePath, "component-tool", root(app).absolutePath, tool.id, "--clear-cache"),
                redirectErrorStream = true)
            val result = collectRuntimeCommand(handle, System.nanoTime(), 1800, false) { }
            update(tool, SharedToolState(message = result.output.takeLast(512), failed = result.exitCode != 0))
        }
    }

    fun cancel(tool: SharedTool) { synchronized(lock) { jobs[tool]?.cancel() } }

    internal data class Mount(val source: String, val guest: String, val pathEntry: String = "$guest/bin")

    /** A single launch snapshot: paths and mounts cannot disagree during an update. */
    internal data class Binding(val mounts: List<Mount>, val sdk: SharedAndroidSdk.Layout? = null,
        val privateCliPaths: List<String> = emptyList(), val privateTools: Map<SharedTool, String> = emptyMap()) {
        fun path(base: String): String = (privateCliPaths + privateTools.values.map { "$it/bin" } + mounts.map(Mount::pathEntry) + listOfNotNull(sdk?.let { "${it.guestRoot}/build-tools/36.0.0" }) + base).joinToString(":")
        fun encodedMounts(): String = (mounts + sdk?.mounts.orEmpty()).joinToString("\n") { "${it.source}:${it.guest}" }
        fun cliMount(id: String): Mount? = mounts.firstOrNull { it.guest == "/opt/agclio/cli/$id" }
        fun cliPath(id: String): String? = cliMount(id)?.let { "${it.pathEntry}/$id" }
        fun guestRoot(tool: SharedTool): String = privateTools[tool] ?: mounts.firstOrNull {
            it.guest == "/opt/agclio/tools/${tool.id}"
        }?.guest.orEmpty()
    }

    /**
     * The APP owns every release. A guest sees only its selected version via a bind,
     * not the component repository, active index or unrelated app files.
     * Do not inject glibc into musl or silently substitute writable PRoot mounts.
     */
    internal fun binding(root: File, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy): Binding {
        if (distro.libc != RuntimeLibc.GLIBC || policy != LinuxExecPolicy.DEFAULT) return Binding(emptyList())
        // Resolve each selected release once for both ordinary tools and the SDK view.
        val active = SharedTool.entries.mapNotNull { tool ->
            activeRelease(root, tool)?.let { tool to it }
        }.toMap()
        val mounts = active.filterKeys { !it.sdkData }.map { (tool, release) ->
            require(':' !in release.path && '\n' !in release.path)
            Mount(release.absolutePath, "/opt/agclio/tools/${tool.id}")
        }
        val cli = listOf("codex", "claude", "opencode", "agy").mapNotNull { id ->
            bindCli(root, id, distro.libc)
        }
        return Binding(cli + mounts, SharedAndroidSdk.layout(root, active))
    }

    internal fun binding(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy): Binding {
        if (policy == LinuxExecPolicy.KERNEL_EXEC && distro.libc == RuntimeLibc.GLIBC &&
            LinuxEnvironmentManager.installed(context, distro)) {
            val store = root(context)
            // PRoot cannot protect the shared source. Reuse a private versioned
            // projection for CLI and basic development tools; never copy SDKs
            // or large toolchains just because an ACP process starts.
            val cliPaths = listOf("opencode", "claude", "agy", "codex").mapNotNull { id ->
                val source = bindCli(store, id, distro.libc) ?: return@mapNotNull null
                runCatching {
                    if (id == "codex") {
                        ManagedCliProjection.prepareRelease(context, distro, source, id, "bin/codex") + "/bin"
                    } else {
                        ManagedCliProjection.prepare(context, distro, source, "kernel-cli", id).substringBeforeLast('/')
                    }
                }.onFailure { android.util.Log.w("SharedTools", "Private CLI projection failed: $id", it) }.getOrNull()
            }
            val selected = listOf(SharedTool.NODE, SharedTool.CODEX_ACP, SharedTool.RIPGREP,
                SharedTool.JQ, SharedTool.FD, SharedTool.NINJA)
            val projected = selected.mapNotNull { tool ->
                val release = activeRelease(store, tool) ?: return@mapNotNull null
                runCatching {
                    tool to ManagedCliProjection.prepareRelease(context, distro,
                        Mount(release.absolutePath, "/opt/agclio/tools/${tool.id}"), tool.id, tool.entryPath)
                }.onFailure { android.util.Log.w("SharedTools", "Private tool projection failed: ${tool.id}", it) }.getOrNull()
            }.toMap()
            return Binding(emptyList(), privateCliPaths = cliPaths, privateTools = projected)
        }
        return binding(root(context), distro, policy)
    }
}
