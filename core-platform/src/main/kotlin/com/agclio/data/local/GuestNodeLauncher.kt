package com.agclio.data.local

import android.app.ActivityManager
import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Shared host-side resolver for launching Node.js-based guest CLIs directly as
 * `[node, entry]` instead of going through `#!/bin/sh` or `#!/usr/bin/env node`
 * wrapper scripts, saving multiple `fork+exec` hops under Crest and Burrow.
 */
internal object GuestNodeLauncher {

    fun computeNodeOldSpaceMb(context: Context): Int {
        val totalBytes = runCatching {
            val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            info.totalMem
        }.getOrDefault(0L)
        if (totalBytes <= 0L) return 768
        val quarterMb = totalBytes / (1024L * 1024L) / 4L
        return ((quarterMb / 128L) * 128L).coerceIn(512L, 1536L).toInt()
    }

    fun resolveGuestNodeBinary(context: Context, runtime: RuntimeEnvironment): String? {
        val pathDirs = runtime.processEnvironmentDefaults()["PATH"]
            .orEmpty()
            .split(':')
            .filter { it.isNotBlank() }
        if (runtime is RuntimeEnvironment.IndependentLinux) {
            // The same native view supplies the PATH and the resolved physical
            // file, including the shared components bind. JVM canonicalFile
            // cannot interpret absolute guest symlinks and must not choose a
            // different system Node when the selected portable one is present.
            return nodeFromEnvironmentView(runtime.sharedToolView, pathDirs)
        }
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

    internal fun nodeFromEnvironmentView(view: SharedEnvironmentView, pathDirs: List<String>): String? {
        val node = view.tools.firstOrNull { it.toolId == SharedTool.NODE.id }?.path ?: return null
        return node.takeIf {
            pathDirs.any { dir -> "${dir.trimEnd('/')}/node" == node } &&
                view.executableHostFile(node) != null
        }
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
        val hostBinary = (runtime as? RuntimeEnvironment.IndependentLinux)?.sharedToolView
            ?.executableHostFile(binary) ?: RuntimeEnvironments.guestHostFile(context, runtime, binary) ?: return null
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

    /**
     * Rewrites the leading executable in [argv] to `[node, entry, ...]` when it points to a
     * Node.js wrapper/script; returns [argv] unchanged for native binaries or empty commands.
     */
    fun rewriteArgvForDirectNode(
        context: Context,
        runtime: RuntimeEnvironment,
        argv: List<String>,
        cliName: String? = null,
    ): List<String> {
        val head = argv.firstOrNull() ?: return argv
        val direct = resolveDirectNodeLaunch(context, runtime, head, cliName) ?: return argv
        return buildList(argv.size + 1) {
            add(direct.first)
            add(direct.second)
            for (i in 1 until argv.size) add(argv[i])
        }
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
