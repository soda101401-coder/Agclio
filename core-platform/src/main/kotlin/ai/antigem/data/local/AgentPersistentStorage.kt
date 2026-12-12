package ai.antigem.data.local

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Unified persistent storage root for Agent native data, decoupled from Linux rootfs,
 * executor choice (PRoot/Crest), CLI installs, and temporary caches.
 *
 * Host layout (Android private filesDir — survives cache clear, distro reinstall, executor switch):
 * - `<filesDir>/agent-data/profiles/<profile>/codex`       -> `CODEX_HOME`
 * - `<filesDir>/agent-data/profiles/<profile>/claude`      -> `CLAUDE_CONFIG_DIR`
 * - `<filesDir>/agent-data/profiles/<profile>/dsh`         -> `DSH_HOME`
 * - `<filesDir>/agent-data/profiles/<profile>/paseo`       -> `PASEO_HOME`
 * - `<filesDir>/agent-data/profiles/<profile>/agy-home/.gemini` -> bind-mounted to `/root/.gemini` in Linux
 * - `<filesDir>/agent-data/profiles/<profile>/xdg/{config,data,state}` -> `XDG_{CONFIG,DATA,STATE}_HOME`
 *
 * Reclaimable CLI cache layout (Android cacheDir — safe to clear and rebuild):
 * - `<cacheDir>/agent-xdg-cache` -> `XDG_CACHE_HOME` & `NODE_COMPILE_CACHE`
 *
 * Independent Linux guests always mount these at canonical fixed paths (`/opt/agclio/agent-data`
 * and `/opt/agclio/agent-cache`) so absolute paths recorded by upstream CLIs (e.g. Codex SQLite
 * rollout paths) remain valid across distros and PRoot/Crest switches.
 */
object AgentPersistentStorage {
    private const val TAG = "AgentPersistentStorage"
    const val HOST_DIR_NAME = "agent-data"
    const val HOST_CACHE_DIR_NAME = "agent-xdg-cache"
    const val GUEST_AGENT_DATA = "/opt/agclio/agent-data"
    const val GUEST_AGENT_CACHE = "/opt/agclio/agent-cache"
    const val ACP_TOOLS_DIR_NAME = "acp-tools"
    const val DEFAULT_PROFILE = "default"
    private const val PREFS_NAME = "agent_persistent_storage"
    private const val KEY_ACTIVE_PROFILE = "active_profile"
    private const val OPENCODE_CONFIG_SUBDIR = "opencode-agclio"
    private const val DSH_NODE_CACHE_SUBDIR = "dsh-node-compile-cache"
    private const val PASEO_NODE_CACHE_SUBDIR = "paseo-node-compile-cache"
    private const val CLAUDE_NODE_CACHE_SUBDIR = "claude-node-compile-cache"
    private val PROFILE_PATTERN = Regex("[a-z0-9][a-z0-9_-]{0,47}")
    private val SQLITE_SIDECAR_SUFFIXES = listOf("-wal", "-shm", "-journal")

    enum class AgentScope(val dirName: String) {
        CODEX("codex"),
        CLAUDE("claude"),
        DSH("dsh"),
        PASEO("paseo"),
        AGY("agy-home"),
        OPENCODE("xdg"),
        CODEBUDDY("codebuddy"),
        QWEN("qwen"),
        KIMI("kimi"),
        MEMORY("memory"),
        CONVERSATIONS("conversations"),
    }

    data class MigrationReceipt(
        val sourcePath: String,
        val targetPath: String,
        val copiedFiles: Int,
        val skippedFiles: Int,
        val totalBytes: Long,
        val verified: Boolean,
        val sourcePreserved: Boolean,
        val migratedAt: Long,
    )

    private val migrationLock = Any()
    private val completedMigrations = ConcurrentHashMap<String, Boolean>()
    private val completedRuntimeMigrations = ConcurrentHashMap<String, Boolean>()

    /**
     * All Independent Linux distros share the same app-owned `/opt/agclio/agent-data`
     * persistent storage profile, so an idle historical session recorded under one
     * `app:linux:<distro>` runtime can be adopted by another active `app:linux:<distro>`
     * runtime without cross-adopting Termux or Android-native runtimes.
     */
    fun isIndependentLinuxRuntimeId(runtimeId: String?): Boolean =
        runtimeId != null && runtimeId.startsWith("app:linux:")

