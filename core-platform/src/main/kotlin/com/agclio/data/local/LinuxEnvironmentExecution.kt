package com.agclio.data.local

import android.content.Context
import android.os.Build
import android.system.Os
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.map

internal fun buildCrestLaunchArgs(
    executablePath: String,
    rootPath: String,
    mode: LinuxExecutorMode,
    cwd: String,
    environment: Map<String, String>,
    binds: List<String>,
    argv: List<String>,
    useRewrite: Boolean = LinuxCompatibility.CREST_REWRITE_DEFAULT_ENABLED,
): List<String> = buildList {
    add(executablePath)
    // Virtual guest root, not Android root privileges.
    add("--fake-id=0:0")
    add("--link2symlink")
    add("--shared-proc")
    if (mode == LinuxExecutorMode.CREST_FILE_BACKED) add("--file-backed")
    // AoT svc #0 rewrite (-R) is disabled by default: Xiaomi 17 Pro real-device
    // retesting reproduced 5/5 Go SIGSEGV crashes (exit 139) and exec/cold-start regressions.
    if (mode == LinuxExecutorMode.CREST_NORMAL && useRewrite) add("-R")
    addAll(listOf("--work-dir", cwd))
    environment.forEach { (key, value) -> addAll(listOf("--env", "$key=$value")) }
    binds.forEach { addAll(listOf("--bind", it)) }
    add(rootPath)
    addAll(argv)
}

internal fun LinuxEnvironmentManager.canExecutePreferenceImpl(context: Context, preference: LinuxExecutorPreference): Boolean = when (preference) {
    LinuxExecutorPreference.AUTO -> canExecute(context, LinuxExecPolicy.AGCLIO_RT)
    LinuxExecutorPreference.AGCLIO_RT -> canExecute(context, LinuxExecPolicy.AGCLIO_RT)
    LinuxExecutorPreference.CREST -> canExecute(context, LinuxExecPolicy.DEFAULT)
    LinuxExecutorPreference.BURROW -> canExecute(context, LinuxExecPolicy.BURROW)
    LinuxExecutorPreference.ROOT -> canExecute(context, LinuxExecPolicy.ROOT)
}

internal fun LinuxEnvironmentManager.canSelectExecutorImpl(context: Context, distro: LinuxTerminalRuntime, preference: LinuxExecutorPreference): Boolean {
    if (!canExecute(context, preference)) return false
    if (!installed(context, distro)) return true
    val root = rootfs(context, distro)
    val owner = LinuxSystemBindings.executorOwner(root)
    val metadata = LinuxSystemBindings.hardlinkMetadata(root) { owner }.name
    return LinuxExecutorSelector.settingsFormatAvailable(metadata, owner, preference)
}

internal fun LinuxEnvironmentManager.requiresHardlinkMigrationImpl(context: Context, distro: LinuxTerminalRuntime, preference: LinuxExecutorPreference): Boolean {
    if (!canExecute(context, preference) || !installed(context, distro)) return false
    val metadata = LinuxSystemBindings.hardlinkMetadata(rootfs(context, distro))
    return LinuxExecutorSelector.settingsFormatRequiresMigration(metadata.name, preference)
}

internal fun LinuxEnvironmentManager.canLaunchExecutor(context: Context, distro: LinuxTerminalRuntime, preference: LinuxExecutorPreference): Boolean {
    val root = rootfs(context, distro)
    val metadata = LinuxSystemBindings.hardlinkMetadata(root).name
    val owner = runCatching { LinuxSystemBindings.executorOwner(root) }.getOrNull()
    return LinuxExecutorSelector.candidates(preference, owner, metadata).any { executor ->
            LinuxExecutorSelector.acceptsLaunch(metadata, owner, executor) &&
            canExecute(context, LinuxExecutorSelector.policy(executor))
    }
}

private fun LinuxEnvironmentManager.claimExecutorFormat(context: Context, distro: LinuxTerminalRuntime, root: File, executor: LinuxExecutor) {
    val metadata = LinuxSystemBindings.hardlinkMetadata(root).name
    val crestStoreReady = executor != LinuxExecutor.CREST ||
        !Files.notExists(File(root, ".l2s").toPath(), NOFOLLOW_LINKS)
    if (LinuxSystemBindings.executorOwner(root) == executor.name && crestStoreReady) {
        require(LinuxExecutorSelector.acceptsFormat(metadata, executor.name, executor)) { "Unsupported Linux hardlink format" }
        return
    }
    LinuxPreparationGate.withLock(context, distro) {
        val owner = LinuxSystemBindings.executorOwner(root)
        require(LinuxExecutorSelector.acceptsLaunch(LinuxSystemBindings.hardlinkMetadata(root).name, owner, executor)) {
            "Linux filesystem is bound to another executor; change it in settings while idle"
        }
        if (owner == null) LinuxSystemBindings.writeExecutorOwner(root, executor)
        if (executor == LinuxExecutor.CREST) LinuxSystemBindings.ensureL2sStore(root)
    }
}

