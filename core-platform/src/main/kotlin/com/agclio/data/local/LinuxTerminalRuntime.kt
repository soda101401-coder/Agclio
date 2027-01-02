package com.agclio.data.local

import android.content.Context
import java.io.File

enum class LinuxExecutor(val id: String, val title: String) {
    AGCLIO_RT("agclio_rt", "Agclio-RT"),
    CREST("crest", "Crest-Chroot"),
    BURROW("burrow", "Burrow"),
    ROOT("root", "Root")
}

/**
 * Pinned independent Linux images. Legacy Termux PRoot-Distro containers are
 * retained for access to existing user data, never created by a new terminal.
 */
enum class LinuxTerminalRuntime(val title: String, val container: String, val image: String) {
    UBUNTU("Ubuntu 26.04 LTS", "agclio-ubuntu-26-04",
        "ubuntu:26.04@sha256:a8417def3fc37c2d8cf513fe69ef871d415a45a27847779fae461c5047710edd"),
    DEBIAN("Debian 13", "agclio-debian-13",
        "debian:13-slim@sha256:65d15c0ac2dd6639a130a05ffaf36b9d60697ef8d07125d79aecaaa9871bc97b"),
    ALPINE("Alpine 3.23", "agclio-alpine-3-23",
        "alpine:3.23@sha256:5dda816445facf5f7282dc7689a333278834c74265ba25db2e2eb90509e3a9dd"),
    FEDORA("Fedora 44", "agclio-fedora-44",
        "fedora:44@sha256:4388ba9b8c96a9c1af4026220ac17ea7a577c1352cc8855409e4615b9f1843f9"),
    ROCKY("Rocky Linux 10", "agclio-rocky-10",
        "rockylinux:10@sha256:887e8d47e5c45a70fbde37c41fd9f998efbe09f91b48cc7cb017d9964a2ddbcd");

    val libc: RuntimeLibc get() = if (this == ALPINE) RuntimeLibc.MUSL else RuntimeLibc.GLIBC

    fun legacyInstalled(context: Context): Boolean =
        File(LocalEnvironmentManager.getPrefixDir(context), "var/lib/proot-distro/containers/$container/rootfs").isDirectory

    /** Retired Termux containers remain on disk, but cannot launch a legacy executor. */
    internal fun launchCommand(
        executor: LinuxExecutor = LinuxExecutor.CREST,
        crestExecutable: String? = null,
        argv: List<String> = emptyList()
    ): String = error("Legacy Linux execution is retired. Existing files have not been changed")

    fun startStdio(
        context: Context,
        executor: LinuxExecutor,
        argv: List<String>,
        redirectErrorStream: Boolean = false
    ): RuntimeStdioProcess = error("Legacy Linux execution is retired. Existing files have not been changed")

    companion object {
        private val packagedCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

        /** APK payload only, not rootfs readiness or supervisor health. */
        fun isExecutorPackaged(context: Context, executor: LinuxExecutor): Boolean {
            if (executor == LinuxExecutor.CREST || executor == LinuxExecutor.BURROW) return false
            val dir = context.applicationInfo.nativeLibraryDir
            val cacheKey = if (dir != null) "$dir:${executor.name}" else null
            if (cacheKey != null) {
                packagedCache[cacheKey]?.let { return it }
            }
            val result = LinuxEnvironmentManager.executorFiles(context, executor).let { files ->
                files.all { it.isFile && it.canRead() && it.length() > 0 } &&
                    files.first().canExecute()
            }
            if (cacheKey != null) {
                packagedCache[cacheKey] = result
            }
            return result
        }

        fun isLegacyExecutorAvailable(context: Context, executor: LinuxExecutor): Boolean =
            LocalEnvironmentManager.isTermuxInstalled(context) && when (executor) {
                LinuxExecutor.CREST -> false
                LinuxExecutor.AGCLIO_RT -> false
                LinuxExecutor.BURROW -> false
                LinuxExecutor.ROOT -> false
            }
    }


}

internal fun quoteShellArgument(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
