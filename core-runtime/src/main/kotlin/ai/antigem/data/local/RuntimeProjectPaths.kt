package ai.antigem.data.local

import java.io.File

/** Map only the explicitly shared project tree, not arbitrary guest or host paths. */
internal object RuntimeProjectPaths {
    fun translate(path: String, hostRoot: String, toGuest: Boolean): String {
        val source = File(if (toGuest) hostRoot else LinuxEnvironmentManager.GUEST_PROJECTS).toPath().normalize()
        val destination = File(if (toGuest) LinuxEnvironmentManager.GUEST_PROJECTS else hostRoot).toPath().normalize()
        val candidate = File(path).toPath()
        if (!candidate.isAbsolute || candidate != candidate.normalize() || !candidate.startsWith(source)) return path
        return destination.resolve(source.relativize(candidate)).toString()
    }
}
