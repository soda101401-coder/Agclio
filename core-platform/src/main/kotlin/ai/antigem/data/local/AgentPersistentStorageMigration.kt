package ai.antigem.data.local

import ai.antigem.data.local.AgentPersistentStorage.AgentScope
import ai.antigem.data.local.AgentPersistentStorage.MigrationReceipt
import android.content.Context
import android.util.Log
import java.io.File
import java.nio.file.Files

internal fun AgentPersistentStorage.prepareForLinuxLaunchImpl(
    context: Context,
    distro: LinuxTerminalRuntime,
    profile: String = activeProfile(context),
): Pair<File, File> {
    val dataRoot = hostRoot(context)
    val cacheRoot = hostCacheRoot(context)
    val norm = normalizeProfile(profile)
    // Ensure all profile subdirectories exist before mounting.
    AgentScope.entries.filterNot { it == AgentScope.PASEO }.forEach { hostAgentDir(context, it, norm) }
    hostAgyGeminiDir(context, norm)
    hostXdgConfigDir(context, norm)
    hostXdgDataDir(context, norm)
    hostXdgStateDir(context, norm)
    hostOpenCodeConfigDir(context, norm)
    hostGhConfigDir(context, norm)
    hostCopilotConfigDir(context, norm)
    hostGitConfigDir(context, norm)

    val runtimeKey = "linux:${distro.container}"
    val rootfs = LinuxEnvironmentManager.rootfs(context, distro)
    val legacyHome = File(rootfs, "root")
    if (legacyHome.isDirectory) {
        migrateAdditionalCliConfigsIfNeeded(context, legacyHome, runtimeKey, norm)
    }
    ensureSharedMemoryMigrated(context, norm)
    val migrationsDir = ensurePrivateDir(File(dataRoot, "migrations"))
    if (isRuntimeMigrationDone(migrationsDir, runtimeKey, norm)) {
        return dataRoot to cacheRoot
    }
    var allOk = true
    if (legacyHome.isDirectory) {
        allOk = migrateLegacyHome(context, legacyHome, runtimeKey, norm) && allOk
    }
    val legacyPaseo = File(rootfs, "opt/agclio/services/paseo-${distro.container}/state")
    if (legacyPaseo.isDirectory) {
        val receipt = migrateDirectoryNonDestructive(
            context = context,
            sourceDir = legacyPaseo,
            targetDir = hostAgentDir(context, AgentScope.PASEO, norm),
            sourceKey = "$runtimeKey:paseo-service:$norm",
        )
        if (receipt?.verified == false) allOk = false
    }
    if (allOk) {
        markRuntimeMigrationDone(migrationsDir, runtimeKey, norm)
    }
    return dataRoot to cacheRoot
}

internal fun AgentPersistentStorage.ensureMigratedImpl(
    context: Context,
    runtime: RuntimeEnvironment,
    scope: AgentScope? = null,
    profile: String = activeProfile(context),
) {
    val norm = normalizeProfile(profile)
    val runtimeKey = when (runtime) {
        is RuntimeEnvironment.IndependentLinux -> "linux:${runtime.distro.container}"
        is RuntimeEnvironment.Termux -> "termux"
        else -> return
    }
    val legacyHome = when (runtime) {
        is RuntimeEnvironment.IndependentLinux -> File(LinuxEnvironmentManager.rootfs(context, runtime.distro), "root")
        is RuntimeEnvironment.Termux -> File(runtime.homePath)
        else -> return
    }
    if (legacyHome.isDirectory) {
        migrateAdditionalCliConfigsIfNeeded(context, legacyHome, runtimeKey, norm)
        migrateScopeFromHome(context, legacyHome, runtimeKey, AgentScope.MEMORY, norm)
    }
    val migrationsDir = ensurePrivateDir(File(hostRoot(context), "migrations"))
    if (isRuntimeMigrationDone(migrationsDir, runtimeKey, norm)) return
    if (!legacyHome.isDirectory) {
        if (runtime is RuntimeEnvironment.Termux) markRuntimeMigrationDone(migrationsDir, runtimeKey, norm)
        return
    }
    if (scope == null) {
        if (migrateLegacyHome(context, legacyHome, runtimeKey, norm)) {
            markRuntimeMigrationDone(migrationsDir, runtimeKey, norm)
        }
    } else {
        migrateScopeFromHome(context, legacyHome, runtimeKey, scope, norm)
    }
}

