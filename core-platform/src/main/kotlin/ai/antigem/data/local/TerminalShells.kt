package ai.antigem.data.local

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Only new interactive terminals use this environment-scoped preference. */
object TerminalShells {
    enum class Choice(val command: String, val title: String) {
        AUTO("", "Automatic"), BASH("bash", "Bash"), ZSH("zsh", "Zsh"),
        FISH("fish", "Fish"), SH("sh", "Sh")
    }
    data class Snapshot(val selected: Choice, val installed: Set<Choice>, val canInstall: Boolean)
    data class InstallState(val running: Boolean = false, val message: String = "", val failed: Boolean = false)
    private val _installs = MutableStateFlow<Map<String, InstallState>>(emptyMap())
    val installs = _installs.asStateFlow()

    fun supported(runtime: RuntimeEnvironment) =
        runtime is RuntimeEnvironment.Termux || runtime is RuntimeEnvironment.IndependentLinux

    // The runtime host is a separate Android process; publish atomically on disk
    // rather than rely on process-cached preferences.
    private fun preference(context: Context, runtime: RuntimeEnvironment): File {
        val name = when (runtime) {
            is RuntimeEnvironment.Termux -> "termux"
            is RuntimeEnvironment.IndependentLinux -> "linux-" + runtime.distro.container
            else -> error("Unsupported terminal environment")
        }
        return File(context.filesDir, "terminal-shells/" + name)
    }

    internal fun installedPath(runtime: RuntimeEnvironment, choice: Choice): String? {
        if (choice == Choice.AUTO) return null
        val command = choice.command
        return when (runtime) {
            is RuntimeEnvironment.Termux -> File(LocalEnvironmentManager.getBinDir(runtime.context), command)
                .takeIf { it.isFile && it.canExecute() }?.absolutePath
            is RuntimeEnvironment.IndependentLinux -> {
                val root = LinuxEnvironmentManager.rootfs(runtime.context, runtime.distro)
                listOf("/usr/bin/$command", "/bin/$command").firstOrNull { path ->
                    LinuxRootfsIdentity.resolve(root, path)?.let { it.isFile && it.canExecute() } == true
                }
            }
            else -> null
        }
    }

    private fun selected(context: Context, runtime: RuntimeEnvironment): Choice =
        runCatching { Choice.valueOf(preference(context, runtime).readText().trim()) }.getOrDefault(Choice.AUTO)

    fun snapshot(context: Context, runtime: RuntimeEnvironment): Snapshot {
        require(supported(runtime))
        return Snapshot(selected(context, runtime),
            Choice.entries.filter { installedPath(runtime, it) != null }.toSet(),
            NativeToolPackages.supportsShell(runtime))
    }

    fun select(context: Context, runtime: RuntimeEnvironment, choice: Choice) {
        require(supported(runtime) && runtime.isInstalled) { "Terminal environment unavailable" }
        require(choice == Choice.AUTO || installedPath(runtime, choice) != null) {
            "Requested Shell is not installed: " + choice.title
        }
        val file = preference(context, runtime)
        val dir = checkNotNull(file.parentFile)
        Files.createDirectories(dir.toPath())
        val stage = Files.createTempFile(dir.toPath(), ".shell-", ".tmp")
        try {
            Files.write(stage, choice.name.toByteArray(Charsets.UTF_8))
            Files.move(stage, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { Files.deleteIfExists(stage) }
    }

    internal fun selectedPath(context: Context, runtime: RuntimeEnvironment): String? {
        val choice = selected(context, runtime)
        if (choice == Choice.AUTO) return null
        return installedPath(runtime, choice)
            ?: error("Selected Shell is unavailable: " + choice.title + ". Install it or choose Automatic in terminal settings.")
    }

    private fun update(id: String, state: InstallState) = synchronized(ComponentTasks.lock) {
        _installs.value = _installs.value + (id to state)
    }

    fun install(context: Context, runtime: RuntimeEnvironment, choice: Choice): Boolean {
        if (choice !in setOf(Choice.BASH, Choice.ZSH, Choice.FISH) || !supported(runtime)) return false
        val app = context.applicationContext
        val id = runtime.id
        return ComponentTasks.start(
            id = "shell:$id", exclusiveGroup = "native-packages:$id",
            onStart = { update(id, InstallState(running = true)) },
            onComplete = { failure ->
                if (_installs.value[id]?.running == true) {
                    update(id, if (failure == null || failure is CancellationException) InstallState()
                        else InstallState(message = failure.message.orEmpty(), failed = true))
                }
            },
            operation = {
                try {
                    val result = NativeToolPackages.installShell(app, runtime, choice) { line ->
                        update(id, InstallState(running = true, message = line.takeLast(512)))
                    }
                    update(id, InstallState(message = result))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    update(id, InstallState(message = failure.message.orEmpty(), failed = true))
                }
            }
        )
    }
}
