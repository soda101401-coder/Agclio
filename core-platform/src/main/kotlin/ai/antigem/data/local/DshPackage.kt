package ai.antigem.data.local

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal fun isRetiredDshPackage(root: File, guestPath: String): Boolean =
    LinuxRootfsIdentity.resolve(root, guestPath)?.let { isRetiredDshPackage(it) } == true

/** Check the resolved payload, not the active executor or a generic local-* version. */
internal fun isRetiredDshPackage(binary: File): Boolean {
    if (!binary.toPath().endsWith("bin/dsh")) return false
    val pkg = binary.parentFile?.parentFile ?: return false
    return (pkg.name == "package" && pkg.parentFile?.parentFile?.name == "0.3.0-rc.2-agclio-exdev1") ||
        Files.exists(pkg.toPath().resolve(".agclio-dsh-exdev-preview"), NOFOLLOW_LINKS)
}
