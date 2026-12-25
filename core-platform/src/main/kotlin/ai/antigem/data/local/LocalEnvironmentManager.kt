package ai.antigem.data.local

import android.content.Context
import ai.antigem.data.preferences.AuthPreferences
import java.io.File
import java.text.DecimalFormat

data class LocalCommandResult(
    val exitCode: Int,
    val output: String,
    val durationMs: Long
)

/**
 * Host-side app directory layout, device hardware inspection, and app reset utilities.
 * The legacy Termux bootstrap/rootfs installer has been retired in favor of independent Linux runtimes.
 */
object LocalEnvironmentManager {

    val GLIBC_LOADER: String =
        if (ai.antigem.data.preferences.AppBuildConfig.targetAbi == "x86_64") "ld-linux-x86-64.so.2" else "ld-linux-aarch64.so.1"

    val GLIBC_SIGSYS_SHIM: String? =
        if (ai.antigem.data.preferences.AppBuildConfig.targetAbi == "x86_64") "libantigem_sigsys.so" else null

    fun getPrefixDir(context: Context): File = File(context.filesDir, "usr")
    fun getBinDir(context: Context): File = File(getPrefixDir(context), "bin")
    fun getLibDir(context: Context): File = File(getPrefixDir(context), "lib")
    fun getTmpDir(context: Context): File = File(getPrefixDir(context), "tmp")
    fun getHomeDir(context: Context): File = File(context.filesDir, "home")
    fun getProjectsDir(context: Context): File = File(getHomeDir(context), "projects")

    fun localProjectsBrowsePath(context: Context): String? {
        if (AuthPreferences.currentRemoteMode) return null
        val selected = RuntimeEnvironments.current(context)
        if (selected.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX) return selected.projectsPath
        return getProjectsDir(context).takeIf { it.isDirectory }?.absolutePath
    }

    fun isInstalled(context: Context): Boolean = RuntimeEnvironments.current(context).isInstalled

    /** Explicit installation of the pinned, terminal-only Termux archive. */
    fun isTermuxInstalled(context: Context): Boolean = FixedTermuxArchive.installed(context)

    fun getBootstrapArch(): String =
        if (ai.antigem.data.preferences.AppBuildConfig.targetAbi == "x86_64") "x86_64" else "aarch64"

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt().coerceAtMost(units.lastIndex)
        return DecimalFormat("#,##0.#").format(bytes / Math.pow(1024.0, digitGroups.toDouble())) + " " + units[digitGroups]
    }

}
