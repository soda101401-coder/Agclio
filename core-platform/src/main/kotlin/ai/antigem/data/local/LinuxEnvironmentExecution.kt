package ai.antigem.data.local

import android.content.Context
import android.os.Build
import android.system.Os
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal const val CREST_MAX_BINDS = 64
internal const val CREST_MAX_ENV = 128

internal fun validateCrestLimits(bindCount: Int, envCount: Int) {
    require(bindCount <= CREST_MAX_BINDS) {
        "Crest launch exceeds CNG_MAX_BINDS ($CREST_MAX_BINDS): $bindCount bind mounts"
    }
    require(envCount <= CREST_MAX_ENV) {
        "Crest launch exceeds CNG_MAX_ENV ($CREST_MAX_ENV): $envCount environment variables"
    }
}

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
    // Match PRoot -0: virtual guest root, not Android root privileges.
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

private fun LinuxEnvironmentManager.executorPreferenceFile(context: Context, distro: LinuxTerminalRuntime) =
    File(context.filesDir, "linux-executors/" + distro.container)

/** Read from disk so the UI and separate runtime service share one preference. */
internal fun LinuxEnvironmentManager.executorPreferenceImpl(context: Context, distro: LinuxTerminalRuntime): LinuxExecutorPreference {
    val file = executorPreferenceFile(context, distro)
    if (!file.exists()) {
        return if (canExecute(context, LinuxExecPolicy.DEFAULT)) LinuxExecutorPreference.CREST
        else LinuxExecutorPreference.AUTO
    }
    return LinuxExecutorPreference.valueOf(file.readText().trim())
}

