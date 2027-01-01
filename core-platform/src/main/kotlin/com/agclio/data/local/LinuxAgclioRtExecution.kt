package com.agclio.data.local

import android.content.Context
import java.io.File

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
            addAll(listOf("-b", "$projects:$GUEST_PROJECTS"))
            primaryStorage?.let { addAll(listOf("-b", it.binding)) }
            agentDataMounts.forEach { (hostPath, guestPath) -> addAll(listOf("-b", "$hostPath:$guestPath")) }
            if (workspace.isNotEmpty()) addAll(listOf("-b", "$workspace:/workspace"))
            browserDirectory?.let { addAll(listOf("-b", "${it.absolutePath}:${LinuxBrowserBridge.GUEST_DIR}")) }
            readOnlyMounts.forEach { addAll(listOf("-b", "${it.source}:${it.guest}:ro")) }
        }
        addAll(listOf("-w", guestCwd, "--", "/usr/bin/env", "-i"))
        addAll(guestEnv.map { (key, value) -> "$key=$value" })
        addAll(listOf("/bin/sh", "-c", "umask 022; exec \"\$@\"", "sh"))
        addAll(argv)
    }
    val hostEnvironment = AndroidHostRuntime.environment(context) + ("TMPDIR" to scratch.absolutePath)
    return LocalPtyLaunch(
        executable.absolutePath,
        context.filesDir.absolutePath,
        args.toTypedArray(),
        hostEnvironment.map { "${it.key}=${it.value}" }.toTypedArray(),
    )
}