internal fun LinuxEnvironmentManager.sharedProjects(context: Context): String {
    val expected = File(context.filesDir.canonicalFile, "home/projects")
    require(expected.canonicalFile == expected) { "App project directory must not be redirected" }
    if (!expected.isDirectory && !expected.mkdirs()) throw IOException("Cannot prepare app projects")
    require(expected.canonicalFile == expected && expected.canExecute() &&
        ':' !in expected.path && '\n' !in expected.path) { "App project directory cannot be mapped" }
    return expected.absolutePath
}

// Crest bootstraps its first program with an ELF-only loader. The guest shell's
// exec uses Crest's shebang-aware path, retaining argv, stdin and exit status.
internal fun LinuxEnvironmentManager.guestArgv(argv: List<String>): List<String> =
    if (argv.first() == "/bin/sh") argv
    else listOf("/bin/sh", "-c", "exec \"${'$'}@\"", "sh") + argv

// Shared Node.js and Python are mounted read-only under Crest (or live in
// versioned portable directories). Redirect global/user installs into the
// writable home prefixes already on GUEST_PATH without setting PIP_USER=1,
// which would break pip inside Python virtualenvs.
internal fun LinuxEnvironmentManager.sharedToolUserEnv(tools: SharedTools.Binding, guestHome: String = "/root"): Map<String, String> = buildMap {
    if (tools.guestRoot(SharedTool.NODE).isNotEmpty()) {
        put("NPM_CONFIG_PREFIX", "$guestHome/.npm-global")
    }
    if (tools.guestRoot(SharedTool.PYTHON).isNotEmpty()) {
        put("PYTHONUSERBASE", "$guestHome/.local")
    }
}

internal fun LinuxEnvironmentManager.resolveGuestExecutable(
    runtime: RuntimeEnvironment, name: String, cwd: String, overrides: Map<String, String>
): String {
    require(name.isNotBlank() && !name.startsWith("-"))
    val handle = runtime.start(RuntimeLaunchRequest(
        listOf("/bin/sh", "-c", "command -v \"${'$'}1\" || { echo agclio-executable-not-found; exit 127; }", "sh", name), cwd, overrides))
    val process = handle.process
    try {
        process.outputStream.close()
        val completed = process.waitFor(15, TimeUnit.SECONDS)
        if (completed && process.exitValue() == 0) {
            val result = process.inputStream.readNBytes(4096).decodeToString().trim()
            if ('\n' !in result) {
                if (result.startsWith("/")) return result
                if ('/' in result) return "$cwd/$result"
            }
        }
        if (completed && process.exitValue() == 127 &&
            process.inputStream.available() > 0 &&
            process.inputStream.readNBytes(minOf(process.inputStream.available(), 64)).decodeToString().trim() ==
                "agclio-executable-not-found") throw RuntimeExecutableNotFound(name)
        val observation = if (completed) {
            // Do not wait for EOF from descendants that may still hold the pipe.
            val stderr = process.errorStream.let { it.readNBytes(minOf(it.available(), 4096)) }.decodeToString()
            LinuxCompatibility.ProbeObservation(stderr, process.exitValue()).detail()
        } else "timeout; no exit status"
        throw IOException("Guest executable lookup failed: $name ($observation)")
    } finally {
        try {
            if (process.isAlive) handle.terminateTree()
        } finally {
            process.inputStream.close()
            process.errorStream.close()
        }
    }
}

internal fun LinuxEnvironmentManager.resolveGuestExecutables(
    runtime: RuntimeEnvironment,
    names: Collection<String>,
    cwd: String,
    overrides: Map<String, String>,
): Map<String, String> {
    val valid = names.asSequence()
        .filter { it.isNotBlank() && !it.startsWith("-") && '\n' !in it && '\r' !in it && '\t' !in it }
        .distinct()
        .toList()
    if (valid.isEmpty()) return emptyMap()
    if (valid.size == 1) {
        val single = valid.single()
        return runCatching { resolveGuestExecutable(runtime, single, cwd, overrides) }
            .getOrNull()
            ?.let { mapOf(single to it) }
            .orEmpty()
    }
    val script = "for n in \"${'$'}@\"; do " +
        "p=${'$'}(command -v \"${'$'}n\" 2>/dev/null) || continue; " +
        "printf '%s\\t%s\\n' \"${'$'}n\" \"${'$'}p\"; " +
        "done"
    val handle = runtime.start(RuntimeLaunchRequest(
        listOf("/bin/sh", "-c", script, "sh") + valid, cwd, overrides
    ))
    val process = handle.process
    try {
        process.outputStream.close()
        val completed = process.waitFor(15, TimeUnit.SECONDS)
        if (!completed) return emptyMap()
        val raw = process.inputStream.readNBytes(64 * 1024).decodeToString()
        val validSet = valid.toSet()
        return buildMap {
            raw.lineSequence().forEach { line ->
                val sep = line.indexOf('\t')
                if (sep <= 0) return@forEach
                val name = line.substring(0, sep)
                val path = line.substring(sep + 1).trim()
                if (name !in validSet || path.isEmpty()) return@forEach
                when {
                    path.startsWith("/") -> put(name, path)
                    '/' in path -> put(name, "$cwd/$path")
                }
            }
        }
    } finally {
        try {
            if (process.isAlive) handle.terminateTree()
        } finally {
            process.inputStream.close()
            process.errorStream.close()
        }
    }
}

