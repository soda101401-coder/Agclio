package ai.antigem.ui.settings

import ai.antigem.data.local.LinuxExecutorPreference
import ai.antigem.data.local.LinuxInstallPhase

// Do not accept CLI/error output, paths, account fields, or arbitrary user-provided metadata.
internal fun formatBuildDiagnostic(
    versionName: String,
    versionCode: Int,
    sourceCommit: String,
    executor: LinuxExecutorPreference?,
    phase: LinuxInstallPhase?,
): String {
    val version = versionName.takeIf { it.matches(Regex("[A-Za-z0-9.+-]{1,40}")) } ?: "not recorded"
    val commit = sourceCommit.takeIf { it.matches(Regex("[a-f0-9]{12}")) } ?: "not recorded"
    return """Agclio $version ($versionCode)
Source baseline: $commit
Phone executor preference: ${executor?.name ?: "not recorded"}
Phone Linux install stage: ${phase?.name ?: "not recorded"}"""
}
