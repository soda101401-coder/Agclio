package com.agclio.data.local

import java.io.File

/** Map only the explicitly shared project tree, not arbitrary guest or host paths. */
internal object RuntimeProjectPaths {
    /** Shared identity is independent of the native executor's physical cwd. */
    fun identity(path: String, hostRoot: String, canonicalHostRoot: String = hostRoot): String =
        translate(path, hostRoot, toGuest = true, canonicalHostRoot = canonicalHostRoot)

    /** Translate a private explorer reference only for its exact environment/HOME owner. */
    fun guestPrivateCwd(path: String, ownerRoot: String): String? {
        if (path.split('/').contains("..") || '\u0000' in path) return null
        return if (path == ownerRoot || path.startsWith("$ownerRoot/")) "/root" + path.removePrefix(ownerRoot) else null
    }

    /** Android shell opens the physical shared directory, not its Linux mount alias. */
    fun hostTerminalDirectory(requested: String?, fallback: File, projectPath: (String) -> String,
        primaryStorage: () -> PrimaryStorageMapping?): File {
        val path = requested?.removePrefix("file://") ?: return fallback
        val target = if (RuntimePrimaryStorage.isGuestPath(path)) {
            primaryStorage()?.hostPath(path)
                ?: error("Android shared storage directory is unavailable: $path")
        } else File(projectPath(path))
        if (target.isAbsolute && target.isDirectory && target.canExecute()) return target
        if (RuntimePrimaryStorage.isGuestPath(path) || target.path != File(path).path)
            error("Android working directory is unavailable: $path")
        return fallback
    }

    fun translate(path: String, hostRoot: String, toGuest: Boolean, canonicalHostRoot: String = hostRoot): String {
        if (path.isBlank() || path.split('/').any { it == ".." }) return path
        val candidate = File(path).toPath().normalize()
        if (!candidate.isAbsolute) return path
        val sources = if (toGuest) listOf(hostRoot, canonicalHostRoot) else listOf(LinuxEnvironmentManager.GUEST_PROJECTS, canonicalHostRoot, hostRoot).distinct()
        val source = sources.map { File(it).toPath().normalize() }.firstOrNull { candidate.startsWith(it) }
            ?: return path
        val destination = File(if (toGuest) LinuxEnvironmentManager.GUEST_PROJECTS else hostRoot).toPath().normalize()
        return destination.resolve(source.relativize(candidate)).toString()
    }
}
