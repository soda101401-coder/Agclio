package ai.antigem.data.local

import android.content.Context
import android.os.Build
import ai.antigem.data.preferences.AuthPreferences
import java.io.File
import java.text.DecimalFormat

data class LocalCommandResult(
    val exitCode: Int,
    val output: String,
    val durationMs: Long
)

data class DeviceHardwareInfo(
    val arch: String,
    val vaBits: Int?, // 39, 48, or null if unknown (N/A)
    val hasAtomics: Boolean?, // true, false, or null if unknown (N/A)
    val supportedAbis: List<String>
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

    fun getDeviceHardwareInfo(): DeviceHardwareInfo {
        val arch = Build.SUPPORTED_64_BIT_ABIS.firstOrNull()?.let { abi ->
            if (abi.contains("x86_64")) "x86_64" else "aarch64"
        } ?: getBootstrapArch()
        val abis = Build.SUPPORTED_ABIS?.toList() ?: emptyList()

        var vaBits: Int? = null
        try {
            val mapsFile = File("/proc/self/maps")
            if (mapsFile.exists() && mapsFile.canRead()) {
                var maxAddress = 0L
                var foundAny = false
                mapsFile.forEachLine { line ->
                    val endAddr = line.substringBefore(' ').substringAfter('-').toLongOrNull(16)
                    if (endAddr != null) {
                        foundAny = true
                        if (endAddr > maxAddress) maxAddress = endAddr
                    }
                }
                if (foundAny && maxAddress > 0) {
                    vaBits = if (maxAddress > (1L shl 39)) 48 else 39
                }
            }
        } catch (_: Exception) {
            vaBits = null
        }

        var hasAtomics: Boolean? = null
        try {
            val cpuinfo = File("/proc/cpuinfo")
            if (cpuinfo.exists() && cpuinfo.canRead()) {
                val content = cpuinfo.readText()
                if (content.isNotBlank()) {
                    hasAtomics = content.contains("atomics", ignoreCase = true)
                }
            }
        } catch (_: Exception) {
            hasAtomics = null
        }

        return DeviceHardwareInfo(
            arch = arch,
            vaBits = vaBits,
            hasAtomics = hasAtomics,
            supportedAbis = abis
        )
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt().coerceAtMost(units.lastIndex)
        return DecimalFormat("#,##0.#").format(bytes / Math.pow(1024.0, digitGroups.toDouble())) + " " + units[digitGroups]
    }

}
