package com.agclio.data.local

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
        // The per-profile native file is authoritative. Defaults are only
        // supplied when a key has never been set; managed/native rules still apply.
        if (!applyAgyNativeDefaults(settings)) return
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

internal fun applyAgyNativeDefaults(settings: JSONObject): Boolean {
    var changed = false
    if (!settings.has("enableTerminalSandbox")) {
        settings.put("enableTerminalSandbox", false)
        changed = true
    }
    if (!settings.has("allowNonWorkspaceAccess")) {
        settings.put("allowNonWorkspaceAccess", true)
        changed = true
    }
    return changed
}