internal fun LinuxEnvironmentManager.executorFiles(context: Context, executor: LinuxExecutor): List<File> {
    val native = File(context.applicationInfo.nativeLibraryDir)
    return when (executor) {
        LinuxExecutor.AGCLIO_RT -> listOf(File(native, "libagclio_rt.so"))
        LinuxExecutor.CREST -> listOf(File(native, "libcrest_chroot.so"))
        LinuxExecutor.BURROW -> listOf(File(native, "libburrow.so"))
        LinuxExecutor.ROOT -> listOf(File(native, "libagclio_root_chroot.so"))
    }
}

internal fun LinuxEnvironmentManager.canExecutePolicyImpl(context: Context, policy: LinuxExecPolicy): Boolean =
    canInstall() && RustProcessRuntime.packaged(context) &&
        LinuxTerminalRuntime.isExecutorPackaged(context,
            when (policy) {
                LinuxExecPolicy.AGCLIO_RT -> LinuxExecutor.AGCLIO_RT
                LinuxExecPolicy.DEFAULT -> LinuxExecutor.CREST
                LinuxExecPolicy.BURROW -> LinuxExecutor.BURROW
                LinuxExecPolicy.ROOT -> LinuxExecutor.ROOT
            })

internal fun LinuxEnvironmentManager.executorAvailabilityImpl(
    context: Context,
    distro: LinuxTerminalRuntime,
    includeArtifactDetails: Boolean = true,
): LinuxExecutorAvailability {
    val image = installedImage(context, distro)
    val root = rootfs(context, distro)
    val owner = runCatching { LinuxSystemBindings.executorOwner(root) }
    return LinuxExecutorAvailability(image != null, canInstall(), RustProcessRuntime.packaged(context),
        LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.CREST),
        LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.BURROW),
        LinuxSystemBindings.hardlinkMetadata(root) { owner.getOrThrow() }.name,
        Build.SUPPORTED_ABIS.firstOrNull(), Build.VERSION.SDK_INT, System.getProperty("os.version"),
        runCatching { Os.sysconf(android.system.OsConstants._SC_PAGESIZE) }.getOrNull(), image, distro.libc,
        artifacts = if (includeArtifactDetails) LinuxExecutor.entries.associateWith { executor ->
            executorFiles(context, executor).map { file ->
                LinuxExecutorArtifact(file.name, file.absolutePath, file.length(), file.lastModified())
            }
        } else emptyMap(), executorOwner = owner.getOrNull(),
        rootPackaged = LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.ROOT),
        agclioRtPackaged = LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.AGCLIO_RT))
}

internal fun LinuxEnvironmentManager.executorSettingsSnapshotImpl(
    context: Context,
    distro: LinuxTerminalRuntime,
    preference: LinuxExecutorPreference,
): LinuxExecutorSettingsSnapshot {
    val availability = executorAvailabilityImpl(context, distro, includeArtifactDetails = false)
    val installed = availability.rootfsInstalled && !LinuxMaintenanceTransaction.pending(context, distro)
    val openPolicy = if (installed) {
        val root = rootfs(context, distro)
        LinuxExecutorSelector.select(availability, preference, LinuxExecutorRequirements()) { executor ->
            LinuxExecutorAttempt(executor, LinuxCompatibility.launchMode(context, distro, root, executor))
        }.executor?.let(LinuxExecutorSelector::policy)
    } else null
    return LinuxExecutorSettingsSnapshot(LinuxExecutorSelector.settingsOptions(availability, installed), openPolicy)
}