internal fun LinuxEnvironmentManager.setExecutorPreferenceImpl(
    context: Context,
    distro: LinuxTerminalRuntime,
    preference: LinuxExecutorPreference,
    migrateHardlinks: Boolean = false,
    onStage: (LinuxEnvironmentManager.ExecutorSwitchStage) -> Unit = {},
) {
    check(!LinuxMaintenanceTransaction.pending(context, distro)) {
        "Interrupted Linux environment maintenance; recover it before switching executors"
    }
    val needsMigration = migrateHardlinks && requiresHardlinkMigration(context, distro, preference)
    require(canSelectExecutor(context, distro, preference) || needsMigration) {
        "Requested executor cannot use this Linux filesystem"
    }
    val requested = when (preference) {
        LinuxExecutorPreference.AUTO -> null
        LinuxExecutorPreference.CREST -> LinuxExecutor.CREST
        LinuxExecutorPreference.PROOT -> LinuxExecutor.PROOT
        LinuxExecutorPreference.BURROW -> LinuxExecutor.BURROW
    }
    val root = rootfs(context, distro)
    fun publishPreference() = synchronized(lock) {
        val file = executorPreferenceFile(context, distro)
        val directory = checkNotNull(file.parentFile).toPath()
        Files.createDirectories(directory)
        val stage = Files.createTempFile(directory, ".executor-", ".tmp")
        try {
            Files.write(stage, preference.name.toByteArray(Charsets.UTF_8))
            Files.move(stage, file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(stage) }
        _executorChanges.value++
    }
    val needsExclusive = installed(context, distro) && (
        needsMigration ||
        (requested != null && LinuxSystemBindings.executorOwner(root) != requested)
    )
    if (needsExclusive) {
        // A format change or hardlink migration must not race an already-pinned terminal or Agent.
        LinuxEnvironmentLease.withRecoveredMaintenance(context, distro) {
            check(!LinuxMaintenanceTransaction.pending(context, distro)) {
                "Interrupted Linux environment maintenance; recover it before switching executors"
            }
            val convert = requiresHardlinkMigration(context, distro, preference)
            if (convert) {
                require(migrateHardlinks) { "Hardlink conversion requires confirmation" }
                onStage(LinuxEnvironmentManager.ExecutorSwitchStage.CONVERTING)
                // Persistent bind directories keep executor links that the
                // rootfs conversion below would otherwise leave dangling.
                recoverPersistentLinks(context, distro, "executor switch")
                LinuxSystemBindings.dematerializeHardlinkMetadata(root)
            }
            if (requested != null) {
                if (LinuxSystemBindings.executorOwner(root) != requested) {
                    require(LinuxSystemBindings.hardlinkMetadata(root) == LinuxSystemBindings.HardlinkMetadata.CLEAR) {
                        "This Linux filesystem already uses a different hardlink format"
                    }
                    LinuxSystemBindings.deleteEmptyL2sStore(root)
                    // Keep Burrow explicitly owned; its .l2s format is not
                    // interchangeable with PRoot until bidirectional
                    // compatibility has been verified.
                    LinuxSystemBindings.writeExecutorOwner(root, requested)
                }
            } else if (convert) {
                require(LinuxSystemBindings.hardlinkMetadata(root) == LinuxSystemBindings.HardlinkMetadata.CLEAR) {
                    "This Linux filesystem already uses a different hardlink format"
                }
                LinuxSystemBindings.deleteEmptyL2sStore(root)
                Files.deleteIfExists(LinuxSystemBindings.executorOwnerFile(root).toPath())
            }
            publishPreference()
        }
    } else publishPreference()
}

/**
 * Changing a rootfs hardlink format requires only that distribution's users
 * to release their leases. Never stop the shared backend or other environments.
 */
internal suspend fun LinuxEnvironmentManager.releaseAndSetExecutorPreferenceImpl(
    context: Context,
    distro: LinuxTerminalRuntime,
    preference: LinuxExecutorPreference,
    migrateHardlinks: Boolean = false,
    onStage: (LinuxEnvironmentManager.ExecutorSwitchStage) -> Unit = {},
): Unit = kotlinx.coroutines.withContext(Dispatchers.IO) {
    val app = context.applicationContext
    try {
        setExecutorPreferenceImpl(app, distro, preference, migrateHardlinks, onStage)
        return@withContext
    } catch (_: LinuxEnvironmentBusyException) {
        // The caller confirmed releasing this distribution's active users.
    }

    LinuxEnvironmentLease.beginExecutorSwitch(app, distro).use {
        val runtimeId = RuntimeEnvironments.independentLinux(app, distro).id
        onStage(LinuxEnvironmentManager.ExecutorSwitchStage.RELEASING)
        // Stop only existing owners of the selected environment. The shared
        // Rust host and all other environments stay alive.
        kotlinx.coroutines.supervisorScope {
            val releases = listOf<suspend () -> Unit>(
                { RuntimeExecutions.cancelRuntime(runtimeId) },
                { LocalServerManager.releaseEnvironment(runtimeId) },
                {
                    val snapshot = RuntimeHostClient.snapshot.value ?: RuntimeHostClient.connect(app)
                    snapshot.sessions.filter { it.environment == distro.container && it.phase.active }
                        .forEach { RuntimeHostClient.stop(app, it.requestId, snapshot.generation) }
                },
                {
                    LocalTerminalManager.sessions.value
                        .filter { it.runtime?.id == runtimeId && !it.serviceOwned }
                        .forEach { LocalTerminalManager.closeSession(it.id) }
                },
            )
            releases.forEach { release ->
                launch {
                    try { release() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        android.util.Log.w("LinuxExecutor", "Environment release failed: " + runtimeId, failure)
                    }
                }
            }
        }
        // Native cleanup receipts can arrive after a stop request returns.
        // Only the actual exclusive lease authorizes conversion/publication.
        for (attempt in 1..80) {
            try {
                setExecutorPreferenceImpl(app, distro, preference, migrateHardlinks, onStage)
                return@withContext
            } catch (busy: LinuxEnvironmentBusyException) {
                if (attempt == 80) throw busy
                if (attempt == 1) onStage(LinuxEnvironmentManager.ExecutorSwitchStage.WAITING)
                kotlinx.coroutines.delay(250L)
            }
        }
    }
}

internal fun LinuxEnvironmentManager.canExecutePreferenceImpl(context: Context, preference: LinuxExecutorPreference): Boolean = when (preference) {
    LinuxExecutorPreference.AUTO -> supported(context)
    LinuxExecutorPreference.CREST -> canExecute(context, LinuxExecPolicy.DEFAULT)
    LinuxExecutorPreference.PROOT -> canExecute(context, LinuxExecPolicy.KERNEL_EXEC)
    LinuxExecutorPreference.BURROW -> canExecute(context, LinuxExecPolicy.BURROW)
}

internal fun LinuxEnvironmentManager.canSelectExecutorImpl(context: Context, distro: LinuxTerminalRuntime, preference: LinuxExecutorPreference): Boolean {
    if (!canExecute(context, preference)) return false
    if (!installed(context, distro)) return true
    val root = rootfs(context, distro)
    val metadata = LinuxSystemBindings.hardlinkMetadata(root).name
    if (preference == LinuxExecutorPreference.AUTO) {
        return metadata in setOf("CLEAR", "CREST", "PROOT", "BURROW")
    }
    val executor = when (preference) {
        LinuxExecutorPreference.CREST -> LinuxExecutor.CREST
        LinuxExecutorPreference.PROOT -> LinuxExecutor.PROOT
        LinuxExecutorPreference.BURROW -> LinuxExecutor.BURROW
        LinuxExecutorPreference.AUTO -> error("AUTO handled above")
    }
    return LinuxExecutorSelector.acceptsFormat(metadata, LinuxSystemBindings.executorOwner(root), executor)
}

internal fun LinuxEnvironmentManager.requiresHardlinkMigrationImpl(context: Context, distro: LinuxTerminalRuntime, preference: LinuxExecutorPreference): Boolean {
    if (!canExecute(context, preference) || !installed(context, distro)) return false
    val metadata = LinuxSystemBindings.hardlinkMetadata(rootfs(context, distro))
    return when (metadata) {
        LinuxSystemBindings.HardlinkMetadata.CREST -> preference == LinuxExecutorPreference.PROOT || preference == LinuxExecutorPreference.BURROW
        LinuxSystemBindings.HardlinkMetadata.PROOT -> preference == LinuxExecutorPreference.CREST || preference == LinuxExecutorPreference.BURROW
        LinuxSystemBindings.HardlinkMetadata.BURROW -> preference == LinuxExecutorPreference.CREST || preference == LinuxExecutorPreference.PROOT
        LinuxSystemBindings.HardlinkMetadata.LEGACY -> true
        else -> false
    }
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
    if (LinuxSystemBindings.executorOwner(root) == executor && crestStoreReady) {
        require(LinuxExecutorSelector.acceptsFormat(metadata, executor, executor)) { "Unsupported Linux hardlink format" }
        return
    }
    LinuxPreparationGate.withLock(context, distro) {
        val owner = LinuxSystemBindings.executorOwner(root)
        require(LinuxExecutorSelector.acceptsLaunch(LinuxSystemBindings.hardlinkMetadata(root).name, owner, executor)) {
            "Linux filesystem is bound to another executor; change it in settings while idle"
        }
        if (owner == null) LinuxSystemBindings.writeExecutorOwner(root, executor)
        if (executor == LinuxExecutor.CREST) LinuxSystemBindings.ensureCrestStore(root)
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
        LinuxExecutor.CREST -> listOf(File(native, "libcrest_chroot.so"))
        LinuxExecutor.PROOT -> listOf("libagclio_proot.so", "libagclio_proot_loader.so",
            "libagclio_proot_talloc.so", "libagclio_proot_shmem.so").map { File(native, it) }
        LinuxExecutor.BURROW -> listOf(File(native, "libburrow.so"))
    }
}

private fun LinuxEnvironmentManager.prootExecutable(context: Context): File? =
    executorFiles(context, LinuxExecutor.PROOT).first().takeIf {
        LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.PROOT)
    }

