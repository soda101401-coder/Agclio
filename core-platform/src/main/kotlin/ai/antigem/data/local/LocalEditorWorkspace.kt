package ai.antigem.data.local

import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.security.MessageDigest

/** Bound to one registered local project (including linked worktree directories) and one runtime. */
data class LocalEditorWorkspace private constructor(val root: String, val key: String, val runtimeId: String) {
    fun relativeFile(context: Context, path: String): String? = runCatching {
        val file = File(RustPublicServices.projectPath(context, path, allowRoot = false))
        val directory = File(root).toPath()
        check(file.toPath().startsWith(directory) && OsConstants.S_ISREG(Os.lstat(file.path).st_mode))
        directory.relativize(file.toPath()).toString()
    }.getOrNull()

    fun ownsDirectory(context: Context, path: String): Boolean = runCatching {
        val directory = File(RustPublicServices.projectPath(context, path, allowRoot = false))
        directory.toPath().startsWith(File(root).toPath()) && OsConstants.S_ISDIR(Os.lstat(directory.path).st_mode)
    }.getOrDefault(false)

    fun editorPath(context: Context, relative: String): String? {
        val file = File(root, relative)
        if (relativeFile(context, file.path) != relative) return null
        return RuntimeEnvironments.appWorkspacePath(context, file.path)
    }

    companion object {
        fun capture(context: Context, registeredPath: String): LocalEditorWorkspace? = runCatching {
            if (AuthPreferences.isRemoteEndpoint()) return null
            val runtime = RuntimeEnvironments.current(context) as? RuntimeEnvironment.IndependentLinux ?: return null
            if (!runtime.isInstalled) return null
            val root = RustPublicServices.projectPath(context, registeredPath, allowRoot = false)
            val stat = Os.lstat(root)
            check(OsConstants.S_ISDIR(stat.st_mode))
            val generation = checkNotNull(LinuxMaintenanceTransaction.environmentIdentity(context, runtime.distro))
            val profile = AgentPersistentStorage.configuredProfile(context)
            val identity = listOf(runtime.id, generation, profile, root, stat.st_dev, stat.st_ino)
                .joinToString("\u0000")
            val key = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            LocalEditorWorkspace(root, key, runtime.id)
        }.getOrNull()
    }
}
