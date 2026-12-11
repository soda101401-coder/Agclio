package ai.antigem.data.local

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Shared host-side resolver for launching Node.js-based guest CLIs directly as
 * `[node, entry]` instead of going through `#!/bin/sh` or `#!/usr/bin/env node`
 * wrapper scripts, saving multiple `fork+exec` hops under PRoot, Crest, and Burrow.
 */
internal object GuestNodeLauncher {

    fun resolveGuestNodeBinary(context: Context, runtime: RuntimeEnvironment): String? {
        val pathDirs = runtime.processEnvironmentDefaults()["PATH"]
            .orEmpty()
            .split(':')
            .filter { it.isNotBlank() }
        val candidates = (pathDirs + listOf("/usr/local/bin", "/usr/bin")).distinct()
        for (dir in candidates) {
            val guestNode = "${dir.trimEnd('/')}/node"
            val hostNode = RuntimeEnvironments.guestHostFile(context, runtime, guestNode)
            if (hostNode != null && hostNode.isFile && hostNode.canExecute()) {
                return guestNode
            }
        }
        return null
    }

    /**
     * Resolves a direct `[node, entry]` launch pair on the host filesystem when [binary]
     * is a Node.js wrapper/script. Returns `null` for native ELF binaries or unsupported
     * wrappers so callers safely fall back to executing [binary] directly.
     */
    fun resolveDirectNodeLaunch(
        context: Context,
        runtime: RuntimeEnvironment,
        binary: String,
        cliName: String? = null,
    ): Pair<String, String>? {
        val hostBinary = RuntimeEnvironments.guestHostFile(context, runtime, binary) ?: return null
        if (!hostBinary.isFile || isElfBinary(hostBinary)) return null
        val nodeGuest = resolveGuestNodeBinary(context, runtime) ?: return null

        // Case 1: self-contained SharedTools package layout (<pkg>/bin/<cli> -> <pkg>/node_modules/.bin/<cli>)
        if (!cliName.isNullOrBlank()) {
            val pkgDirGuest = binary.substringBeforeLast('/', "").substringBeforeLast('/', "")
            if (pkgDirGuest.isNotEmpty() && binary.endsWith("/bin/$cliName")) {
                val entryGuest = "$pkgDirGuest/node_modules/.bin/$cliName"
                val hostEntry = RuntimeEnvironments.guestHostFile(context, runtime, entryGuest)
                if (hostEntry != null &&
                    (hostEntry.isFile || Files.exists(hostEntry.toPath(), LinkOption.NOFOLLOW_LINKS)) &&
                    !isElfBinary(hostEntry)
                ) {
                    return nodeGuest to entryGuest
                }
            }
        }

        // Case 2: direct npm/pnpm bin script starting with `#!/usr/bin/env node`
        val firstLine = readShebangLine(hostBinary)
        if (firstLine == "#!/usr/bin/env node") {
            return nodeGuest to binary
        }
        return null
    }

    private fun isElfBinary(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val header = ByteArray(4)
            input.read(header) == 4 &&
                header[0] == 0x7f.toByte() &&
                header[1] == 'E'.code.toByte() &&
                header[2] == 'L'.code.toByte() &&
                header[3] == 'F'.code.toByte()
        }
    }.getOrDefault(false)

    private fun readShebangLine(file: File): String = runCatching {
        file.inputStream().use { input ->
            val buf = ByteArray(128)
            val count = input.read(buf)
            if (count <= 0) return@use ""
            val raw = String(buf, 0, count, Charsets.UTF_8)
            raw.lineSequence().firstOrNull().orEmpty().trim()
        }
    }.getOrDefault("")
}
