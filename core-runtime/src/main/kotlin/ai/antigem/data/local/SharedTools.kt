package ai.antigem.data.local

import android.content.Context
import android.os.Build
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class SharedTool(val id: String, val title: String, val source: String, val executable: String = id) {
    NODE("node", "Node.js / npm", "nodejs.org"),
    PYTHON("python", "Python 3.12 / pip", "Astral python-build-standalone", "python3.12"),
    BUN("bun", "Bun", "oven-sh/bun"),
    GO("go", "Go", "go.dev"),
    RUST("rust", "Rust / Cargo", "static.rust-lang.org", "rustc"),
    JAVA("java", "Java 21 / JDK", "Eclipse Adoptium"),
    GIT("git", "Git / Git LFS", "GitHub Desktop · Dugite"),
    RIPGREP("rg", "ripgrep", "BurntSushi/ripgrep"),
    JQ("jq", "jq", "jqlang/jq"),
    FD("fd", "fd", "sharkdp/fd"),
    UV("uv", "uv / uvx", "astral-sh/uv"),
    CMAKE("cmake", "CMake", "Kitware/CMake"),
    NINJA("ninja", "Ninja", "ninja-build/ninja"),
    GRADLE("gradle", "Gradle", "Gradle"),
    ANDROID_BUILD_TOOLS("android-build-tools", "Android ARM64 build-tools", "Commit451 · AOSP rebuild", "aapt2")
}

data class SharedToolState(val running: Boolean = false, val message: String = "", val failed: Boolean = false)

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
        Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" && AndroidHostRuntime.rustAvailable(context)

    internal fun activeRelease(root: File, tool: SharedTool): File? = runCatching {
        // Android may expose filesDir through /data/data or /data/user/0.
        // Canonicalize the app-owned parent once; reject redirects within the store.
        val store = File(checkNotNull(root.parentFile).canonicalFile, root.name)
        if (!Files.isDirectory(store.toPath(), NOFOLLOW_LINKS)) return@runCatching null
        val target = File(store, "${tool.id}/$TARGET")
        if (target.canonicalFile != target.absoluteFile) return@runCatching null
        val active = File(target, "active")
        if (!Files.isRegularFile(active.toPath(), NOFOLLOW_LINKS) || active.length() !in 1L..129L) return@runCatching null
        val version = active.readText().trim()
        if (!segment.matches(version)) return@runCatching null
        val release = File(target, version)
        val executable = File(release, "bin/${tool.executable}")
        val marker = File(release, ".agclio-source-sha256")
        if (!Files.isDirectory(release.toPath(), NOFOLLOW_LINKS) ||
            !Files.isRegularFile(executable.toPath(), NOFOLLOW_LINKS) || !executable.canExecute() ||
            !Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) || marker.length() !in 64L..65L ||
            !Regex("[a-f0-9]{64}").matches(marker.readText().trim()) ||
            release.canonicalFile != release.absoluteFile ||
            executable.canonicalFile != executable.absoluteFile) null else release
    }.getOrNull()

    fun version(context: Context, tool: SharedTool): String? = activeRelease(root(context), tool)?.name

    private fun update(tool: SharedTool, state: SharedToolState) = synchronized(lock) {
        _states.value = _states.value + (tool to state)
    }

    fun install(context: Context, tool: SharedTool) {
        val app = context.applicationContext
        synchronized(lock) {
            if (jobs.containsKey(tool)) return
            if (!supported(app)) { update(tool, SharedToolState(message = "ARM64 / Rust required", failed = true)); return }
            update(tool, SharedToolState(running = true))
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val binary = TermuxBridgeAssets.componentCommandBinary(app)
                    val handle = AndroidHostRuntime.startStdio(app,
                        listOf(binary.absolutePath, "component-tool", root(app).absolutePath, tool.id),
                        redirectErrorStream = true)
                    val result = collectRuntimeCommand(handle, System.nanoTime(), 1800, false) {
                        update(tool, SharedToolState(true, it.take(512)))
                    }
                    val ok = result.exitCode == 0 && version(app, tool) != null
                    update(tool, SharedToolState(message = result.output.takeLast(512), failed = !ok))
                } catch (cancelled: CancellationException) {
                    update(tool, SharedToolState())
                    throw cancelled
                } catch (failure: Exception) {
                    update(tool, SharedToolState(message = failure.message.orEmpty(), failed = true))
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

    fun cancel(tool: SharedTool) { synchronized(lock) { jobs[tool]?.cancel() } }

    internal data class Mount(val source: String, val guest: String)

    /** A single launch snapshot: paths and mounts cannot disagree during an update. */
    internal data class Binding(val mounts: List<Mount>) {
        fun path(base: String): String = (mounts.map { "${it.guest}/bin" } + base).joinToString(":")
        fun encodedMounts(): String = mounts.joinToString("\n") { "${it.source}:${it.guest}" }
        fun guestRoot(tool: SharedTool): String = mounts.firstOrNull {
            it.guest == "/opt/agclio/tools/${tool.id}"
        }?.guest.orEmpty()
    }

    /**
     * The APP owns every release. A guest sees only its selected version via a bind,
     * not the component repository, active index or unrelated app files.
     * Do not inject glibc into musl or silently substitute writable PRoot mounts.
     */
    internal fun binding(root: File, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy): Binding {
        if (distro == LinuxTerminalRuntime.ALPINE || policy != LinuxExecPolicy.DEFAULT) return Binding(emptyList())
        return Binding(SharedTool.entries.mapNotNull { tool ->
            activeRelease(root, tool)?.let {
                require(':' !in it.path && '\n' !in it.path)
                Mount(it.absolutePath, "/opt/agclio/tools/${tool.id}")
            }
        })
    }

    internal fun binding(context: Context, distro: LinuxTerminalRuntime, policy: LinuxExecPolicy): Binding =
        binding(root(context), distro, policy)
}