private fun AgentPersistentStorage.migrateAdditionalCliConfigsIfNeeded(
    context: Context,
    legacyHome: File,
    runtimeKey: String,
    profile: String,
): Boolean {
    val dirPairs = listOf(
        Triple(File(legacyHome, ".config/gh"), hostGhConfigDir(context, profile), "$runtimeKey:gh-config:$profile"),
        Triple(File(legacyHome, ".config/github-copilot"), hostCopilotConfigDir(context, profile), "$runtimeKey:copilot-config:$profile"),
        Triple(File(legacyHome, ".config/git"), hostGitConfigDir(context, profile), "$runtimeKey:git-config-dir:$profile"),
        Triple(File(legacyHome, ".codebuddy"), hostAgentDir(context, AgentScope.CODEBUDDY, profile), "$runtimeKey:codebuddy:$profile"),
        Triple(File(legacyHome, ".qwen"), hostAgentDir(context, AgentScope.QWEN, profile), "$runtimeKey:qwen:$profile"),
        Triple(File(legacyHome, ".kimi"), hostAgentDir(context, AgentScope.KIMI, profile), "$runtimeKey:kimi:$profile"),
    )
    var allOk = true
    for ((src, dst, key) in dirPairs) {
        if (!src.isDirectory || Files.isSymbolicLink(src.toPath())) continue
        if (migrateDirectoryNonDestructive(context, src, dst, key)?.verified == false) {
            allOk = false
        }
    }
    val legacyGitConfig = File(legacyHome, ".gitconfig")
    if (legacyGitConfig.isFile && !Files.isSymbolicLink(legacyGitConfig.toPath())) {
        val targetGitConfig = hostGitConfigFile(context, profile)
        if (migrateSingleFileNonDestructive(context, legacyGitConfig, targetGitConfig, "$runtimeKey:gitconfig:$profile")?.verified == false) {
            allOk = false
        }
    }
    return allOk
}

private fun AgentPersistentStorage.migrateLegacyHome(
    context: Context,
    legacyHome: File,
    runtimeKey: String,
    profile: String,
): Boolean {
    var allOk = true
    AgentScope.entries.forEach { scope ->
        if (!migrateScopeFromHome(context, legacyHome, runtimeKey, scope, profile)) {
            allOk = false
        }
    }
    return allOk
}