internal fun LinuxEnvironmentManager.canExecutePolicyImpl(context: Context, policy: LinuxExecPolicy): Boolean =
    canInstall() && RustProcessRuntime.packaged(context) &&
        LinuxTerminalRuntime.isExecutorPackaged(context,
            when (policy) {
                LinuxExecPolicy.DEFAULT -> LinuxExecutor.CREST
                LinuxExecPolicy.KERNEL_EXEC -> LinuxExecutor.PROOT
                LinuxExecPolicy.BURROW -> LinuxExecutor.BURROW
            })

internal fun LinuxEnvironmentManager.executorAvailabilityImpl(context: Context, distro: LinuxTerminalRuntime): LinuxExecutorAvailability {
    val image = installedImage(context, distro)
    return LinuxExecutorAvailability(image != null, canInstall(), RustProcessRuntime.packaged(context),
        LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.CREST),
        LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.PROOT),
        LinuxTerminalRuntime.isExecutorPackaged(context, LinuxExecutor.BURROW),
        LinuxSystemBindings.hardlinkMetadata(rootfs(context, distro)).name,
        Build.SUPPORTED_ABIS.firstOrNull(), Build.VERSION.SDK_INT, System.getProperty("os.version"),
        runCatching { Os.sysconf(android.system.OsConstants._SC_PAGESIZE) }.getOrNull(), image, distro.libc, LinuxExecutor.entries.associateWith { executor ->
            executorFiles(context, executor).map { file ->
                LinuxExecutorArtifact(file.name, file.absolutePath, file.length(), file.lastModified())
            }
        }, executorOwner = runCatching { LinuxSystemBindings.executorOwner(rootfs(context, distro)) }.getOrNull())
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
                (NativeToolPackages.verifiedGuestTools(root, distro).keys + SharedTools.localPortableTools(root).keys))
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
            if (executor == LinuxExecutor.PROOT &&
                (RuntimeElf.read(binary)?.libc != RuntimeLibc.BIONIC || RuntimeElf.read(binaries[1])?.interpreter != null))
                return@select LinuxExecutorAttempt(executor, failure = LinuxExecutorFailure.EXECUTOR_INCOMPATIBLE,
                    detail = "PRoot host ELF role mismatch")
            val hostEnv = AndroidHostRuntime.environment(context) +
                when (executor) {
                    LinuxExecutor.PROOT -> mapOf("PROOT_LOADER" to binaries[1].absolutePath,
                        "LD_LIBRARY_PATH" to binary.parentFile!!.absolutePath)
                    else -> mapOf("TMPDIR" to LinuxSystemBindings.executorScratch(context.cacheDir, distro.container).absolutePath)
                }
            val hostArgs = when (executor) {
                LinuxExecutor.CREST -> arrayOf(binary.absolutePath, "--probe")
                LinuxExecutor.PROOT -> arrayOf(binary.absolutePath, "-V")
                LinuxExecutor.BURROW -> arrayOf(binary.absolutePath, "--probe")
            }
            val hostEnvArray = hostEnv.map { it.key + "=" + it.value }.toTypedArray()
            val hostPlan = LocalPtyLaunch(binary.absolutePath, context.filesDir.absolutePath,
                hostArgs, hostEnvArray)
            // Fall back to a minimal guest shell check for older Burrow binaries without --probe.
            val fallbackHostPlan = if (executor == LinuxExecutor.BURROW) {
                LocalPtyLaunch(binary.absolutePath, context.filesDir.absolutePath,
                    arrayOf(binary.absolutePath, "-r", root.absolutePath,
                        "-w", "/", "--", "/bin/sh", "-c", "exit 0"),
                    hostEnvArray)
            } else null
            // Query `burrow -V` only when `--probe` output does not include a version header.
            val versionHostPlan = if (executor == LinuxExecutor.BURROW) {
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
                val crestOwned = LinuxSystemBindings.executorOwner(root) == LinuxExecutor.CREST
                if (crestOwned) LinuxSystemBindings.ensureCrestStore(root)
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
            } else {
                val loader = binaries[1]
                LinuxSystemBindings.prepareGuestDevices(root)
                val identity = LinuxSystemBindings.guestIdentity(root, mapOf("PATH" to GUEST_PATH, "TERM" to "xterm-256color"))
                val compatible = LinuxCompatibility.prootMode(context, root, binary, loader, distro = distro,
                    probeSimulatedHardlinks = diagnostics) { mode, backing, probe ->
                    prootPlan(context, root, probe, "", "", "/", identity, mode, distro.libc,
                        isolatedProbe = true, hardlinkProbeBacking = backing)
                }
                val observed = LinuxCompatibility.prootCapabilities(context, root, binary, loader)
                val hardlinks = LinuxCompatibility.hardlinkState(LinuxSystemBindings.hardlinkMetadata(root), observed)
                capabilities = buildMap {
                    put("hardlinks", hardlinks.name)
                    observed?.let {
                        put("identity", it.identity.name)
                        put("permissions", it.permissions.name)
                        put("fileLocks", it.fileLocks.name)
                        put("packagePrerequisites", it.packagePrerequisites.name)
                    }
                }
                val actualMode = if (compatible) LinuxExecutorMode.PROOT_COMPATIBLE else LinuxExecutorMode.PROOT_NORMAL
                if (requirements.nativeHardlinks && hardlinks != LinuxCompatibility.HardlinkState.NATIVE) {
                    return@select LinuxExecutorAttempt(executor, actualMode, LinuxExecutorFailure.NATIVE_HARDLINKS,
                        probedCapabilities = capabilities, hostReady = true)
                }
                actualMode
            }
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

