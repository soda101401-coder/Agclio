package ai.antigem.data.agent.paseo

import java.io.File
import java.nio.file.Files

data class PaseoLocalServiceStatus(
    val version: String? = null,
    val legacyInstalled: Boolean = false,
    val prerequisitesReady: Boolean = false,
    val installing: Boolean = false,
    val progress: String = "",
    val error: String? = null
) {
    val compatibleVersion: String get() = PaseoManagedInstallation.COMPATIBLE_VERSION
}

internal object PaseoManagedInstallation {
    const val COMPATIBLE_VERSION = "0.17.0-beta.1"
    data class Release(val version: String, val cli: File)

    fun resolve(root: File): Release? = runCatching {
        val current = File(root, "current")
        if (!Files.isSymbolicLink(current.toPath())) return null
        val release = current.canonicalFile
        val releases = File(root, "runtimes").canonicalFile
        if (release.parentFile != releases ||
            !release.name.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(-[a-zA-Z0-9][a-zA-Z0-9.-]*)?"))) return null
        val marker = File(release, ".verified-install")
        val cli = File(release, "node_modules/@getpaseo/cli/bin/paseo")
        if (!marker.isFile || !cli.isFile || !cli.canonicalPath.startsWith(release.path + File.separator)) return null
        Release(release.name, cli)
    }.getOrNull()
}