    fun canAdoptHistoricalSession(recordedRuntimeId: String?, targetRuntimeId: String?): Boolean {
        if (targetRuntimeId.isNullOrBlank()) return false
        if (recordedRuntimeId.isNullOrBlank()) return true
        if (recordedRuntimeId == targetRuntimeId) return true
        return isIndependentLinuxRuntimeId(recordedRuntimeId) &&
            isIndependentLinuxRuntimeId(targetRuntimeId)
    }

    fun normalizeProfile(profile: String?): String {
        val candidate = profile?.trim()?.lowercase().orEmpty()
        if (candidate.isEmpty()) return DEFAULT_PROFILE
        require(PROFILE_PATTERN.matches(candidate)) { "Invalid agent storage profile: $profile" }
        return candidate
    }

    /** Active storage profile for isolating native Agent state, logins, and configs. */
    fun activeProfile(context: Context): String = runCatching {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_PROFILE, DEFAULT_PROFILE)
        normalizeProfile(raw)
    }.getOrDefault(DEFAULT_PROFILE)

    /** Persist active storage profile synchronously; callers should stop running CLIs before switching. */
    fun setActiveProfile(context: Context, profile: String): String {
        val norm = normalizeProfile(profile)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACTIVE_PROFILE, norm)
            .commit()
        return norm
    }

    /** Root directory of decoupled persistent Agent data under Android `filesDir`. */
    fun hostRoot(context: Context): File =
        ensurePrivateDir(File(context.applicationContext.filesDir, HOST_DIR_NAME))

    /** Root directory of rebuildable Agent XDG cache under Android `cacheDir`. */
    fun hostCacheRoot(context: Context): File =
        ensurePrivateDir(File(context.applicationContext.cacheDir, HOST_CACHE_DIR_NAME))

    fun hostProfileRoot(context: Context, profile: String = activeProfile(context)): File =
        ensurePrivateDir(File(ensurePrivateDir(File(hostRoot(context), "profiles")), normalizeProfile(profile)))

    fun hostAgentDir(context: Context, scope: AgentScope, profile: String = activeProfile(context)): File =
        ensurePrivateDir(File(hostProfileRoot(context, profile), scope.dirName))

    fun hostAgyHome(context: Context, profile: String = activeProfile(context)): File {
        val home = hostAgentDir(context, AgentScope.AGY, profile)
        ensurePrivateDir(File(home, ".gemini"))
        return home
    }

    fun hostAgyGeminiDir(context: Context, profile: String = activeProfile(context)): File =
        ensurePrivateDir(File(hostAgyHome(context, profile), ".gemini"))

    fun hostXdgConfigDir(context: Context, profile: String = activeProfile(context)): File =
        ensurePrivateDir(File(hostAgentDir(context, AgentScope.OPENCODE, profile), "config"))

    fun hostXdgDataDir(context: Context, profile: String = activeProfile(context)): File =
        ensurePrivateDir(File(hostAgentDir(context, AgentScope.OPENCODE, profile), "data"))

    fun hostXdgStateDir(context: Context, profile: String = activeProfile(context)): File =
        ensurePrivateDir(File(hostAgentDir(context, AgentScope.OPENCODE, profile), "state"))

    fun hostOpenCodeConfigDir(context: Context, profile: String = activeProfile(context)): File =
        ensurePrivateDir(File(hostXdgConfigDir(context, profile), OPENCODE_CONFIG_SUBDIR))

    fun hostGhConfigDir(context: Context, profile: String = activeProfile(context)): File =
        ensurePrivateDir(File(hostXdgConfigDir(context, profile), "gh"))

    fun hostCopilotConfigDir(context: Context, profile: String = activeProfile(context)): File =
        ensurePrivateDir(File(hostXdgConfigDir(context, profile), "github-copilot"))

    fun hostGitConfigDir(context: Context, profile: String = activeProfile(context)): File =
        ensurePrivateDir(File(hostXdgConfigDir(context, profile), "git"))

    fun hostGitConfigFile(context: Context, profile: String = activeProfile(context)): File =
        File(hostGitConfigDir(context, profile), "config")

    /** App-owned persistent HOME root for cross-environment shared memory (`~/.antigem/memory` & bridge state). */
    fun hostMemoryHome(context: Context, profile: String = activeProfile(context)): File =
        hostAgentDir(context, AgentScope.MEMORY, profile)

    /** App-owned persistent directory for cross-environment unified conversation mirror & handoff. */
    fun hostConversationsDir(context: Context, profile: String = activeProfile(context)): File =
        hostAgentDir(context, AgentScope.CONVERSATIONS, profile)

    fun hostMemoryRoot(context: Context, profile: String = activeProfile(context)): File =
        ensurePrivateDir(File(ensurePrivateDir(File(hostMemoryHome(context, profile), ".antigem")), "memory"))

    fun hostMemoryBridgeStateDir(context: Context, profile: String = activeProfile(context)): File =
        ensurePrivateDir(File(ensurePrivateDir(File(hostMemoryHome(context, profile), ".antigem_bridge")), "memory"))

    fun hostDshNodeCompileCacheDir(context: Context): File =
        ensurePrivateDir(File(hostCacheRoot(context), DSH_NODE_CACHE_SUBDIR))

    fun hostPaseoNodeCompileCacheDir(context: Context): File =
        ensurePrivateDir(File(hostCacheRoot(context), PASEO_NODE_CACHE_SUBDIR))

    fun hostClaudeNodeCompileCacheDir(context: Context): File =
        ensurePrivateDir(File(hostCacheRoot(context), CLAUDE_NODE_CACHE_SUBDIR))

    /**
     * Shared root for managed third-party ACP registry installations (binaries, npx/uvx tools).
     * Stored outside per-distro rootfs and outside per-profile state so installed ACP agents
     * survive distro switches, rootfs reinstalls, and profile switches.
     */
    fun hostAcpToolsRoot(context: Context): File =
        ensurePrivateDir(File(hostRoot(context), ACP_TOOLS_DIR_NAME))

    fun guestAcpToolsRoot(context: Context, runtime: RuntimeEnvironment): String {
        val hostDir = hostAcpToolsRoot(context)
        return when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> "$GUEST_AGENT_DATA/$ACP_TOOLS_DIR_NAME"
            is RuntimeEnvironment.Termux, is RuntimeEnvironment.Native -> hostDir.absolutePath
            else -> "${runtime.homePath.trimEnd('/')}/.agclio/acp"
        }
    }

    fun guestProfileRoot(context: Context, runtime: RuntimeEnvironment, profile: String = activeProfile(context)): String {
        val norm = normalizeProfile(profile)
        return when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> "$GUEST_AGENT_DATA/profiles/$norm"
            else -> hostProfileRoot(context, norm).absolutePath
        }
    }

    fun guestAgentDir(
        context: Context,
        runtime: RuntimeEnvironment,
        scope: AgentScope,
        profile: String = activeProfile(context),
    ): String = when (runtime) {
        is RuntimeEnvironment.IndependentLinux -> "${guestProfileRoot(context, runtime, profile)}/${scope.dirName}"
        else -> hostAgentDir(context, scope, profile).absolutePath
    }

    fun guestXdgConfigDir(context: Context, runtime: RuntimeEnvironment, profile: String = activeProfile(context)): String =
        when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> "${guestAgentDir(context, runtime, AgentScope.OPENCODE, profile)}/config"
            else -> hostXdgConfigDir(context, profile).absolutePath
        }

    fun guestXdgDataDir(context: Context, runtime: RuntimeEnvironment, profile: String = activeProfile(context)): String =
        when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> "${guestAgentDir(context, runtime, AgentScope.OPENCODE, profile)}/data"
            else -> hostXdgDataDir(context, profile).absolutePath
        }

    fun guestXdgStateDir(context: Context, runtime: RuntimeEnvironment, profile: String = activeProfile(context)): String =
        when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> "${guestAgentDir(context, runtime, AgentScope.OPENCODE, profile)}/state"
            else -> hostXdgStateDir(context, profile).absolutePath
        }

    fun guestXdgCacheDir(context: Context, runtime: RuntimeEnvironment): String =
        when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> GUEST_AGENT_CACHE
            else -> hostCacheRoot(context).absolutePath
        }

    fun guestOpenCodeConfigFile(
        context: Context,
        runtime: RuntimeEnvironment,
        profile: String = activeProfile(context),
    ): String {
        hostOpenCodeConfigDir(context, profile)
        return "${guestXdgConfigDir(context, runtime, profile)}/$OPENCODE_CONFIG_SUBDIR/opencode.json"
    }

    fun guestGhConfigDir(
        context: Context,
        runtime: RuntimeEnvironment,
        profile: String = activeProfile(context),
    ): String {
        hostGhConfigDir(context, profile)
        return "${guestXdgConfigDir(context, runtime, profile)}/gh"
    }

    fun guestGitConfigFile(
        context: Context,
        runtime: RuntimeEnvironment,
        profile: String = activeProfile(context),
    ): String {
        hostGitConfigDir(context, profile)
        return "${guestXdgConfigDir(context, runtime, profile)}/git/config"
    }

    fun guestDshNodeCompileCacheDir(context: Context, runtime: RuntimeEnvironment): String {
        hostDshNodeCompileCacheDir(context)
        return "${guestXdgCacheDir(context, runtime)}/$DSH_NODE_CACHE_SUBDIR"
    }

    fun guestPaseoNodeCompileCacheDir(context: Context, runtime: RuntimeEnvironment): String {
        hostPaseoNodeCompileCacheDir(context)
        return "${guestXdgCacheDir(context, runtime)}/$PASEO_NODE_CACHE_SUBDIR"
    }

    fun guestClaudeNodeCompileCacheDir(context: Context, runtime: RuntimeEnvironment): String {
        hostClaudeNodeCompileCacheDir(context)
        return "${guestXdgCacheDir(context, runtime)}/$CLAUDE_NODE_CACHE_SUBDIR"
    }

    /** Standard XDG Base Directory environment variables for the target runtime. */
    fun guestXdgEnvironment(
        context: Context,
        runtime: RuntimeEnvironment,
        profile: String = activeProfile(context),
    ): Map<String, String> = mapOf(
        "XDG_CONFIG_HOME" to guestXdgConfigDir(context, runtime, profile),
        "XDG_DATA_HOME" to guestXdgDataDir(context, runtime, profile),
        "XDG_STATE_HOME" to guestXdgStateDir(context, runtime, profile),
        "XDG_CACHE_HOME" to guestXdgCacheDir(context, runtime),
    )

    /** Full native persistent environment variables injected into Linux/Termux processes. */
    fun guestAgentEnvironment(
        context: Context,
        runtime: RuntimeEnvironment,
        profile: String = activeProfile(context),
    ): Map<String, String> = guestXdgEnvironment(context, runtime, profile) + mapOf(
        "CODEX_HOME" to guestAgentDir(context, runtime, AgentScope.CODEX, profile),
        "CLAUDE_CONFIG_DIR" to guestAgentDir(context, runtime, AgentScope.CLAUDE, profile),
        "DSH_HOME" to guestAgentDir(context, runtime, AgentScope.DSH, profile),
        "PASEO_HOME" to guestAgentDir(context, runtime, AgentScope.PASEO, profile),
        "CODEBUDDY_CONFIG_DIR" to guestAgentDir(context, runtime, AgentScope.CODEBUDDY, profile),
        "GH_CONFIG_DIR" to guestGhConfigDir(context, runtime, profile),
        "GIT_CONFIG_GLOBAL" to guestGitConfigFile(context, runtime, profile),
    )

    /**
     * Prepare persistent directories and perform idempotent non-destructive migration from a Linux
     * distro's legacy `/root` before bind-mounting `/opt/agclio/agent-data`, `/opt/agclio/agent-cache`,
     * and `/root/.gemini`.
     */
    fun prepareForLinuxLaunch(
        context: Context,
        distro: LinuxTerminalRuntime,
        profile: String = activeProfile(context),
    ): Pair<File, File> {
        val dataRoot = hostRoot(context)
        val cacheRoot = hostCacheRoot(context)
        val norm = normalizeProfile(profile)
        // Ensure all profile subdirectories exist before mounting.
        AgentScope.entries.forEach { hostAgentDir(context, it, norm) }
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

    /** Idempotent non-destructive migration for Termux or Linux runtime on demand; O(1) no-op once done. */
    fun ensureMigrated(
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

    private fun migrateAdditionalCliConfigsIfNeeded(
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

    private fun migrateLegacyHome(context: Context, legacyHome: File, runtimeKey: String, profile: String): Boolean {
        var allOk = true
        AgentScope.entries.forEach { scope ->
            if (!migrateScopeFromHome(context, legacyHome, runtimeKey, scope, profile)) {
                allOk = false
            }
        }
        return allOk
    }

    private fun migrateScopeFromHome(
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

    /**
     * Non-destructively migrates legacy `.antigem/memory` and `.antigem_bridge/memory` from all
     * installed Linux distro rootfs homes and Termux home into the app-owned shared memory store.
     * O(1) no-op once each legacy source has a verified migration receipt.
     */
    fun ensureSharedMemoryMigrated(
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

    /**
     * Lossless, non-destructive directory migration:
     * 1. Never deletes or modifies any source file.
     * 2. Never overwrites any already-existing target file (preserving newer persistent data).
     * 3. Copies each file atomically via temp file + rename and verifies byte length + SHA-256.
     * 4. Writes a verified receipt only after every copied file passes checksum verification.
     */
    fun migrateDirectoryNonDestructive(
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

    /**
     * Lossless, non-destructive single-file migration (e.g. legacy `~/.gitconfig` -> `xdg/config/git/config`).
     * Never modifies the source and never overwrites an already-existing target file.
     */
    fun migrateSingleFileNonDestructive(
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

    internal fun migrateFileNonDestructive(
        sourceFile: File,
        targetFile: File,
        receiptFile: File,
        lockFile: File,
        onFailure: ((Exception) -> Unit)? = null,
    ): MigrationReceipt? {
        if (!sourceFile.isFile || Files.isSymbolicLink(sourceFile.toPath())) return null
        val sourceCanonical = runCatching { sourceFile.canonicalFile }.getOrNull() ?: return null
        val targetParent = targetFile.parentFile ?: return null
        val targetCanonical = File(runCatching { ensurePrivateDir(targetParent).canonicalFile }.getOrNull() ?: return null, targetFile.name)
        if (sourceCanonical == targetCanonical) return null

        return withLockFile(lockFile) {
            if (isReceiptVerified(receiptFile)) return@withLockFile null
            val src = sourceCanonical.toPath()
            val dst = targetCanonical.toPath()
            try {
                var copied = 0
                var skipped = 0
                var totalBytes = 0L
                val verified = if (Files.exists(dst, NOFOLLOW_LINKS)) {
                    skipped = 1
                    true
                } else {
                    val temp = Files.createTempFile(targetCanonical.parentFile.toPath(), ".agclio-mig-", ".tmp")
                    try {
                        val srcDigest = copyWithSha256(src, temp)
                        val dstDigest = fileSha256(temp)
                        if (srcDigest != dstDigest || Files.size(temp) != Files.size(src)) {
                            throw IOException("Migration checksum mismatch for ${sourceCanonical.name}")
                        }
                        Files.move(temp, dst, ATOMIC_MOVE, REPLACE_EXISTING)
                        runCatching { Files.setLastModifiedTime(dst, Files.getLastModifiedTime(src, NOFOLLOW_LINKS)) }
                        copied = 1
                        totalBytes = Files.size(dst)
                        Files.isRegularFile(dst, NOFOLLOW_LINKS) &&
                            Files.size(dst) == Files.size(src) &&
                            fileSha256(dst) == fileSha256(src)
                    } finally {
                        runCatching { Files.deleteIfExists(temp) }
                    }
                }
                val receipt = MigrationReceipt(
                    sourcePath = sourceCanonical.absolutePath,
                    targetPath = targetCanonical.absolutePath,
                    copiedFiles = copied,
                    skippedFiles = skipped,
                    totalBytes = totalBytes,
                    verified = verified,
                    sourcePreserved = true,
                    migratedAt = System.currentTimeMillis(),
                )
                writeReceiptAtomically(receiptFile, receipt)
                receipt
            } catch (failure: Exception) {
                onFailure?.invoke(failure)
                val failedReceipt = MigrationReceipt(
                    sourcePath = sourceCanonical.absolutePath,
                    targetPath = targetCanonical.absolutePath,
                    copiedFiles = 0,
                    skippedFiles = 0,
                    totalBytes = 0L,
                    verified = false,
                    sourcePreserved = true,
                    migratedAt = System.currentTimeMillis(),
                )
                runCatching { writeReceiptAtomically(receiptFile, failedReceipt) }
                failedReceipt
            }
        }
    }

    /** Advisory cross-process file lock for coordinating concurrent writes to persistent Agent data. */
    fun <T> withAgentLock(
        context: Context,
        scope: AgentScope,
        profile: String = activeProfile(context),
        action: () -> T,
    ): T = withFileLock(context, "${scope.dirName}-${normalizeProfile(profile)}", action)

    private fun <T> withFileLock(context: Context, lockName: String, action: () -> T): T {
        val locksDir = ensurePrivateDir(File(hostRoot(context), "locks"))
        val lockFile = File(locksDir, "$lockName.lock")
        RandomAccessFile(lockFile, "rw").use { raf ->
            val channel: FileChannel = raf.channel
            var lock: FileLock? = null
            try {
                lock = channel.lock()
                return action()
            } finally {
                runCatching { lock?.release() }
            }
        }
    }

    private fun migrationReceiptFile(context: Context, sourceKey: String): File {
        val dir = ensurePrivateDir(File(hostRoot(context), "migrations"))
        return File(dir, "${sha256Hex(sourceKey).take(32)}.json")
    }

    internal fun migrateTreeNonDestructive(
        sourceDir: File,
        targetDir: File,
        receiptFile: File,
        lockFile: File,
        onFailure: ((Exception) -> Unit)? = null,
    ): MigrationReceipt? {
        if (!sourceDir.isDirectory || Files.isSymbolicLink(sourceDir.toPath())) return null
        val sourceCanonical = runCatching { sourceDir.canonicalFile }.getOrNull() ?: return null
        val targetCanonical = runCatching { ensurePrivateDir(targetDir).canonicalFile }.getOrNull() ?: return null
        if (sourceCanonical == targetCanonical) return null

        return withLockFile(lockFile) {
            if (isReceiptVerified(receiptFile)) return@withLockFile null
            val sourceRoot = sourceCanonical.toPath()
            val targetRoot = targetCanonical.toPath()
            var copied = 0
            var skipped = 0
            var totalBytes = 0L
            val copiedPairs = mutableListOf<Pair<Path, Path>>()
            val copiedRelPaths = HashSet<Path>()
            val skippedRelPaths = HashSet<Path>()
            val deferredSidecars = mutableListOf<Triple<Path, Path, BasicFileAttributes>>()

            fun copyRegularFile(file: Path, rel: Path, attrs: BasicFileAttributes) {
                val dest = targetRoot.resolve(rel)
                if (Files.exists(dest, NOFOLLOW_LINKS)) {
                    skipped++
                    skippedRelPaths.add(rel)
                    return
                }
                dest.parent?.let { if (Files.notExists(it, NOFOLLOW_LINKS)) Files.createDirectories(it) }
                val temp = Files.createTempFile(dest.parent, ".agclio-mig-", ".tmp")
                try {
                    val srcDigest = copyWithSha256(file, temp)
                    val destDigest = fileSha256(temp)
                    if (srcDigest != destDigest || Files.size(temp) != Files.size(file)) {
                        throw IOException("Migration checksum mismatch for $rel")
                    }
                    Files.move(temp, dest, ATOMIC_MOVE, REPLACE_EXISTING)
                    runCatching { Files.setLastModifiedTime(dest, attrs.lastModifiedTime()) }
                    copied++
                    totalBytes += Files.size(dest)
                    copiedPairs.add(file to dest)
                    copiedRelPaths.add(rel)
                } finally {
                    runCatching { Files.deleteIfExists(temp) }
                }
            }

            try {
                Files.walkFileTree(sourceRoot, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                        val rel = sourceRoot.relativize(dir)
                        val dest = if (rel.toString().isEmpty()) targetRoot else targetRoot.resolve(rel)
                        if (Files.notExists(dest, NOFOLLOW_LINKS)) {
                            Files.createDirectories(dest)
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                        val rel = sourceRoot.relativize(file)
                        // Defer SQLite sidecars (-wal/-shm/-journal) until after their base DB is resolved
                        // so we never graft a legacy sidecar onto an already-existing target database.
                        if (sqliteBasePath(rel) != null) {
                            deferredSidecars.add(Triple(file, rel, attrs))
                            return FileVisitResult.CONTINUE
                        }
                        copyRegularFile(file, rel, attrs)
                        return FileVisitResult.CONTINUE
                    }
                })

                for ((sidecarFile, sidecarRel, sidecarAttrs) in deferredSidecars) {
                    val baseRel = sqliteBasePath(sidecarRel) ?: continue
                    val targetBase = targetRoot.resolve(baseRel)
                    val targetAlreadyHadBase = baseRel in skippedRelPaths ||
                        (baseRel !in copiedRelPaths && Files.exists(targetBase, NOFOLLOW_LINKS))
                    if (targetAlreadyHadBase) {
                        skipped++
                        continue
                    }
                    copyRegularFile(sidecarFile, sidecarRel, sidecarAttrs)
                }

                val allVerified = copiedPairs.all { (src, dst) ->
                    Files.isRegularFile(dst, NOFOLLOW_LINKS) &&
                        Files.size(dst) == Files.size(src) &&
                        fileSha256(dst) == fileSha256(src)
                }
                val receipt = MigrationReceipt(
                    sourcePath = sourceCanonical.absolutePath,
                    targetPath = targetCanonical.absolutePath,
                    copiedFiles = copied,
                    skippedFiles = skipped,
                    totalBytes = totalBytes,
                    verified = allVerified,
                    sourcePreserved = true,
                    migratedAt = System.currentTimeMillis(),
                )
                writeReceiptAtomically(receiptFile, receipt)
                receipt
            } catch (failure: Exception) {
                onFailure?.invoke(failure)
                val failedReceipt = MigrationReceipt(
                    sourcePath = sourceCanonical.absolutePath,
                    targetPath = targetCanonical.absolutePath,
                    copiedFiles = copied,
                    skippedFiles = skipped,
                    totalBytes = totalBytes,
                    verified = false,
                    sourcePreserved = true,
                    migratedAt = System.currentTimeMillis(),
                )
                runCatching { writeReceiptAtomically(receiptFile, failedReceipt) }
                failedReceipt
            }
        }
    }

    private fun <T> withLockFile(lockFile: File, action: () -> T): T {
        lockFile.parentFile?.let(::ensurePrivateDir)
        RandomAccessFile(lockFile, "rw").use { raf ->
            val channel: FileChannel = raf.channel
            var lock: FileLock? = null
            try {
                lock = channel.lock()
                return action()
            } finally {
                runCatching { lock?.release() }
            }
        }
    }

    internal fun sqliteBasePath(relativePath: Path): Path? {
        val name = relativePath.fileName?.toString() ?: return null
        val suffix = SQLITE_SIDECAR_SUFFIXES.firstOrNull { name.endsWith(it) && name.length > it.length }
            ?: return null
        val baseName = name.removeSuffix(suffix)
        return relativePath.parent?.resolve(baseName) ?: relativePath.fileSystem.getPath(baseName)
    }

    internal fun runtimeMigrationDoneFile(migrationsDir: File, runtimeKey: String, profile: String): File =
        File(migrationsDir, "done-${sha256Hex("$runtimeKey:$profile").take(24)}.ok")

    internal fun isRuntimeMigrationDone(migrationsDir: File, runtimeKey: String, profile: String): Boolean {
        val key = "$runtimeKey:$profile"
        if (completedRuntimeMigrations[key] == true) return true
        val done = runtimeMigrationDoneFile(migrationsDir, runtimeKey, profile).isFile
        if (done) completedRuntimeMigrations[key] = true
        return done
    }

    internal fun markRuntimeMigrationDone(migrationsDir: File, runtimeKey: String, profile: String) {
        ensurePrivateDir(migrationsDir)
        val marker = runtimeMigrationDoneFile(migrationsDir, runtimeKey, profile)
        val temp = Files.createTempFile(migrationsDir.toPath(), ".done-", ".tmp")
        try {
            Files.write(temp, "ok\n".toByteArray(Charsets.UTF_8))
            Files.move(temp, marker.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            completedRuntimeMigrations["$runtimeKey:$profile"] = true
        } finally {
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    /**
     * Rewrites stale `threads.rollout_path` prefixes inside the migrated target Codex `state_5.sqlite`
     * copy (never modifying the legacy source) so Codex CLI resume/archive stays valid across distros.
     */
    internal fun rewriteCodexStateRolloutPaths(
        targetCodexDir: File,
        legacyPrefixes: List<String>,
        canonicalGuestCodexDir: String,
    ): Int {
        val dbFile = File(targetCodexDir, "state_5.sqlite")
        if (!dbFile.isFile || legacyPrefixes.isEmpty()) return 0
        val canonicalPrefix = canonicalGuestCodexDir.trimEnd('/') + "/"
        return runCatching {
            val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
            )
            db.use { sqlite ->
                val hasColumn = sqlite.rawQuery("PRAGMA table_info(threads)", null).use { cursor ->
                    var found = false
                    val nameIdx = cursor.getColumnIndex("name")
                    while (cursor.moveToNext()) {
                        if (nameIdx >= 0 && cursor.getString(nameIdx) == "rollout_path") {
                            found = true
                            break
                        }
                    }
                    found
                }
                if (!hasColumn) return@use 0

                var updated = 0
                sqlite.beginTransaction()
                try {
                    val stmt = sqlite.compileStatement(
                        "UPDATE threads SET rollout_path = ? || substr(rollout_path, ?) WHERE rollout_path LIKE ? ESCAPE '\\'"
                    )
                    stmt.use { statement ->
                        for (rawPrefix in legacyPrefixes) {
                            val oldPrefix = rawPrefix.trimEnd('/') + "/"
                            if (oldPrefix == canonicalPrefix) continue
                            val likePattern = oldPrefix
                                .replace("\\", "\\\\")
                                .replace("%", "\\%")
                                .replace("_", "\\_") + "%"
                            statement.clearBindings()
                            statement.bindString(1, canonicalPrefix)
                            statement.bindLong(2, (oldPrefix.length + 1).toLong())
                            statement.bindString(3, likePattern)
                            updated += statement.executeUpdateDelete()
                        }
                    }
                    sqlite.setTransactionSuccessful()
                } finally {
                    sqlite.endTransaction()
                }
                if (updated > 0) {
                    runCatching { sqlite.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() } }
                }
                updated
            }
        }.onFailure { err ->
            runCatching { Log.w(TAG, "Skipped Codex state_5.sqlite rollout_path rewrite: ${err.message}") }
        }.getOrDefault(0)
    }

    internal fun isReceiptVerified(receiptFile: File): Boolean = runCatching {
        if (!receiptFile.isFile) return false
        Regex("\"verified\"\\s*:\\s*true").containsMatchIn(receiptFile.readText(Charsets.UTF_8))
    }.getOrDefault(false)

    private fun jsonEscape(value: String): String = buildString(value.length + 2) {
        append('"')
        value.forEach { ch ->
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }

    private fun writeReceiptAtomically(receiptFile: File, receipt: MigrationReceipt) {
        val parent = receiptFile.parentFile ?: return
        ensurePrivateDir(parent)
        val payload = buildString {
            append("{\n")
            append("  \"source_path\": ").append(jsonEscape(receipt.sourcePath)).append(",\n")
            append("  \"target_path\": ").append(jsonEscape(receipt.targetPath)).append(",\n")
            append("  \"copied_files\": ").append(receipt.copiedFiles).append(",\n")
            append("  \"skipped_files\": ").append(receipt.skippedFiles).append(",\n")
            append("  \"total_bytes\": ").append(receipt.totalBytes).append(",\n")
            append("  \"verified\": ").append(receipt.verified).append(",\n")
            append("  \"source_preserved\": ").append(receipt.sourcePreserved).append(",\n")
            append("  \"migrated_at\": ").append(receipt.migratedAt).append("\n")
            append("}")
        }
        val temp = Files.createTempFile(parent.toPath(), ".receipt-", ".tmp")
        try {
            Files.write(temp, payload.toByteArray(Charsets.UTF_8))
            Files.move(temp, receiptFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    private fun ensurePrivateDir(dir: File): File {
        val path = dir.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) {
            Files.createDirectories(path)
            runCatching {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
            }
        }
        require(Files.isDirectory(path, NOFOLLOW_LINKS)) { "Unsafe persistent directory: ${dir.name}" }
        return dir
    }

    private fun copyWithSha256(src: Path, dst: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        Files.newInputStream(src, NOFOLLOW_LINKS).use { input ->
            Files.newOutputStream(dst).use { output ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    md.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                }
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun fileSha256(file: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                md.update(buffer, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
}