private fun AgentPersistentStorage.migrateScopeFromHome(
    context: Context,
    legacyHome: File,
    runtimeKey: String,
    scope: AgentScope,
    profile: String,
): Boolean = when (scope) {
    AgentScope.CODEX -> {
        val targetDir = hostAgentDir(context, AgentScope.CODEX, profile)
        val receipt = migrateDirectoryNonDestructive(
            context, File(legacyHome, ".codex"), targetDir, "$runtimeKey:codex:$profile",
        )
        if (receipt?.verified == true) {
            val canonicalGuest = if (runtimeKey.startsWith("linux:")) {
                "$GUEST_AGENT_DATA/profiles/$profile/codex"
            } else {
                targetDir.absolutePath
            }
            val legacyPrefixes = buildList {
                add("/root/.codex")
                add(File(legacyHome, ".codex").absolutePath)
            }.distinct()
            rewriteCodexStateRolloutPaths(targetDir, legacyPrefixes, canonicalGuest)
        }
        receipt?.verified != false
    }
    AgentScope.CLAUDE -> migrateDirectoryNonDestructive(
        context, File(legacyHome, ".claude"), hostAgentDir(context, AgentScope.CLAUDE, profile),
        "$runtimeKey:claude:$profile",
    )?.verified != false
    AgentScope.DSH -> migrateDirectoryNonDestructive(
        context, File(legacyHome, ".dsh"), hostAgentDir(context, AgentScope.DSH, profile),
        "$runtimeKey:dsh:$profile",
    )?.verified != false
    AgentScope.AGY -> migrateDirectoryNonDestructive(
        context, File(legacyHome, ".gemini"), hostAgyGeminiDir(context, profile),
        "$runtimeKey:agy:$profile",
    )?.verified != false
    AgentScope.PASEO -> {
        val legacyPaseo = File(legacyHome, ".paseo")
        if (!legacyPaseo.isDirectory) true
        else migrateDirectoryNonDestructive(
            context, legacyPaseo, hostAgentDir(context, AgentScope.PASEO, profile),
            "$runtimeKey:paseo-home:$profile",
        )?.verified != false
    }
    AgentScope.OPENCODE -> {
        val r1 = migrateDirectoryNonDestructive(
            context, File(legacyHome, ".config/opencode"),
            ensurePrivateDir(File(hostXdgConfigDir(context, profile), "opencode")),
            "$runtimeKey:opencode-config:$profile",
        )
        val r2 = migrateDirectoryNonDestructive(
            context, File(legacyHome, ".local/share/opencode"),
            ensurePrivateDir(File(hostXdgDataDir(context, profile), "opencode")),
            "$runtimeKey:opencode-data:$profile",
        )
        val r3 = migrateDirectoryNonDestructive(
            context, File(legacyHome, ".local/state/opencode"),
            ensurePrivateDir(File(hostXdgStateDir(context, profile), "opencode")),
            "$runtimeKey:opencode-state:$profile",
        )
        val r4 = migrateDirectoryNonDestructive(
            context, File(legacyHome, ".antigem_bridge/opencode"),
            hostOpenCodeConfigDir(context, profile),
            "$runtimeKey:opencode-bridge:$profile",
        )
        listOf(r1, r2, r3, r4).none { it?.verified == false }
    }
    AgentScope.CODEBUDDY -> migrateDirectoryNonDestructive(
        context, File(legacyHome, ".codebuddy"), hostAgentDir(context, AgentScope.CODEBUDDY, profile),
        "$runtimeKey:codebuddy:$profile",
    )?.verified != false
    AgentScope.QWEN -> migrateDirectoryNonDestructive(
        context, File(legacyHome, ".qwen"), hostAgentDir(context, AgentScope.QWEN, profile),
        "$runtimeKey:qwen:$profile",
    )?.verified != false
    AgentScope.KIMI -> migrateDirectoryNonDestructive(
        context, File(legacyHome, ".kimi"), hostAgentDir(context, AgentScope.KIMI, profile),
        "$runtimeKey:kimi:$profile",
    )?.verified != false
    AgentScope.MEMORY -> {
        val r0 = migrateDirectoryNonDestructive(
            context, File(legacyHome, ".agclio/memory"), hostMemoryRoot(context, profile),
            "$runtimeKey:shared-memory-agclio:$profile",
        )
        val r1 = migrateDirectoryNonDestructive(
            context, File(legacyHome, ".antigem/memory"), hostMemoryRoot(context, profile),
            "$runtimeKey:shared-memory:$profile",
        )
        val r2 = migrateDirectoryNonDestructive(
            context, File(legacyHome, ".antigem_bridge/memory"), hostMemoryBridgeStateDir(context, profile),
            "$runtimeKey:shared-memory-state:$profile",
        )
        r0?.verified != false && r1?.verified != false && r2?.verified != false
    }
    AgentScope.CONVERSATIONS -> true
}

internal fun AgentPersistentStorage.ensureSharedMemoryMigratedImpl(
    context: Context,
    profile: String = activeProfile(context),
) {
    val norm = normalizeProfile(profile)
    hostMemoryRoot(context, norm)
    hostMemoryBridgeStateDir(context, norm)
    val filesRoot = context.applicationContext.filesDir
    val termuxHome = File(filesRoot, "home")
    if (termuxHome.isDirectory) {
        migrateScopeFromHome(context, termuxHome, "termux", AgentScope.MEMORY, norm)
    }
    val runtimesDir = File(filesRoot, "linux-runtimes")
    runtimesDir.listFiles()
        ?.filter { it.isDirectory && it.name.startsWith("agclio-") }
        ?.sortedBy { it.name }
        ?.forEach { distroDir ->
            val legacyHome = File(distroDir, "rootfs/root")
            if (legacyHome.isDirectory) {
                migrateScopeFromHome(context, legacyHome, "linux:${distroDir.name}", AgentScope.MEMORY, norm)
            }
        }
}

