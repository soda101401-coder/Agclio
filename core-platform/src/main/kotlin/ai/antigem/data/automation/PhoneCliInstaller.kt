package ai.antigem.data.automation

import ai.antigem.data.local.LinuxGuestBin
import ai.antigem.data.local.LinuxTerminalRuntime
import android.content.Context
import android.util.Log
import java.io.File

/**
 * Installs the zero-MCP `agclio-phone` executable shim into every Linux guest PATH
 * and app bin directory once the local Android bridge binds.
 *
 * The shim delegates to the native Rust `libagclio_local_bridge.so phone ...` CLI when
 * accessible; the calling process supplies its own revocable phone credential.
 */
object PhoneCliInstaller {
    private const val TAG = "PhoneCliInstaller"
    private const val CLI_NAME = "agclio-phone"

    fun install(context: Context, port: Int) {
        if (port !in 1..65535) return
        val nativeBin = File(context.applicationInfo.nativeLibraryDir, "libagclio_local_bridge.so").absolutePath
        val url = "http://127.0.0.1:$port/api/phone/exec"
        val script = buildShimScript(url = url, nativeBridgeBin = nativeBin).toByteArray(Charsets.UTF_8)

        for (distro in LinuxTerminalRuntime.entries) {
            runCatching {
                LinuxGuestBin.install(LinuxGuestBin.directory(context, distro), CLI_NAME, script)
            }.onFailure { Log.w(TAG, "Failed to install $CLI_NAME for ${distro.name}", it) }
        }
        runCatching {
            val appBin = File(context.filesDir, "bin").apply { mkdirs() }
            LinuxGuestBin.install(appBin, CLI_NAME, script)
        }.onFailure { Log.w(TAG, "Failed to install $CLI_NAME in app bin", it) }
    }

    internal fun buildShimScript(url: String, nativeBridgeBin: String): String {
        val qUrl = singleQuote(url)
        val qBin = singleQuote(nativeBridgeBin)
        return """
            |#!/bin/sh
            |export AGCLIO_PHONE_URL=${'$'}{AGCLIO_PHONE_URL:-$qUrl}
            |if [ -n "${'$'}AGCLIO_BRIDGE_BIN" ] && [ -x "${'$'}AGCLIO_BRIDGE_BIN" ]; then
            |  exec "${'$'}AGCLIO_BRIDGE_BIN" phone "${'$'}@"
            |fi
            |if [ -x $qBin ]; then
            |  exec $qBin phone "${'$'}@"
            |fi
            |if command -v agclio-local-bridge >/dev/null 2>&1; then
            |  exec agclio-local-bridge phone "${'$'}@"
            |fi
            |echo "agclio-phone: native Rust bridge binary not found in PATH or AGCLIO_BRIDGE_BIN" >&2
            |exit 127
            |
        """.trimMargin()
    }

    private fun singleQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
