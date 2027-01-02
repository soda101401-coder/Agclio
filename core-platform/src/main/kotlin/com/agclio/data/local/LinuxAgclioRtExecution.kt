package com.agclio.data.local

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

internal fun LinuxEnvironmentManager.agclioRtPlan(
    context: Context,
    root: File,
    argv: List<String>,
    workspace: String,
    projects: String,
    guestCwd: String,
    guestEnv: Map<String, String>,
    isolatedProbe: Boolean = false,
    browserDirectory: File? = null,
    agentDataMounts: List<Pair<String, String>> = emptyList(),
    readOnlyMounts: List<SharedTools.Mount> = emptyList(),
    primaryStorage: PrimaryStorageMapping? = null,
): LocalPtyLaunch {
    val executable = executorFiles(context, LinuxExecutor.AGCLIO_RT).first()
    require(executable.isFile && executable.canExecute()) {
        "This command requires the packaged Agclio-RT backend"
    }
    val scratch = LinuxSystemBindings.executorScratch(context.cacheDir, requireNotNull(root.parentFile).name)
    val args = buildList {
        addAll(listOf("agclio-rt", "-r", root.absolutePath, "-u"))
        LinuxSystemBindings.deviceBinds(File("/dev")).forEach { addAll(listOf("-b", it)) }
        addAll(listOf("-b", "/proc"))
        if (!isolatedProbe) {
            val directoryBinds = buildList {
                add(projects to GUEST_PROJECTS)
                primaryStorage?.let {
                    val colon = it.binding.indexOf(':')
                    if (colon > 0 && colon + 1 < it.binding.length) {
                        add(it.binding.substring(0, colon) to it.binding.substring(colon + 1))
                    }
                }
                addAll(agentDataMounts)
                if (workspace.isNotEmpty()) add(workspace to "/workspace")
                browserDirectory?.let { add(it.absolutePath to LinuxBrowserBridge.GUEST_DIR) }
                readOnlyMounts.forEach { add(it.source to it.guest) }
            }
            ensureAgclioRtBindMountpoints(root, directoryBinds)
            addAll(listOf("-b", "$projects:$GUEST_PROJECTS"))
            primaryStorage?.let { addAll(listOf("-b", it.binding)) }
            agentDataMounts.forEach { (hostPath, guestPath) -> addAll(listOf("-b", "$hostPath:$guestPath")) }
            if (workspace.isNotEmpty()) addAll(listOf("-b", "$workspace:/workspace"))
            browserDirectory?.let { addAll(listOf("-b", "${it.absolutePath}:${LinuxBrowserBridge.GUEST_DIR}")) }
            readOnlyMounts.forEach { addAll(listOf("-b", "${it.source}:${it.guest}:ro")) }
        }
        appendAgclioRtGuestCommand(guestCwd, guestEnv, argv)
    }
    val hostEnvironment = AndroidHostRuntime.environment(context) + ("TMPDIR" to scratch.absolutePath)
    return LocalPtyLaunch(
        executable.absolutePath,
        context.filesDir.absolutePath,
        args.toTypedArray(),
        hostEnvironment.map { "${it.key}=${it.value}" }.toTypedArray(),
    )
}

// The freestanding RT passes this isolated vector directly to its first guest
// image. Keep the original guest shell's PATH, umask and exec/script semantics.
internal fun MutableList<String>.appendAgclioRtGuestCommand(
    guestCwd: String, guestEnv: Map<String, String>, argv: List<String>,
) {
    addAll(listOf("-w", guestCwd, "--guest-env"))
    guestEnv.forEach { (key, value) -> add("$key=$value") }
    addAll(listOf("--", "/bin/sh", "-c", "umask 022; exec \"\$@\"", "sh"))
    addAll(argv)
}

internal fun ensureAgclioRtBindMountpoints(root: File, mounts: List<Pair<String, String>>) {
    if (!root.isDirectory) return
    val rootPath = root.toPath().normalize()
    for ((hostPath, guestPath) in mounts) {
        if (hostPath.isEmpty() || !File(hostPath).isDirectory) continue
        if (!guestPath.startsWith("/") || guestPath == "/" ||
            guestPath == "/dev" || guestPath.startsWith("/dev/") ||
            guestPath == "/proc" || guestPath.startsWith("/proc/") ||
            guestPath == "/sys" || guestPath.startsWith("/sys/")
        ) continue
        var current = rootPath
        for (segment in guestPath.split('/')) {
            if (segment.isEmpty() || segment == "." || segment == "..") continue
            val next = current.resolve(segment).normalize()
            if (!next.startsWith(rootPath)) break
            if (Files.notExists(next, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.createDirectory(next)
                } catch (_: Exception) {
                    break
                }
            } else if (!Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS)) {
                break
            }
            current = next
        }
    }
}
