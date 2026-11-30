package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.system.Os
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Per-launch native feedback. Never shares an ACP connection's identity. */
class AgyStatuslineLease private constructor(
    val runtime: RuntimeEnvironment,
    val executable: String,
    val settingsJson: String,
    private val directory: File,
) {
    private val closed = AtomicBoolean(false)

    data class Snapshot(val observedAtMs: Long, val payload: JSONObject) {
        val nativeSessionId: String get() = payload.optString("conversation_id")
        fun isFresh(now: Long = System.currentTimeMillis()): Boolean =
            now - observedAtMs in 0L..30_000L
        fun text(key: String): String? = (payload.opt(key) as? String)?.takeIf { it.isNotBlank() }
        fun count(key: String): Long? = (payload.opt(key) as? Number)?.toLong()?.takeIf { it >= 0 }
        fun objectValue(key: String): JSONObject? = payload.optJSONObject(key)
    }

    suspend fun read(): Snapshot? = withContext(Dispatchers.IO) {
        if (closed.get()) return@withContext null
        try {
            val file = File(directory, "statusline.json").toPath()
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return@withContext null
            val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX + 1) }
            if (bytes.size > MAX || closed.get()) return@withContext null
            val envelope = JSONObject(bytes.decodeToString())
            val observed = envelope.getLong("observed_at_ms")
            val payload = envelope.getJSONObject("payload")
            if (payload.optString("conversation_id").isBlank()) null else Snapshot(observed, payload)
        } catch (_: Exception) { null }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Only files in this app-created, launch-specific directory. No user config
        // was modified, so disabling/restoring means simply ending this lease.
        directory.listFiles()?.forEach { child ->
            if (child.name == "statusline.json" || child.name == "status.lock" || child.name.startsWith(".feedback-")) {
                child.delete()
            }
        }
        directory.delete()
    }

    companion object {
        private const val MAX = 300 * 1024
        private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"

        suspend fun prepare(context: Context, binaryOverride: String?, workingDir: String?): AgyStatuslineLease? {
            val app = context.applicationContext
            if (AuthPreferences.currentRemoteMode || SshPtyEnvironment.selected(app) != null) return null
            return withContext(Dispatchers.IO) {
                var directory: File? = null
                try {
                    val runtime = RuntimeEnvironments.requireRustStdio(RuntimeEnvironments.current(app))
                    if (runtime.identity.type != RuntimeEnvironmentType.TERMUX || !runtime.supportsStdio) return@withContext null
                    val kernel = RustProcessRuntime.executable(app)?.takeIf(File::canExecute) ?: return@withContext null
                    val home = runtime.homePath
                    // Fail closed on unfamiliar config; do not displace even a disabled
                    // user statusline. Existing user commands remain entirely untouched.
                    val settings = File(home, ".gemini/antigravity-cli/settings.json").toPath()
                    if (Files.exists(settings, NOFOLLOW_LINKS)) {
                        if (!Files.isRegularFile(settings, NOFOLLOW_LINKS)) return@withContext null
                        val bytes = Files.newInputStream(settings, NOFOLLOW_LINKS).use { it.readNBytes(MAX + 1) }
                        if (bytes.size > MAX || JSONObject(bytes.decodeToString()).has("statusLine")) return@withContext null
                    } else if (!Files.notExists(settings, NOFOLLOW_LINKS)) return@withContext null
                    val cwd = workingDir ?: home
                    val executable = runtime.resolveExecutable(binaryOverride ?: "agy", cwd, emptyMap())
                    // No prompt, auth or model calls. Actual flag support must be
                    // advertised by the installed binary, not inferred from its version.
                    val help = runtime.executeArgv(listOf(executable, "--help"), timeoutSeconds = 4, workingDir = cwd)
                    if (help.exitCode != 0 || !Regex("(?m)(^|\\s)--settings(?:[=\\s]|$)").containsMatchIn(help.output)) return@withContext null
                    if (RuntimeEnvironments.current(app).id != runtime.id || AuthPreferences.currentRemoteMode) return@withContext null
                    val created = File(app.cacheDir, "agy-feedback-" + UUID.randomUUID())
                    Os.mkdir(created.absolutePath, 448)
                    directory = created
                    val command = quote(kernel.absolutePath) + " native-feedback-v1 statusline " + quote(created.absolutePath)
                    val overlay = JSONObject().put("statusLine", JSONObject()
                        .put("type", "command").put("command", command)
                        .put("enabled", true).put("stack_with_default", true)).toString()
                    AgyStatuslineLease(runtime, executable, overlay, created).also { directory = null }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                } finally {
                    directory?.delete()
                }
            }
        }
    }
}