private fun LinuxEnvironmentManager.prootPlan(
    context: Context, root: File, argv: List<String>, workspace: String, projects: String,
    guestCwd: String, guestEnv: Map<String, String>, compatibility: Boolean, libc: RuntimeLibc,
    isolatedProbe: Boolean = false,
    browserDirectory: File? = null,
    agentDataMounts: List<Pair<String, String>> = emptyList(),
    hardlinkProbeBacking: File? = null
): LocalPtyLaunch {
    require(hardlinkProbeBacking == null || isolatedProbe) { "Hardlink probe requires an isolated launch" }
    val native = File(context.applicationInfo.nativeLibraryDir)
    val executable = checkNotNull(prootExecutable(context)) { "This command requires the packaged kernel-exec backend" }
    val loader = File(native, "libagclio_proot_loader.so")

    val scratch = LinuxSystemBindings.executorScratch(context.cacheDir, requireNotNull(root.parentFile).name)
    val effectiveGuestEnv = if (compatibility && libc == RuntimeLibc.GLIBC && guestEnv["GLIBC_TUNABLES"] == null)
        guestEnv + ("GLIBC_TUNABLES" to "glibc.pthread.rseq=0")
    else guestEnv
    val procBinds = LinuxSystemBindings.prepareProcFallbacks(
        root, File("/proc"), LinuxSystemBindings.bootTimeSeconds)
    val normalProotL2sDir = if (!isolatedProbe && hardlinkProbeBacking == null) {
        LinuxSystemBindings.ensureProotL2sStore(root)
    } else null
    val args = buildList {
        // Fake UID/GID is guest-only; Android still runs as the app UID.
        addAll(listOf("proot", "-0", "-r", root.absolutePath))
        add("--sysvipc")
        if (hardlinkProbeBacking != null) {
            val backing = hardlinkProbeBacking.canonicalPath
            add("--link2symlink")
            addAll(listOf("-b", "$backing:$backing", "-b", "$backing:/tmp"))
        } else if (normalProotL2sDir != null) {
            add("--link2symlink")
        }
        LinuxSystemBindings.deviceBinds(File("/dev")).forEach { addAll(listOf("-b", it)) }
        // Preserve live process directories; overlay only unreadable global entries.
        addAll(listOf("-b", "/proc"))
        procBinds.forEach { addAll(listOf("-b", it)) }
        if (!isolatedProbe) {
            addAll(listOf("-b", "$projects:$GUEST_PROJECTS"))
            agentDataMounts.forEach { (hostPath, guestPath) -> addAll(listOf("-b", "$hostPath:$guestPath")) }
            if (workspace.isNotEmpty()) addAll(listOf("-b", "$workspace:/workspace"))
            browserDirectory?.let { addAll(listOf("-b", "${it.absolutePath}:${LinuxBrowserBridge.GUEST_DIR}")) }
        }
        addAll(listOf("-w", guestCwd, "/usr/bin/env", "-i"))
        addAll(effectiveGuestEnv.map { (key, value) -> "$key=$value" })
        addAll(listOf("/bin/sh", "-c", "umask 022; exec \"\$@\"", "sh"))
        addAll(argv)
    }
    val environment = AndroidHostRuntime.environment(context) + mapOf(
        "PROOT_LOADER" to loader.absolutePath,
        "PROOT_TMP_DIR" to scratch.absolutePath,
        "LD_LIBRARY_PATH" to native.absolutePath
    ) + (if (compatibility) mapOf("PROOT_NO_SECCOMP" to "1") else emptyMap()) +
        ((hardlinkProbeBacking ?: normalProotL2sDir)?.let { mapOf("PROOT_L2S_DIR" to it.canonicalPath) } ?: emptyMap())
    return LocalPtyLaunch(executable.absolutePath, context.filesDir.absolutePath,
        args.toTypedArray(), environment.map { "${it.key}=${it.value}" }.toTypedArray())
}

