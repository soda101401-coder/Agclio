package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Per-launch native feedback. Never shares an ACP connection's identity. */
class AgyStatuslineLease private constructor(
    val runtime: RuntimeEnvironment,
    val executable: String,
    val settingsJson: String,
    private val lease: AgyNativeFeedbackLease,
) {
    fun hookEnvironment(): Map<String, String> = lease.environment()
    suspend fun readHooks(): List<AgyNativeFeedbackLease.HookEvent> = lease.readHooks()

    data class Snapshot(val observedAtMs: Long, val payload: JSONObject) {
        val nativeSessionId: String get() = payload.optString("conversation_id")
        fun isFresh(now: Long = System.currentTimeMillis()): Boolean =
            now - observedAtMs in 0L..30_000L
        fun text(key: String): String? = (payload.opt(key) as? String)?.takeIf { it.isNotBlank() }
        fun count(key: String): Long? = (payload.opt(key) as? Number)?.toLong()?.takeIf { it >= 0 }
        fun objectValue(key: String): JSONObject? = payload.optJSONObject(key)
    }

    suspend fun read(): Snapshot? = try {
        val envelope = lease.readStatus()
        val observed = envelope?.getLong("observed_at_ms")
        val payload = envelope?.getJSONObject("payload")
        if (observed == null || payload == null || payload.optString("conversation_id").isBlank()) null
        else Snapshot(observed, payload)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) { null }

    fun close() = lease.close()

    companion object {
        private const val MAX = 300 * 1024
        private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"

        suspend fun prepare(context: Context, binaryOverride: String?, workingDir: String?): AgyStatuslineLease? {
            val app = context.applicationContext
            if (AuthPreferences.currentRemoteMode || SshPtyEnvironment.selected(app) != null) return null
            return withContext(Dispatchers.IO) {
                var pending: AgyNativeFeedbackLease? = null
                try {
                    val runtime = RuntimeEnvironments.requireRustStdio(RuntimeEnvironments.current(app))
                    if (runtime.identity.type != RuntimeEnvironmentType.TERMUX || !runtime.supportsStdio) return@withContext null
                    val home = runtime.homePath
                    // Only the default CLI profile, with the literal settings file.
                    // Refuse symlinked configuration components and unknown rendering.
                    val settings = File(home, ".gemini/antigravity-cli/settings.json").toPath()
                    if (Files.isSymbolicLink(settings.parent) || Files.isSymbolicLink(settings.parent.parent))
                        return@withContext null
                    val original = if (Files.exists(settings, NOFOLLOW_LINKS)) {
                        if (!Files.isRegularFile(settings, NOFOLLOW_LINKS)) return@withContext null
                        val bytes = Files.newInputStream(settings, NOFOLLOW_LINKS).use { it.readNBytes(MAX + 1) }
                        if (bytes.size > MAX) return@withContext null
                        val root = JSONObject(bytes.decodeToString())
                        if (root.has("statusLine")) root.optJSONObject("statusLine") ?: return@withContext null
                        else null
                    } else if (Files.notExists(settings, NOFOLLOW_LINKS)) null else return@withContext null
                    val originalCommand = if (original != null) {
                        if (original.has("enabled") && original.opt("enabled") != true) return@withContext null
                        if (original.has("type") && original.opt("type") != "command") return@withContext null
                        (original.opt("command") as? String)?.takeIf {
                            it.isNotBlank() && it.length <= 16_384 && !it.contains("native-feedback-v1")
                        } ?: return@withContext null
                    } else null
                    val cwd = workingDir ?: home
                    val executable = runtime.resolveExecutable(binaryOverride ?: RuntimeEnvironments.resolveManagedCli(runtime, "agy") ?: "agy", cwd, emptyMap())
                    // No prompt, auth or model calls. Actual flag support must be
                    // advertised by the installed binary, not inferred from its version.
                    val help = runtime.executeArgv(listOf(executable, "--help"), timeoutSeconds = 4, workingDir = cwd)
                    if (help.exitCode != 0 || !Regex("(?m)(^|\\s)--settings(?:[=\\s]|$)").containsMatchIn(help.output)) return@withContext null
                    if (RuntimeEnvironments.current(app).id != runtime.id || AuthPreferences.currentRemoteMode) return@withContext null
                    val lease = AgyNativeFeedbackLease.open(app, runtime) ?: return@withContext null
                    pending = lease
                    val receiver = quote(lease.receiver)
                    val directory = quote(lease.directory.absolutePath)
                    val command = if (originalCommand == null) "$receiver native-feedback-v1 statusline $directory"
                    else "if [ -x $receiver ]; then exec $receiver native-feedback-v1 statusline-forward $directory " +
                        quote(originalCommand) + "; else exec sh -c " + quote(originalCommand) + "; fi"
                    // Keep the original type, padding, stack_with_default and unknown
                    // rendering options. Only this process gets the command overlay.
                    // A disabled original is never re-enabled.
                    val statusLine = original?.let { JSONObject(it.toString()) }
                        ?: JSONObject().put("type", "command").put("enabled", true).put("stack_with_default", true)
                    statusLine.put("command", command)
                    val overlay = JSONObject().put("statusLine", statusLine).toString()
                    AgyStatuslineLease(runtime, executable, overlay, lease).also { pending = null }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                } finally {
                    pending?.close()
                }
            }
        }
    }
}
