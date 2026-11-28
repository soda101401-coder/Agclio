package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The Codex sidecar starts independently of LocalServerManager and owns one runtime binding. */
object RustCodexRuntime {
    private val lock = Mutex()
    class Binding internal constructor(
        val session: RustLocalBridge.Session,
        val runtime: RuntimeEnvironment,
        val executable: String,
        val environment: Map<String, String>,
    )

    private var active: Binding? = null
    @Volatile private var enabled = false

    fun configurePreview(enabled: Boolean) {
        this.enabled = enabled
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        lock.withLock {
            val session = active
            active = null
            session?.session?.close()
            Unit
        }
    }

    suspend fun session(context: Context, restart: Boolean = false): RustLocalBridge.Session? =
        binding(context, restart)?.session

    suspend fun binding(context: Context, restart: Boolean = false): Binding? =
        withContext(Dispatchers.IO) {
            lock.withLock {
                if (!enabled || AuthPreferences.currentRemoteMode || !RustLocalBridge.packaged(context)) {
                    return@withLock null
                }
                active?.let { binding ->
                    if (binding.session.isAlive && !restart) return@withLock binding
                    active = null
                    binding.session.close()
                }
                val runtime = RuntimeEnvironments.current(context) as? RuntimeEnvironment.Owned
                    ?: return@withLock null
                if (!runtime.isInstalled || !runtime.supportsStdio) return@withLock null

                val defaults = runtime.processEnvironmentDefaults()
                val path = defaults["PATH"].orEmpty()
                val home = runtime.homePath
                val environment = mapOf("PATH" to "$path:$home/.local/bin:$home/.npm-global/bin")
                val executable = sequenceOf("codex", "$home/.codex/packages/standalone/current/bin/codex")
                    .firstNotNullOfOrNull { candidate ->
                        runCatching { runtime.resolveExecutable(candidate, home, environment) }.getOrNull()
                    } ?: return@withLock null
                val plan = runtime.plan(RuntimeLaunchRequest(
                    argv = listOf(executable, "app-server"), workingDirectory = home, environment = environment
                ))
                val codexHome = "$home/.codex"
                val hostCodexHome = when (runtime) {
                    is RuntimeEnvironment.IndependentLinux ->
                        java.io.File(LinuxEnvironmentManager.rootfs(context, runtime.distro), codexHome.removePrefix("/"))
                    is RuntimeEnvironment.Native -> java.io.File(codexHome)
                }
                val session = RustLocalBridge.startCodex(context, plan, executable, codexHome, hostCodexHome)
                Binding(session, runtime, executable, environment).also { active = it }
            }
        }
}