internal fun AgentPersistentStorage.migrateDirectoryNonDestructiveImpl(
    context: Context,
    sourceDir: File,
    targetDir: File,
    sourceKey: String,
): MigrationReceipt? {
    if (completedMigrations.containsKey(sourceKey)) return null
    if (!sourceDir.isDirectory || Files.isSymbolicLink(sourceDir.toPath())) return null
    val sourceCanonical = runCatching { sourceDir.canonicalFile }.getOrNull() ?: return null
    val targetCanonical = runCatching { ensurePrivateDir(targetDir).canonicalFile }.getOrNull() ?: return null
    if (sourceCanonical == targetCanonical) {
        completedMigrations[sourceKey] = true
        return null
    }

    val receiptFile = migrationReceiptFile(context, sourceKey)
    if (isReceiptVerified(receiptFile)) {
        completedMigrations[sourceKey] = true
        return null
    }

    return synchronized(migrationLock) {
        if (completedMigrations.containsKey(sourceKey) || isReceiptVerified(receiptFile)) {
            completedMigrations[sourceKey] = true
            return@synchronized null
        }
        val lockFile = File(ensurePrivateDir(File(hostRoot(context), "locks")), "migration-${sha256Hex(sourceKey).take(16)}.lock")
        val receipt = migrateTreeNonDestructive(
            sourceDir = sourceCanonical,
            targetDir = targetCanonical,
            receiptFile = receiptFile,
            lockFile = lockFile,
            onFailure = { failure ->
                runCatching {
                    Log.w(TAG, "Non-destructive migration failed for $sourceKey (original data preserved): ${failure.message}")
                }
            },
        )
        if (receipt?.verified == true) {
            completedMigrations[sourceKey] = true
        }
        receipt
    }
}

internal fun AgentPersistentStorage.migrateSingleFileNonDestructiveImpl(
    context: Context,
    sourceFile: File,
    targetFile: File,
    sourceKey: String,
): MigrationReceipt? {
    if (completedMigrations.containsKey(sourceKey)) return null
    if (!sourceFile.isFile || Files.isSymbolicLink(sourceFile.toPath())) return null
    val sourceCanonical = runCatching { sourceFile.canonicalFile }.getOrNull() ?: return null
    val targetParent = targetFile.parentFile ?: return null
    val targetCanonical = File(runCatching { ensurePrivateDir(targetParent).canonicalFile }.getOrNull() ?: return null, targetFile.name)
    if (sourceCanonical == targetCanonical) {
        completedMigrations[sourceKey] = true
        return null
    }

    val receiptFile = migrationReceiptFile(context, sourceKey)
    if (isReceiptVerified(receiptFile)) {
        completedMigrations[sourceKey] = true
        return null
    }

    return synchronized(migrationLock) {
        if (completedMigrations.containsKey(sourceKey) || isReceiptVerified(receiptFile)) {
            completedMigrations[sourceKey] = true
            return@synchronized null
        }
        val lockFile = File(ensurePrivateDir(File(hostRoot(context), "locks")), "migration-${sha256Hex(sourceKey).take(16)}.lock")
        val receipt = migrateFileNonDestructive(
            sourceFile = sourceCanonical,
            targetFile = targetCanonical,
            receiptFile = receiptFile,
            lockFile = lockFile,
            onFailure = { failure ->
                runCatching {
                    Log.w(TAG, "Non-destructive file migration failed for $sourceKey (original data preserved): ${failure.message}")
                }
            },
        )
        if (receipt?.verified == true) {
            completedMigrations[sourceKey] = true
        }
        receipt
    }
}

private fun AgentPersistentStorage.migrationReceiptFile(context: Context, sourceKey: String): File {
    val dir = ensurePrivateDir(File(hostRoot(context), "migrations"))
    return File(dir, "${sha256Hex(sourceKey).take(32)}.json")
}
