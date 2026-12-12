package ai.antigem.data.local

import java.io.File

/** Map only the explicitly shared project tree, not arbitrary guest or host paths. */
internal object RuntimeProjectPaths {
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