private fun LinuxEnvironmentManager.burrowPlan(
    context: Context, root: File, argv: List<String>, workspace: String, projects: String,
    guestCwd: String, guestEnv: Map<String, String>, isolatedProbe: Boolean = false,
    browserDirectory: File? = null,
    agentDataMounts: List<Pair<String, String>> = emptyList(),
    readOnlyMounts: List<SharedTools.Mount> = emptyList()
): LocalPtyLaunch {
    val executable = executorFiles(context, LinuxExecutor.BURROW).first()
    require(executable.isFile && executable.canExecute()) { "This command requires the packaged Burrow backend" }
    val scratch = LinuxSystemBindings.executorScratch(context.cacheDir, requireNotNull(root.parentFile).name)
    // Burrow discovers the same rootfs-local .l2s store as PRoot. Skip
    // creating it during isolated preflight probes on unowned rootfses.
    if (!isolatedProbe) {
        LinuxSystemBindings.ensureProotL2sStore(root)
    }
    val args = buildList {
        addAll(listOf("burrow", "-r", root.absolutePath))
        LinuxSystemBindings.deviceBinds(File("/dev")).forEach { addAll(listOf("-b", it)) }
        // Omit static /proc fallback overlays so Burrow's own dynamic
        // /proc/stat and /proc/loadavg synthesis takes effect.
        addAll(listOf("-b", "/proc"))
        if (!isolatedProbe) {
            addAll(listOf("-b", "$projects:$GUEST_PROJECTS"))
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
        LinuxExecutorMode.PROOT_NORMAL, LinuxExecutorMode.PROOT_COMPATIBLE -> LinuxExecutor.PROOT
        LinuxExecutorMode.BURROW_NORMAL -> LinuxExecutor.BURROW
        else -> LinuxExecutor.CREST
    }
    claimExecutorFormat(context, distro, root, executor)
    val workspace = request.workspace?.canonicalFile?.also {
        require(it.parentFile != null && it.isDirectory && it.canExecute() &&
            ':' !in it.path && '\n' !in it.path) { "Workspace cannot be mapped" }
    }?.path.orEmpty()
    val projects = sharedProjects(context)
    val activeProfile = AgentPersistentStorage.activeProfile(context)
    val agentMounts = runCatching {
        val (dataRoot, cacheRoot) = AgentPersistentStorage.prepareForLinuxLaunch(context, distro, activeProfile)
        val agyGemini = AgentPersistentStorage.hostAgyGeminiDir(context, activeProfile)
        val qwenDir = AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.QWEN, activeProfile)
        val kimiDir = AgentPersistentStorage.hostAgentDir(context, AgentPersistentStorage.AgentScope.KIMI, activeProfile)
        val sharedMemoryRoot = AgentPersistentStorage.hostMemoryRoot(context, activeProfile)
        // Ensure /root/.{gemini,qwen,kimi} and /root/.antigem/memory mountpoints exist before bind-mounting.
        LinuxRootfsIdentity.resolve(root, "/root")?.let { guestRootHome ->
            for (dotDir in listOf(".gemini", ".qwen", ".kimi", ".agclio", ".agclio/memory", ".antigem", ".antigem/memory")) {
                val mountPoint = File(guestRootHome, dotDir)
                if (Files.notExists(mountPoint.toPath(), NOFOLLOW_LINKS)) mountPoint.mkdirs()
            }
        }
        listOf(
            dataRoot.absolutePath to AgentPersistentStorage.GUEST_AGENT_DATA,
            cacheRoot.absolutePath to AgentPersistentStorage.GUEST_AGENT_CACHE,
            agyGemini.absolutePath to "/root/.gemini",
            qwenDir.absolutePath to "/root/.qwen",
            kimiDir.absolutePath to "/root/.kimi",
            sharedMemoryRoot.absolutePath to "/root/.agclio/memory",
            sharedMemoryRoot.absolutePath to "/root/.antigem/memory",
        )
    }.onFailure { failure ->
        android.util.Log.w("LinuxEnvironmentManager", "Persistent agent volume setup degraded", failure)
    }.getOrDefault(emptyList())
    // Executors rewrite hardlinks found in these bind sources into the
    // rootfs store, so remember every source. A later rootfs replacement
    // restores them while the backing still exists.
    rememberBindRoots(context, distro,
        listOf(File(projects)) + agentMounts.map { File(it.first) } +
            (if (workspace.isEmpty()) emptyList() else listOf(File(workspace))))
    val persistentEnv = if (agentMounts.isNotEmpty()) {
        val profileRoot = "${AgentPersistentStorage.GUEST_AGENT_DATA}/profiles/$activeProfile"
        mapOf(
            "XDG_CONFIG_HOME" to "$profileRoot/xdg/config",
            "XDG_DATA_HOME" to "$profileRoot/xdg/data",
            "XDG_STATE_HOME" to "$profileRoot/xdg/state",
            "XDG_CACHE_HOME" to AgentPersistentStorage.GUEST_AGENT_CACHE,
            "CODEX_HOME" to "$profileRoot/codex",
            "CLAUDE_CONFIG_DIR" to "$profileRoot/claude",
            "DSH_HOME" to "$profileRoot/dsh",
            "PASEO_HOME" to "$profileRoot/paseo",
            "CODEBUDDY_CONFIG_DIR" to "$profileRoot/codebuddy",
            "GH_CONFIG_DIR" to "$profileRoot/xdg/config/gh",
            "GIT_CONFIG_GLOBAL" to "$profileRoot/xdg/config/git/config",
        )
    } else emptyMap()
    val guestEnv = buildMap {
        putAll(systemProxy)
        putAll(LinuxHttpsProxy.environment(httpsProxy, request.environment))
        try {
            putAll(LinuxGuestCertificates.launchEnvironment(root, request.environment))
        } catch (failure: Exception) {
            android.util.Log.w("LinuxEnvironmentManager", "Guest CA fallback unavailable: " + failure.javaClass.simpleName)
        }
        put("HOME", "/root")
        putAll(persistentEnv)
        put("PATH", tools.path(GUEST_PATH))
        put("TERM", "xterm-256color")
        put("TMPDIR", "/tmp")
        putAll(sharedToolUserEnv(tools))
        tools.guestRoot(SharedTool.JAVA).takeIf(String::isNotEmpty)?.let { put("JAVA_HOME", it) }
        tools.guestRoot(SharedTool.GIT).takeIf(String::isNotEmpty)?.let {
            put("GIT_EXEC_PATH", "$it/libexec/git-core")
            put("GIT_TEMPLATE_DIR", "$it/share/git-core/templates")
            val bundledCa = File(root, "${it.removePrefix("/")}/ssl/cacert.pem")
            if (bundledCa.isFile && bundledCa.length() > 0L && bundledCa.canRead()) {
                put("GIT_SSL_CAINFO", "$it/ssl/cacert.pem")
            }
            val bundledLib = File(root, "${it.removePrefix("/")}/lib")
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
    // Use the same guest identity for both executors. IndependentLinux exposes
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
    if (mode == LinuxExecutorMode.PROOT_NORMAL || mode == LinuxExecutorMode.PROOT_COMPATIBLE) {
        return prootPlan(context, root, request.argv, workspace, projects, guestCwd,
            finalIdentity, mode == LinuxExecutorMode.PROOT_COMPATIBLE, distro.libc,
            browserDirectory = browserDirectory, agentDataMounts = agentMounts)
    }
    if (mode == LinuxExecutorMode.BURROW_NORMAL) {
        return burrowPlan(context, root, request.argv, workspace, projects, guestCwd,
            finalIdentity, browserDirectory = browserDirectory, agentDataMounts = agentMounts,
            readOnlyMounts = tools.mounts + tools.sdk?.mounts.orEmpty())
    }
    val crest = distro.crestExecutable(context)
    val useRewrite = mode == LinuxExecutorMode.CREST_NORMAL &&
        LinuxCompatibility.crestRewriteAvailable(context, distro, root)
    fun crestPlan(argv: List<String>, environment: Map<String, String>, cwd: String, mappedWorkspace: String): LocalPtyLaunch {
        val binds = buildList {
            add("$projects:$GUEST_PROJECTS")
            agentMounts.forEach { (hostPath, guestPath) -> add("$hostPath:$guestPath") }
            if (mappedWorkspace.isNotEmpty()) add("$mappedWorkspace:/workspace")
            browserDirectory?.let { add("${it.absolutePath}:${LinuxBrowserBridge.GUEST_DIR}") }
            (tools.mounts + tools.sdk?.mounts.orEmpty()).forEach { add("${it.source}:${it.guest}:ro") }
        }
        if (binds.size > CREST_MAX_BINDS || environment.size > CREST_MAX_ENV) {
            android.util.Log.e(
                "LinuxEnvironmentManager",
                "Crest static limit exceeded: binds=${binds.size}/$CREST_MAX_BINDS, env=${environment.size}/$CREST_MAX_ENV"
            )
        }
        validateCrestLimits(binds.size, environment.size)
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