/** Choose the environment executor. Full compatibility probes belong to diagnostics. */
internal fun LinuxEnvironmentManager.selectExecutorImpl(context: Context, distro: LinuxTerminalRuntime,
    preference: LinuxExecutorPreference,
    requirements: LinuxExecutorRequirements = LinuxExecutorRequirements(),
    diagnostics: Boolean = false): LinuxExecutorSelection {
    val availability = executorAvailability(context, distro)
    val root = rootfs(context, distro)
    if (!diagnostics && requirements == LinuxExecutorRequirements()) {
        return LinuxExecutorSelector.select(availability, preference, requirements) { executor ->
            LinuxExecutorAttempt(executor, LinuxCompatibility.launchMode(context, distro, root, executor))
        }
    }
    val lease = if (availability.rootfsInstalled) LinuxEnvironmentLease.use(context, distro) else null
    return try {
        LinuxPreparationGate.withLock(context, distro) {
        val mappedRequirements = if (requirements.sharedTools.isEmpty()) requirements else
            requirements.copy(sharedTools = requirements.sharedTools -
                (NativeToolPackages.verifiedGuestTools(root, distro).keys +
                    requirements.sharedTools.filterTo(mutableSetOf()) { SharedTools.localPortableRelease(root, it, SharedTools.root(context)) != null }))
        LinuxExecutorSelector.select(availability, preference, mappedRequirements) { executor ->
        var hostReady: Boolean? = null
        try {
            if (!LinuxExecutorSelector.acceptsLaunch(LinuxSystemBindings.hardlinkMetadata(root).name,
                    LinuxSystemBindings.executorOwner(root), executor))
                return@select LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.HARDLINK_METADATA)
            if (requirements.sharedTools.isNotEmpty() || requirements.sharedSdk) {
                SharedTools.missingRequirements(context, distro, LinuxExecutorSelector.policy(executor), requirements)?.let {
                    return@select LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.COMPONENT_MAPPING, detail = it)
                }
            }
            val binaries = executorFiles(context, executor)
            for (artifact in binaries) {
                val elf = try { RuntimeElf.read(artifact) }
                catch (failure: Exception) {
                    return@select LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.EXECUTOR_INCOMPATIBLE,
                        detail = LinuxCompatibility.failureDetail("Host ELF read: " + artifact.name, failure).take(1024))
                }
                if (elf?.abi != "arm64-v8a")
                    return@select LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.EXECUTOR_INCOMPATIBLE,
                        detail = "Host executor ELF ABI/format mismatch: " + artifact.name)
            }
            val binary = binaries.first()
            val hostEnv = AndroidHostRuntime.environment(context) + ("TMPDIR" to
                LinuxSystemBindings.executorScratch(context.cacheDir, distro.container).absolutePath)
            val hostEnvArray = hostEnv.map { it.key + "=" + it.value }.toTypedArray()
            val hostPlan = if (executor == LinuxExecutor.ROOT) {
                val su = resolveSuBinary()
                val probeCmd = "exec " + quoteShellArgument(binary.absolutePath) + " '--probe'"
                val (program, execArgs) = suLaunchCommand(su, probeCmd)
                LocalPtyLaunch(program, context.filesDir.absolutePath, execArgs, hostEnvArray)
            } else {
                val hostArgs = when (executor) {
                    LinuxExecutor.AGCLIO_RT -> arrayOf(binary.absolutePath, "--probe")
                    LinuxExecutor.CREST -> arrayOf(binary.absolutePath, "--probe")
                    LinuxExecutor.BURROW -> arrayOf(binary.absolutePath, "--probe")
                    LinuxExecutor.ROOT -> error("ROOT handled above")
                }
                LocalPtyLaunch(binary.absolutePath, context.filesDir.absolutePath, hostArgs, hostEnvArray)
            }
            // Fall back to a minimal guest shell check for older Burrow binaries without --probe.
            val fallbackHostPlan = if (executor == LinuxExecutor.BURROW) {
                LocalPtyLaunch(binary.absolutePath, context.filesDir.absolutePath,
                    arrayOf(binary.absolutePath, "-r", root.absolutePath,
                        "-w", "/", "--", "/bin/sh", "-c", "exit 0"),
                    hostEnvArray)
            } else null
            // Query `burrow -V` only when `--probe` output does not include a version header.
            val versionHostPlan = if (executor == LinuxExecutor.AGCLIO_RT || executor == LinuxExecutor.BURROW || executor == LinuxExecutor.ROOT) {
                LocalPtyLaunch(binary.absolutePath, context.filesDir.absolutePath,
                    arrayOf(binary.absolutePath, "-V"), hostEnvArray)
            } else null
            LinuxCompatibility.hostCheck(context, executor, binaries, hostPlan, fallbackHostPlan, versionHostPlan)
            hostReady = true
            LinuxRootfsIdentity.incompatibility(root, distro.libc)?.let {
                return@select LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.ROOTFS_INCOMPATIBLE,
                    detail = it, hostReady = true)
            }
            var capabilities = emptyMap<String, String>()
            val mode = if (executor == LinuxExecutor.CREST) {
                val crestOwned = LinuxSystemBindings.executorOwner(root) == LinuxExecutor.CREST.name
                if (crestOwned) LinuxSystemBindings.ensureL2sStore(root)
                val observed = LinuxCompatibility.crestMode(context, root, binary, distro = distro) { fileBacked, rewrite ->
                    val args = buildList {
                        add(binary.absolutePath)
                        add("--fake-id=0:0")
                        if (crestOwned) add("--link2symlink")
                        if (fileBacked) add("--file-backed")
                        if (!fileBacked && rewrite) add("-R")
                        addAll(listOf("--env", "PATH=$GUEST_PATH", "--env", "HOME=/root"))
                        add(root.absolutePath)
                        addAll(listOf("/bin/sh", "-ec", LinuxCompatibility.filesystemProbe))
                    }
                    LocalPtyLaunch(binary.absolutePath, context.filesDir.absolutePath, args.toTypedArray(),
                        hostEnv.map { it.key + "=" + it.value }.toTypedArray())
                }
                capabilities = observed.capabilities
                observed.mode
            } else if (executor == LinuxExecutor.AGCLIO_RT) {
                LinuxSystemBindings.prepareGuestDevices(root)
                val observed = LinuxCompatibility.agclioRtMode(context, root, binary, distro = distro) {
                    agclioRtPlan(
                        context, root,
                        listOf("/bin/sh", "-ec", LinuxCompatibility.filesystemProbe),
                        "", "", "/",
                        mapOf("PATH" to GUEST_PATH, "HOME" to "/root", "TERM" to "xterm-256color"),
                        isolatedProbe = true,
                    )
                }
                capabilities = observed.capabilities
                observed.mode
            } else if (executor == LinuxExecutor.BURROW) {
                LinuxSystemBindings.prepareGuestDevices(root)
                val observed = LinuxCompatibility.burrowMode(context, root, binary, distro = distro) {
                    burrowPlan(
                        context, root,
                        listOf("/bin/sh", "-ec", LinuxCompatibility.filesystemProbe),
                        "", "", "/",
                        mapOf("PATH" to GUEST_PATH, "HOME" to "/root", "TERM" to "xterm-256color"),
                        isolatedProbe = true,
                    )
                }
                capabilities = observed.capabilities
                observed.mode
            } else if (executor == LinuxExecutor.ROOT) {
                val observed = LinuxCompatibility.rootMode(context, root, binary, distro = distro) {
                    rootChrootPlan(
                        context, root,
                        listOf("/bin/sh", "-ec", LinuxCompatibility.filesystemProbe),
                        "", "", "/",
                        mapOf("PATH" to GUEST_PATH, "HOME" to "/root", "TERM" to "xterm-256color"),
                        isolatedProbe = true,
                    )
                }
                capabilities = observed.capabilities
                observed.mode
            } else error("Unknown Linux executor: " + executor)
            LinuxExecutorAttempt(executor, mode, probedCapabilities = capabilities, hostReady = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: LinuxCompatibility.HostProbeFailed) {
            LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.HOST_PROBE_FAILED,
                detail = failure.message, hostReady = false)
        } catch (failure: LinuxCompatibility.ProbeCleanupUncertain) {
            LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.PROBE_CLEANUP_UNCERTAIN,
                detail = failure.message, hostReady = hostReady)
        } catch (failure: Exception) {
            LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.PROBE_FAILED,
                detail = LinuxCompatibility.failureDetail(if (hostReady == true) "Guest preflight" else "Host preflight", failure).take(1024), hostReady = hostReady)
        }
    }.copy(requirements = requirements)
        }
    } finally { lease?.close() }
}

