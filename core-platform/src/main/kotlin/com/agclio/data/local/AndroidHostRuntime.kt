package com.agclio.data.local

import android.content.Context
import android.os.Build
import java.io.File

/** Explicit native terminal selection; does not change the global Agent runtime. */
sealed interface HostTerminalTarget {
    data object Android : HostTerminalTarget
    data object Termux : HostTerminalTarget
    data class Linux(val distro: LinuxTerminalRuntime, val workspace: File? = null,
        val policy: LinuxExecPolicy = LinuxExecPolicy.AGCLIO_RT) : HostTerminalTarget
}

/** Android app-UID execution, without Termux initialization or inherited CLI credentials. */
object AndroidHostRuntime {
    private const val SHELL = "/system/bin/sh"

    fun available(): Boolean = File(SHELL).canExecute()

    fun rustAvailable(context: Context): Boolean = RustProcessRuntime.packaged(context)

    /** APK-owned Bionic executable for local Git checkpoints; not a guest Git/gh replacement. */
    fun nativeGitExecutable(context: Context): String? {
        val git = File(context.applicationInfo.nativeLibraryDir, "libagclio_git.so")
        if (!git.isFile || !git.canExecute()) return null
        val elf = runCatching { RuntimeElf.read(git) }.getOrNull() ?: return null
        return git.absolutePath.takeIf { elf.abi in Build.SUPPORTED_ABIS && elf.libc == RuntimeLibc.BIONIC }
    }

    internal fun environment(context: Context): Map<String, String> = buildMap {
        // Only platform paths, never provider tokens or Termux LD_PRELOAD/PREFIX.
        for (key in listOf("ANDROID_ROOT", "ANDROID_DATA", "ANDROID_RUNTIME_ROOT",
            "ANDROID_ART_ROOT", "ANDROID_TZDATA_ROOT", "ANDROID_I18N_ROOT")) {
            System.getenv(key)?.takeIf { it.startsWith("/") }?.let { put(key, it) }
        }
        put("PATH", "/system/bin:/system/xbin")
        put("HOME", context.filesDir.absolutePath)
        put("TMPDIR", context.cacheDir.absolutePath)
        put("SHELL", SHELL)
        put("TERM", "xterm-256color")
        put("COLORTERM", "truecolor")
        put("LANG", "C.UTF-8")
    }

    internal fun terminalLaunch(context: Context, requestedDirectory: String?): LocalPtyLaunch {
        check(available()) { "Android system shell unavailable" }
        val cwd = RuntimeProjectPaths.hostTerminalDirectory(requestedDirectory, context.filesDir,
            projectPath = { RuntimeEnvironments.hostProjectPath(context, it) },
            primaryStorage = { RuntimePrimaryStorage.authorized(context) })
        return LocalPtyLaunch(SHELL, cwd.absolutePath, arrayOf("sh", "-i"),
            environment(context).map { "${it.key}=${it.value}" }.toTypedArray())
    }

    internal fun resolveExecutable(name: String, cwd: File, environment: Map<String, String>): String {
        require(cwd.isAbsolute && cwd.isDirectory) { "Invalid host working directory" }
        fun resolve(directory: File, value: String): File =
            File(value).let { if (it.isAbsolute) it else File(directory, value) }
        val paths = if ('/' in name) sequenceOf(resolve(cwd, name)) else
            environment["PATH"].orEmpty().split(':').asSequence().map { resolve(resolve(cwd, it), name) }
        return paths.firstOrNull { it.isFile && it.canExecute() }?.absolutePath
            ?: throw RuntimeExecutableNotFound(name)
    }

    internal fun plan(context: Context, request: RuntimeLaunchRequest): LocalPtyLaunch {
        require(request.workspace == null) { "Android uses host paths directly" }
        val cwd = File(request.workingDirectory ?: context.filesDir.absolutePath)
        val env = environment(context) + request.environment
        val executable = resolveExecutable(request.argv.first(), cwd, env)
        RuntimeElf.read(File(executable))?.let { elf ->
            require(elf.abi in Build.SUPPORTED_ABIS &&
                (elf.interpreter == null || elf.libc == RuntimeLibc.BIONIC)) {
                "Executable requires a compatible Linux runtime: $executable"
            }
        }
        return LocalPtyLaunch(executable, cwd.absolutePath, (listOf(executable) + request.argv.drop(1)).toTypedArray(),
            env.map { "${it.key}=${it.value}" }.toTypedArray())
    }

    fun startStdio(context: Context, argv: List<String>, workingDir: String = context.filesDir.absolutePath,
        redirectErrorStream: Boolean = false): RuntimeExecutionHandle =
        RuntimeEnvironments.native(context).start(RuntimeLaunchRequest(argv, workingDir,
            redirectErrorStream = redirectErrorStream))

    internal fun startStdio(context: Context, plan: LocalPtyLaunch,
        redirectErrorStream: Boolean, recordId: String? = null, runtimeId: String? = null,
        owner: RuntimeExecutionOwner = RuntimeExecutionOwner(),
        environmentLock: File? = null, beforeLaunch: (() -> Unit)? = null): RuntimeExecutionHandle =
        RuntimeExecutions.start(recordId, runtimeId, owner) {
        RustProcessRuntime.start(context, plan.execArgv, File(plan.cwd),
            plan.envMap,
            redirectErrorStream, true, recordId, environmentLock = environmentLock, beforeLaunch = beforeLaunch)
    }
}
