package ai.antigem.data.local

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Native AGY settings shared by the managed Android ACP, Hub and standalone TUI.
 * No subprocess, capability probe or secondary settings store. */
object AgyLocalSandbox {
    @Synchronized
    fun apply(context: Context, runtime: RuntimeEnvironment, profile: String? = null) {
        // Default off: Android already isolates the app. When the opt-in toggle is on,
        // respect the user's own AGY settings instead of forcing enableTerminalSandbox=true.
        if (!LocalCliSandboxPrefs.isEnabled(context, LocalCliSandboxAgent.AGY)) {
            setTerminalSandbox(context, runtime, enabled = false, profile = profile)
        }
    }

    @Synchronized
    fun disable(context: Context, runtime: RuntimeEnvironment) {
        setTerminalSandbox(context, runtime, enabled = false)
    }

    private fun setTerminalSandbox(context: Context, runtime: RuntimeEnvironment, enabled: Boolean, profile: String? = null) {
        val home = when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> {
                val owner = profile ?: AgentPersistentStorage.activeProfile(context)
                AgentPersistentStorage.ensureMigrated(context, runtime, AgentPersistentStorage.AgentScope.AGY, owner)
                AgentPersistentStorage.hostAgyHome(context, owner).canonicalFile
            }
            is RuntimeEnvironment.Termux, is RuntimeEnvironment.Native -> File(runtime.homePath).canonicalFile
            else -> return
        }
        val directory = File(home, ".gemini/antigravity-cli")
        check(directory.canonicalFile == directory && directory.canonicalFile.toPath().startsWith(home.toPath())) {
            "AGY native settings path is redirected."
        }
        val file = File(directory, "settings.json").toPath()
        val original = if (Files.exists(file, NOFOLLOW_LINKS)) {
            check(Files.isRegularFile(file, NOFOLLOW_LINKS)) { "AGY settings is not a regular file." }
            Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(128 * 1024 + 1) }
                .also { check(it.size <= 128 * 1024) { "AGY settings exceeds the supported size." } }
        } else null
        val settings = JSONObject(original?.decodeToString() ?: "{}")
        var changed = false
        if (settings.opt("enableTerminalSandbox") != enabled) {
            settings.put("enableTerminalSandbox", enabled)
            changed = true
        }
        if (!enabled) {
            // Auto mode requires the native terminal sandbox. Use standard mode only
            // when auto was configured or would be the CLI's current default.
            if (!settings.has("agentMode") || settings.optString("agentMode") == "auto") {
                settings.put("agentMode", "")
                changed = true
            }
            // With containment off, use the native review preset, not an auto-approval.
            if (settings.optString("toolPermission") == "proceed-in-sandbox") {
                settings.put("toolPermission", "request-review")
                changed = true
            }
        }
        if (!changed) return
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create AGY settings directory." }
        val temp = Files.createTempFile(directory.toPath(), ".settings-", ".json")
        try {
            Files.write(temp, (settings.toString(2) + "\n").toByteArray(Charsets.UTF_8))
            val unchanged = if (original == null) !Files.exists(file, NOFOLLOW_LINKS)
            else Files.isRegularFile(file, NOFOLLOW_LINKS) &&
                Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(original.size + 1) }.contentEquals(original)
            check(unchanged) { "AGY native settings changed during launch. Retry." }
            Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