private fun LinuxEnvironmentManager.burrowPlan(
    context: Context, root: File, argv: List<String>, workspace: String, projects: String,
    guestCwd: String, guestEnv: Map<String, String>, isolatedProbe: Boolean = false,
    browserDirectory: File? = null,
    agentDataMounts: List<Pair<String, String>> = emptyList(),
    readOnlyMounts: List<SharedTools.Mount> = emptyList(),
    primaryStorage: PrimaryStorageMapping? = null,
): LocalPtyLaunch {
    val executable = executorFiles(context, LinuxExecutor.BURROW).first()
    require(executable.isFile && executable.canExecute()) { "This command requires the packaged Burrow backend" }
    val scratch = LinuxSystemBindings.executorScratch(context.cacheDir, requireNotNull(root.parentFile).name)
    // Burrow uses a rootfs-local .l2s store. Skip
    // creating it during isolated preflight probes on unowned rootfses.
    if (!isolatedProbe) {
        LinuxSystemBindings.ensureL2sStore(root)
    }
    val args = buildList {
        addAll(listOf("burrow", "-r", root.absolutePath))
        LinuxSystemBindings.deviceBinds(File("/dev")).forEach { addAll(listOf("-b", it)) }
        // Omit static /proc fallback overlays so Burrow's own dynamic
        // /proc/stat and /proc/loadavg synthesis takes effect.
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
    return LocalPtyLaunch(executable.absolutePath, context.filesDir.absolutePath,
        args.toTypedArray(), hostEnvironment.map { "${it.key}=${it.value}" }.toTypedArray())
}

internal fun resolveSuBinary(): String = RootAccessManager.resolveSuBinary()

/** Keep argv[0] absolute even when Root managers hide `su` from app-UID stat and resolve via PATH. */
internal fun suLaunchCommand(su: String, shellCommand: String): Pair<String, Array<String>> =
    if (su.startsWith("/")) su to arrayOf(su, "-c", shellCommand)
    else "/system/bin/env" to arrayOf("/system/bin/env", su, "-c", shellCommand)

private const val ANDROID_ROOT_HELPER_NAME = "android-root"

private val ANDROID_HOST_OPTIONAL_BINDS = listOf(
    "/storage/emulated/0:/mnt/android/sdcard",
    "/storage:/mnt/android/storage:norec",
    "/data/adb:/mnt/android/data-adb",
    "/data:/mnt/android/data:norec",
    "/system:/mnt/android/system:norec",
    "/vendor:/mnt/android/vendor:norec",
    "/product:/mnt/android/product:norec",
    "/system_ext:/mnt/android/system_ext:norec",
    "/apex:/mnt/android/apex:norec",
)

private val ANDROID_ROOT_HELPER_SCRIPT: ByteArray = """
    #!/bin/sh
    # Execute commands directly in the Android host root and global mount namespace (PID 1).
    if [ "${'$'}(id -u)" != "0" ]; then
        echo 'android-root: requires Root Chroot executor (uid=0)' >&2
        exit 126
    fi
    HOST_PATH='/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin:/system_ext/bin:/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin'
    run_host() {
        unset LD_PRELOAD
        if command -v nsenter >/dev/null 2>&1; then
            exec nsenter -t 1 -m -- chroot /proc/1/root /system/bin/env -i \
                "PATH=${'$'}HOST_PATH" ANDROID_DATA=/data ANDROID_ROOT=/system HOME=/data/local/tmp "TERM=${'$'}{TERM:-xterm-256color}" \
                "${'$'}@"
        fi
        for bb in /mnt/android/data-adb/magisk/busybox /mnt/android/data-adb/ksu/bin/busybox /mnt/android/data-adb/ap/bin/busybox; do
            if [ -x "${'$'}bb" ]; then
                exec "${'$'}bb" nsenter -t 1 -m -- chroot /proc/1/root /system/bin/env -i \
                    "PATH=${'$'}HOST_PATH" ANDROID_DATA=/data ANDROID_ROOT=/system HOME=/data/local/tmp "TERM=${'$'}{TERM:-xterm-256color}" \
                    "${'$'}@"
            fi
        done
        exec chroot /proc/1/root /system/bin/env -i \
            "PATH=${'$'}HOST_PATH" ANDROID_DATA=/data ANDROID_ROOT=/system HOME=/data/local/tmp "TERM=${'$'}{TERM:-xterm-256color}" \
            "${'$'}@"
    }
    if [ ${'$'}# -eq 0 ]; then
        run_host /system/bin/sh
    fi
    if [ "${'$'}1" = "-c" ]; then
        shift
        run_host /system/bin/sh -c "${'$'}*"
    fi
    run_host "${'$'}@"
""".trimIndent().plus("\n").toByteArray(Charsets.UTF_8)

internal fun buildRootChrootShellCommand(
    executablePath: String,
    rootPath: String,
    cwd: String,
    environment: Map<String, String>,
    binds: List<String>,
    argv: List<String>,
    optionalBinds: List<String> = emptyList(),
): String {
    val tokens = buildList {
        add(executablePath)
        add("--root")
        add(rootPath)
        add("--work-dir")
        add(cwd)
        binds.forEach {
            add("--bind")
            add(it)
        }
        optionalBinds.forEach {
            add("--bind-optional")
            add(it)
        }
        environment.forEach { (key, value) ->
            add("--env")
            add("$key=$value")
        }
        add("--")
        addAll(argv)
    }
    return "exec " + tokens.joinToString(" ", transform = ::quoteShellArgument)
}

private fun LinuxEnvironmentManager.rootChrootPlan(
    context: Context, root: File, argv: List<String>, workspace: String, projects: String,
    guestCwd: String, guestEnv: Map<String, String>, isolatedProbe: Boolean = false,
    browserDirectory: File? = null,
    agentDataMounts: List<Pair<String, String>> = emptyList(),
    readOnlyMounts: List<SharedTools.Mount> = emptyList()
): LocalPtyLaunch {
    val executable = executorFiles(context, LinuxExecutor.ROOT).first()
    require(executable.isFile && executable.canExecute()) { "This command requires the packaged Root Chroot backend" }
    val su = resolveSuBinary()
    if (!isolatedProbe && browserDirectory != null) {
        runCatching {
            LinuxGuestBin.install(browserDirectory, ANDROID_ROOT_HELPER_NAME, ANDROID_ROOT_HELPER_SCRIPT)
        }.onFailure { failure ->
            android.util.Log.w("LinuxEnvironmentManager", "Failed to install android-root helper", failure)
        }
    }
    val binds = if (isolatedProbe) emptyList() else buildList {
        add("$projects:$GUEST_PROJECTS")
        agentDataMounts.forEach { (hostPath, guestPath) -> add("$hostPath:$guestPath") }
        if (workspace.isNotEmpty()) add("$workspace:/workspace")
        browserDirectory?.let { add("${it.absolutePath}:${LinuxBrowserBridge.GUEST_DIR}") }
        readOnlyMounts.forEach { add("${it.source}:${it.guest}:ro") }
    }
    val optionalBinds = if (isolatedProbe) emptyList() else ANDROID_HOST_OPTIONAL_BINDS
    val shellCommand = buildRootChrootShellCommand(
        executablePath = executable.absolutePath,
        rootPath = root.absolutePath,
        cwd = guestCwd,
        environment = guestEnv,
        binds = binds,
        argv = argv,
        optionalBinds = optionalBinds,
    )
    val hostEnvironment = AndroidHostRuntime.environment(context)
    val (program, execArgs) = suLaunchCommand(su, shellCommand)
    return LocalPtyLaunch(
        program,
        context.filesDir.absolutePath,
        execArgs,
        hostEnvironment.map { "${it.key}=${it.value}" }.toTypedArray(),
    )
}

internal fun LinuxEnvironmentManager.launchPlan(
    context: Context, distro: LinuxTerminalRuntime, request: RuntimeLaunchRequest,
    mode: LinuxExecutorMode, tools: SharedTools.Binding,
): LocalPtyLaunch {
    // Native Linux networking requires no launch-time Binder or DNS preparation.
    // Only encrypted/untranslatable DNS or explicit compatibility requests a live proxy.
    val systemProxy = LinuxHttpsProxy.systemEnvironment(context, request.environment)
    val httpsProxy = if (LinuxHttpsProxy.hasExplicitProxy(request.environment) ||
        systemProxy.isNotEmpty() ||
        !LinuxGuestDns.requiresAndroidHttps(context, distro)) null else try {
        LinuxHttpsProxy.processEndpoint()
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        android.util.Log.w("LinuxEnvironmentManager", "Guest network integration unavailable: " + failure.javaClass.simpleName)
        null
    }
    // The launch reads environment-owned paths and immutable component snapshots.
    // Small browser/proc compatibility files are published atomically. Do not
    // queue a normal launch behind a package install or executor diagnostic.
    val root = rootfs(context, distro)
    val executor = when (mode) {
        LinuxExecutorMode.AGCLIO_RT_NORMAL -> LinuxExecutor.AGCLIO_RT
        LinuxExecutorMode.BURROW_NORMAL -> LinuxExecutor.BURROW
        LinuxExecutorMode.ROOT_NORMAL -> LinuxExecutor.ROOT
        else -> LinuxExecutor.CREST
    }
    claimExecutorFormat(context, distro, root, executor)
    val workspace = request.workspace?.canonicalFile?.also {
        require(it.parentFile != null && it.isDirectory && it.canExecute() &&
            ':' !in it.path && '\n' !in it.path) { "Workspace cannot be mapped" }
    }?.path.orEmpty()
    val projects = sharedProjects(context)
    // Native authorization is re-read only at this process's ordinary launch.
    // Existing running sessions are not stopped or restarted.
    val primaryStorage = if (mode == LinuxExecutorMode.ROOT_NORMAL) null
        else RuntimePrimaryStorage.authorized(context)
    val activeProfile = request.storageProfile ?: AgentPersistentStorage.activeProfile(context)
    val agentMounts = request.linuxAgentMounts(context, distro, root, activeProfile)
    check(request.storageProfile == null || agentMounts.isNotEmpty()) { "Shared Agent storage unavailable" }
    // Executors rewrite hardlinks found in these bind sources into the
    // rootfs store, so remember every source. A later rootfs replacement
    // restores them while the backing still exists.
    rememberBindRoots(context, distro,
        listOf(File(projects)) + agentMounts.map { File(it.first) } +
            (if (workspace.isEmpty()) emptyList() else listOf(File(workspace))))
    val guestEnv = buildMap {
        putAll(systemProxy)
        putAll(LinuxHttpsProxy.environment(httpsProxy, request.environment))
        try {
            putAll(LinuxGuestCertificates.launchEnvironment(root, request.environment))
        } catch (failure: Exception) {
            android.util.Log.w("LinuxEnvironmentManager", "Guest CA fallback unavailable: " + failure.javaClass.simpleName)
        }
        put("HOME", "/root")
        if (agentMounts.isNotEmpty()) putAll(linuxAgentEnvironment(activeProfile))
        put("PATH", tools.path(GUEST_PATH))
        put("TERM", "xterm-256color")
        put("TMPDIR", "/tmp")
        putAll(sharedToolUserEnv(tools))
        tools.guestRoot(SharedTool.JAVA).takeIf(String::isNotEmpty)?.let { put("JAVA_HOME", it) }
        tools.guestRoot(SharedTool.GIT).takeIf(String::isNotEmpty)?.let {
            put("GIT_EXEC_PATH", "$it/libexec/git-core")
            put("GIT_TEMPLATE_DIR", "$it/share/git-core/templates")
            val gitHostRoot = SharedTools.localPortableRelease(root, SharedTool.GIT, SharedTools.root(context))
                ?: File(root, it.removePrefix("/"))
            val bundledCa = File(gitHostRoot, "ssl/cacert.pem")
            if (bundledCa.isFile && bundledCa.length() > 0L && bundledCa.canRead()) {
                put("GIT_SSL_CAINFO", "$it/ssl/cacert.pem")
            }
            val bundledLib = File(gitHostRoot, "lib")
            if (bundledLib.isDirectory) {
                val existingLd = request.environment["LD_LIBRARY_PATH"].orEmpty()
                put("LD_LIBRARY_PATH", if (existingLd.isBlank()) "$it/lib" else "$it/lib:$existingLd")
            }
        }
        tools.sdk?.let { sdk ->
            put("ANDROID_HOME", sdk.guestRoot)
            put("ANDROID_SDK_ROOT", sdk.guestRoot)
            sdk.guestNdkBuild?.let { put("ANDROID_NDK_HOME", it) }
        }
    }
    // Use the same guest identity across executors. IndependentLinux exposes
    // /root as its HOME; explicit per-launch overrides still take precedence.
    val identity = LinuxSystemBindings.guestIdentity(root, guestEnv + request.environment)
    val browserDirectory = try {
        val home = checkNotNull(LinuxRootfsIdentity.resolve(root, "/root"))
        val guestDirectory = File(home, LinuxBrowserBridge.GUEST_DIR.substringAfterLast('/'))
        if (Files.notExists(guestDirectory.toPath(), NOFOLLOW_LINKS)) guestDirectory.mkdir()
        check(Files.isDirectory(guestDirectory.toPath(), NOFOLLOW_LINKS))
        LinuxBrowserBridge.directory(context, distro)
    } catch (failure: Exception) {
        android.util.Log.w("LinuxEnvironmentManager", "Linux browser opener unavailable", failure)
        null
    }
    val finalIdentity = if (browserDirectory == null) identity else identity + mapOf(
        "PATH" to (LinuxBrowserBridge.GUEST_DIR + ":" + identity.getValue("PATH")),
        "BROWSER" to (identity["BROWSER"] ?: LinuxBrowserBridge.GUEST_DIR + "/open-url")
    )
    val guestCwd = request.workingDirectory ?: if (workspace.isEmpty()) finalIdentity.getValue("HOME") else "/workspace"
    val readOnlyMounts = (tools.mounts + tools.sdk?.mounts.orEmpty()).distinctBy { it.guest }
    if (mode == LinuxExecutorMode.AGCLIO_RT_NORMAL) {
        return agclioRtPlan(context, root, request.argv, workspace, projects, guestCwd,
            finalIdentity, browserDirectory = browserDirectory, agentDataMounts = agentMounts,
            readOnlyMounts = readOnlyMounts, primaryStorage = primaryStorage)
    }
    if (mode == LinuxExecutorMode.BURROW_NORMAL) {
        return burrowPlan(context, root, request.argv, workspace, projects, guestCwd,
            finalIdentity, browserDirectory = browserDirectory, agentDataMounts = agentMounts,
            readOnlyMounts = readOnlyMounts, primaryStorage = primaryStorage)
    }
    if (mode == LinuxExecutorMode.ROOT_NORMAL) {
        return rootChrootPlan(context, root, request.argv, workspace, projects, guestCwd,
            finalIdentity, browserDirectory = browserDirectory, agentDataMounts = agentMounts,
            readOnlyMounts = readOnlyMounts)
    }
    val crest = distro.crestExecutable(context)
    val useRewrite = mode == LinuxExecutorMode.CREST_NORMAL &&
        LinuxCompatibility.crestRewriteAvailable(context, distro, root)
    fun crestPlan(argv: List<String>, environment: Map<String, String>, cwd: String, mappedWorkspace: String): LocalPtyLaunch {
        val binds = buildList {
            add("$projects:$GUEST_PROJECTS")
            primaryStorage?.let { add(it.binding) }
            agentMounts.forEach { (hostPath, guestPath) -> add("$hostPath:$guestPath") }
            if (mappedWorkspace.isNotEmpty()) add("$mappedWorkspace:/workspace")
            browserDirectory?.let { add("${it.absolutePath}:${LinuxBrowserBridge.GUEST_DIR}") }
            readOnlyMounts.forEach { add("${it.source}:${it.guest}:ro") }
        }
        val args = buildCrestLaunchArgs(
            executablePath = crest.absolutePath,
            rootPath = root.absolutePath,
            mode = mode,
            cwd = cwd,
            environment = environment,
            binds = binds,
            argv = argv,
            useRewrite = useRewrite,
        )
        val hostEnvironment = AndroidHostRuntime.environment(context) +
            ("TMPDIR" to LinuxSystemBindings.executorScratch(context.cacheDir, distro.container).absolutePath)
        return LocalPtyLaunch(crest.absolutePath, context.filesDir.absolutePath, args.toTypedArray(),
            hostEnvironment.map { "${it.key}=${it.value}" }.toTypedArray())
    }
    return crestPlan(guestArgv(request.argv), finalIdentity, guestCwd, workspace)
}
