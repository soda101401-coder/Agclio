package ai.antigem.data.local

import ai.antigem.data.local.chroot.ChrootManager
import java.io.File

internal data class LocalPtyLaunch(
    val executable: String,
    val cwd: String,
    val args: Array<String>,
    val environment: Array<String>
)

internal fun RuntimeEnvironment.ptyLaunch(
    workingDirectory: String?,
    initialCommand: String?,
    execShellAfterCommand: Boolean,
    forceShell: String?,
    safeCols: Int,
    safeRows: Int,
    bridgeLog: Boolean = false
): LocalPtyLaunch = when (this) {
    is RuntimeEnvironment.Termux -> termuxPtyLaunch(
        workingDirectory, initialCommand, execShellAfterCommand, forceShell, safeCols, safeRows
    )
    is RuntimeEnvironment.Ubuntu -> {
        val filesPath = context.filesDir.absolutePath
        // Discard host paths when the caller still holds a working directory from the app filesystem.
        val cwd = workingDirectory?.takeIf { it.startsWith("/") && it != filesPath && !it.startsWith("$filesPath/") }
        val shellArgs = if (bridgeLog) {
            ChrootManager.bridgeLogArgs(context, install)
        } else {
            ChrootManager.terminalArgs(context, cwd, initialCommand, execShellAfterCommand, install = install)
        }
        LocalPtyLaunch(
            "/system/bin/sh",
            filesPath,
            shellArgs,
            arrayOf(
                "PATH=${System.getenv("PATH") ?: "/system/bin:/system/xbin"}",
                "ANDROID_ROOT=/system",
                "ANDROID_DATA=/data",
                "TERM=xterm-256color",
                "COLORTERM=truecolor",
                "LANG=C.UTF-8",
                "COLUMNS=$safeCols",
                "LINES=$safeRows"
            )
        )
    }
    else -> error("A native PTY requires an on-device runtime")
}

private fun RuntimeEnvironment.Termux.termuxPtyLaunch(
    workingDirectory: String?,
    initialCommand: String?,
    execShellAfterCommand: Boolean,
    forceShell: String?,
    safeCols: Int,
    safeRows: Int
): LocalPtyLaunch {
    val bin = LocalEnvironmentManager.getBinDir(context)
    val home = LocalEnvironmentManager.getHomeDir(context)

    LocalEnvironmentManager.ensureGlibcEnvironment(context)
    LocalEnvironmentManager.ensureClaudeWrapper(context)
    LocalEnvironmentManager.ensureTermuxApiDispatcher(context)
    TermuxBridgeAssets.ensureBundledHelpers(context)
    TermuxRelocation.ensurePackageHooks(context)

    val shellCandidates = listOf("login", "bash", "zsh", "fish", "sh").map { File(bin, it) }

    val configuredShell = forceShell?.let { name ->
        File(bin, name).takeIf(File::exists) ?: File(name).takeIf(File::exists)
    }
    val shellBinary = (configuredShell
        ?: shellCandidates.firstOrNull { it.exists() && it.canExecute() }
        ?: shellCandidates.firstOrNull(File::exists))?.absolutePath ?: "/system/bin/sh"

    val envMap = LinkedHashMap<String, String>()
    try {
        System.getenv().forEach { (k, v) ->
            if (v != null) envMap[k] = v
        }
    } catch (_: Exception) {}

    envMap.putAll(TermuxProcessEnvironment.variables(context))
    envMap["TERMUX__USER_ID"] = "0"
    envMap["SHELL"] = shellBinary
    envMap["COLUMNS"] = "$safeCols"
    envMap["LINES"] = "$safeRows"
    envMap["PS1"] = "$ "

    val envList = envMap.map { "${it.key}=${it.value}" }.toTypedArray()

    val isLoginShell = shellBinary != "/system/bin/sh"
    val processName = (if (isLoginShell) "-" else "") + File(shellBinary).name
    val requestedDirectory = workingDirectory?.let(::File)
    val cwd = requestedDirectory?.takeIf { it.isAbsolute && it.isDirectory && it.canExecute() }?.absolutePath
        ?: home.absolutePath
    val shellArgs = if (!initialCommand.isNullOrBlank()) {
        if (execShellAfterCommand) {
            arrayOf(processName, "-c", "$initialCommand; exec $shellBinary")
        } else {
            arrayOf(processName, "-c", initialCommand)
        }
    } else {
        arrayOf(processName)
    }
    return LocalPtyLaunch(shellBinary, cwd, shellArgs, envList)
}
