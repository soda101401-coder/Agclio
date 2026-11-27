package ai.antigem.data.local

/**
 * Optional Linux terminal environments hosted by the app's Termux runtime.
 * PRoot-Distro handles OCI download, digest verification, extraction and login.
 * These are terminal sessions, not a change to the globally selected Agent runtime.
 */
enum class LinuxTerminalRuntime(val title: String, val container: String, val image: String) {
    UBUNTU("Ubuntu 24.04 LTS", "agclio-ubuntu-24-04",
        "ubuntu:24.04@sha256:cd04f18ea6639206fcecf4c148bde909cd08098e1d0569117c2af59242059558"),
    DEBIAN("Debian 13", "agclio-debian-13",
        "debian:13-slim@sha256:65d15c0ac2dd6639a130a05ffaf36b9d60697ef8d07125d79aecaaa9871bc97b");

    // All interpolated values are fixed enum constants. No user-controlled shell fragments.
    internal fun launchCommand(): String = """
        set -e
        export TERMUX__PREFIX="${'$'}PREFIX" TERMUX__HOME="${'$'}HOME"
        export TERMUX_APP__PACKAGE_NAME="${'$'}TERMUX_MAIN_PACKAGE_NAME"
        unset PD_DOCKER_AUTH
        export PATH="${'$'}PREFIX/bin:/system/bin"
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
        rootfs="${'$'}PREFIX/var/lib/proot-distro/containers/$container/rootfs"
        if [ ! -d "${'$'}rootfs" ]; then
            "${'$'}pd" install --name '$container' --architecture aarch64 '$image'
        fi
        exec "${'$'}pd" login --isolated '$container'
    """.trimIndent()
}
