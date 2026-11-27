package ai.antigem.data.local

import android.content.Context
import java.io.File

enum class LinuxExecutor(val id: String, val title: String) {
    PROOT("proot", "PRoot"),
    CREST("crest", "Crest-Chroot")
}

/**
 * Optional Linux terminal environments hosted by the app's Termux runtime.
 * PRoot-Distro handles OCI download, digest verification, extraction and login.
 * These are terminal sessions, not a change to the globally selected Agent runtime.
 */
enum class LinuxTerminalRuntime(val title: String, val container: String, val image: String) {
    UBUNTU("Ubuntu 24.04 LTS", "agclio-ubuntu-24-04",
        "ubuntu:24.04@sha256:cd04f18ea6639206fcecf4c148bde909cd08098e1d0569117c2af59242059558"),
    DEBIAN("Debian 13", "agclio-debian-13",
        "debian:13-slim@sha256:65d15c0ac2dd6639a130a05ffaf36b9d60697ef8d07125d79aecaaa9871bc97b"),
    ALPINE("Alpine 3.23", "agclio-alpine-3-23",
        "alpine:3.23@sha256:5dda816445facf5f7282dc7689a333278834c74265ba25db2e2eb90509e3a9dd"),
    FEDORA("Fedora 44", "agclio-fedora-44",
        "fedora:44@sha256:4388ba9b8c96a9c1af4026220ac17ea7a577c1352cc8855409e4615b9f1843f9"),
    ROCKY("Rocky Linux 10", "agclio-rocky-10",
        "rockylinux:10@sha256:887e8d47e5c45a70fbde37c41fd9f998efbe09f91b48cc7cb017d9964a2ddbcd");

    val libc: RuntimeLibc get() = if (this == ALPINE) RuntimeLibc.MUSL else RuntimeLibc.GLIBC

    internal fun launchCommand(
        executor: LinuxExecutor = LinuxExecutor.PROOT,
        crestExecutable: String? = null,
        argv: List<String> = emptyList()
    ): String {
        val prepare = """
        export TERMUX__PREFIX="${'$'}PREFIX" TERMUX__HOME="${'$'}HOME"
        export TERMUX_APP__PACKAGE_NAME="${'$'}TERMUX_MAIN_PACKAGE_NAME"
        unset PD_DOCKER_AUTH
        export PATH="${'$'}PREFIX/bin:/system/bin"
        rootfs="${'$'}PREFIX/var/lib/proot-distro/containers/$container/rootfs"
        if [ ! -d "${'$'}rootfs" ] || [ "${executor.id}" = proot ]; then
            version="${'$'}(dpkg-query -W -f='${'$'}{Version}' proot-distro 2>/dev/null || true)"
            if ! dpkg --compare-versions "${'$'}version" ge 5.10.1; then
                printf '%s\n' 'Installing the required host PRoot-Distro support (no guest development packages)...'
                pkg install -y proot-distro
                version="${'$'}(dpkg-query -W -f='${'$'}{Version}' proot-distro 2>/dev/null || true)"
                if ! dpkg --compare-versions "${'$'}version" ge 5.10.1; then
                    printf '%s\n' 'PRoot-Distro 5.10.1 or later is required.'
                    exit 1
                fi
            fi
            pd="${'$'}PREFIX/bin/proot-distro"
            if [ ! -d "${'$'}rootfs" ]; then
                "${'$'}pd" install --name '$container' --architecture aarch64 '$image'
            fi
        fi
        """.trimIndent()
        val commandArguments = argv.joinToString(" ", transform = ::quoteShellArgument)
        val command = when (executor) {
            LinuxExecutor.PROOT -> """exec "${'$'}pd" login --isolated '$container'""" +
                if (argv.isEmpty()) "" else " -- $commandArguments"
            LinuxExecutor.CREST -> crestCommand(commandArguments.ifEmpty { "/bin/sh -l" })
        }
        val preflight = if (executor == LinuxExecutor.CREST) crestPreflight(requireNotNull(crestExecutable)) else ""
        return listOf("set -e", preflight, prepare, command).filter(String::isNotEmpty).joinToString("\n")
    }

    fun startStdio(
        context: Context,
        executor: LinuxExecutor,
        argv: List<String>,
        redirectErrorStream: Boolean = false
    ): RuntimeStdioProcess {
        require(argv.isNotEmpty() && argv.first().isNotBlank())
        val appRuntime = RuntimeEnvironments.appRuntime(context)
        val command = listOf("bash", "-c", launchCommand(executor, crestExecutable(context).absolutePath, argv))
        if (executor == LinuxExecutor.CREST) {
            return TermuxStdioBackends.startOwned(context, command, File(appRuntime.homePath), redirectErrorStream)
        }
        return appRuntime.startStdioProcess(
            argv = command,
            workingDir = appRuntime.homePath,
            redirectErrorStream = redirectErrorStream
        )
    }

    internal fun crestExecutable(context: Context) =
        File(context.applicationInfo.nativeLibraryDir, "libcrest_chroot.so")

    companion object {
        fun isExecutorPackaged(context: Context, executor: LinuxExecutor): Boolean =
            executor == LinuxExecutor.PROOT ||
                (UBUNTU.crestExecutable(context).canExecute() && RustProcessRuntime.packaged(context))
    }

    private fun crestPreflight(executable: String): String = """
        crest=${quoteShellArgument(executable)}
        if [ ! -x "${'$'}crest" ]; then
            printf '%s\n' 'Crest-Chroot executable is unavailable in this APK.' >&2
            exit 126
        fi
        if ! probe=${'$'}(env -u LD_PRELOAD -u LD_LIBRARY_PATH "${'$'}crest" --probe 2>&1); then
            printf '%s\n' "${'$'}probe" >&2
            exit 125
        fi
        if ! printf '%s\n' "${'$'}probe" | grep -q 'primary in-process tier: LIKELY VIABLE' ||
           ! printf '%s\n' "${'$'}probe" | grep -q 'filter RET_ERRNO    WORKS'; then
            printf '%s\n' 'Crest-Chroot is incompatible with the current Android process.' "${'$'}probe" >&2
            exit 125
        fi
    """.trimIndent()

    private fun crestCommand(commandArguments: String): String = """
        if [ -d "${'$'}rootfs/.l2s" ] &&
           [ -n "${'$'}(find "${'$'}rootfs/.l2s" -mindepth 1 -print -quit)" ]; then
            printf '%s\n' 'This rootfs contains PRoot hardlink metadata. Open it with PRoot.' >&2
            exit 125
        fi
        exec env -u LD_PRELOAD -u LD_LIBRARY_PATH "${'$'}crest" \
            --work-dir /root --env HOME=/root \
            --env PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
            "${'$'}rootfs" $commandArguments
    """.trimIndent()

    private fun quoteShellArgument(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
}
