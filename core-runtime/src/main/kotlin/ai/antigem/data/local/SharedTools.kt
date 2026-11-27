package ai.antigem.data.local

import android.content.Context
import android.os.Build
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class SharedTool(val id: String, val title: String, val source: String) {
    NODE("node", "Node.js / npm", "nodejs.org"),
    GO("go", "Go", "go.dev")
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
        val target = File(root, "${tool.id}/$TARGET")
        val active = File(target, "active")
        if (!Files.isRegularFile(active.toPath(), NOFOLLOW_LINKS) || active.length() !in 1L..129L) return@runCatching null
        val version = active.readText().trim()
        if (!segment.matches(version)) return@runCatching null
        val release = File(target, version)
        val executable = File(release, "bin/${tool.id}")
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

    /** Bind a specific release, not a mutable active symlink. Never inject Linux glibc tools into musl. */
    internal fun mounts(context: Context, distro: LinuxTerminalRuntime): List<Mount> {
        if (distro == LinuxTerminalRuntime.ALPINE) return emptyList()
        return SharedTool.entries.mapNotNull { tool ->
            activeRelease(root(context), tool)?.let {
                require(':' !in it.path && '\n' !in it.path)
                Mount(it.absolutePath, "/opt/agclio/tools/${tool.id}")
            }
        }
    }
}
