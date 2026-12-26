package ai.antigem.data.local

import android.content.Context
import java.io.File
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Unified persistent storage root for Agent native data, decoupled from Linux rootfs,
 * executor choice (Burrow/Crest/Root), CLI installs, and temporary caches.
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
 * rollout paths) remain valid across distros and Burrow/Crest switches.
 */
object AgentPersistentStorage {
    internal const val TAG = "AgentPersistentStorage"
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

    internal val migrationLock = Any()
    internal val completedMigrations = ConcurrentHashMap<String, Boolean>()
    internal val completedRuntimeMigrations = ConcurrentHashMap<String, Boolean>()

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

    @Volatile
    private var cachedActiveProfile: String? = null
    private var cachedProfilePrefs: android.content.SharedPreferences? = null
    private val activeProfileListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == KEY_ACTIVE_PROFILE) {
            cachedActiveProfile = null
        }
    }

    /** Active storage profile for isolating native Agent state, logins, and configs. */
    fun activeProfile(context: Context): String = runCatching {
        configuredProfile(context)
    }.getOrDefault(DEFAULT_PROFILE)

    /** Operations which must not fall back to a different profile on a bad preference. */
    internal fun configuredProfile(context: Context): String {
        RuntimeSharedBridgeScope.selected.value?.let { return it.profile }
        cachedActiveProfile?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (cachedProfilePrefs !== prefs) {
            synchronized(this) {
                if (cachedProfilePrefs !== prefs) {
                    cachedProfilePrefs?.unregisterOnSharedPreferenceChangeListener(activeProfileListener)
                    prefs.registerOnSharedPreferenceChangeListener(activeProfileListener)
                    cachedProfilePrefs = prefs
                }
            }
        }
        return normalizeProfile(prefs.getString(KEY_ACTIVE_PROFILE, DEFAULT_PROFILE)).also {
            cachedActiveProfile = it
        }
    }

    /** Observe the actual profile without falling back to another account. */
    fun observeActiveProfile(context:Context):kotlinx.coroutines.flow.Flow<String?> = callbackFlow<String?> {
        val prefs=context.applicationContext.getSharedPreferences(PREFS_NAME,Context.MODE_PRIVATE)
        fun read()=runCatching{normalizeProfile(prefs.getString(KEY_ACTIVE_PROFILE,DEFAULT_PROFILE))}.getOrNull()
        val listener=android.content.SharedPreferences.OnSharedPreferenceChangeListener{_,key->if(key==null||key==KEY_ACTIVE_PROFILE)trySend(read())}
        prefs.registerOnSharedPreferenceChangeListener(listener);trySend(read());awaitClose{prefs.unregisterOnSharedPreferenceChangeListener(listener)}
    }.distinctUntilChanged()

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

    /** Fixed Dot group cwd on the existing private Agent volume. */
    fun dotGroupWorkspace(context: Context, runtime: RuntimeEnvironment, profile: String): String {
        val dotRoot = ensurePrivateDir(File(hostProfileRoot(context, profile), "team-dot"))
        ensurePrivateDir(File(dotRoot, "workspace"))
        return "${guestProfileRoot(context, runtime, profile)}/team-dot/workspace"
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
    ): Pair<File, File> = prepareForLinuxLaunchImpl(context, distro, profile)

    /** Idempotent non-destructive migration for Termux or Linux runtime on demand; O(1) no-op once done. */
    fun ensureMigrated(
        context: Context,
        runtime: RuntimeEnvironment,
        scope: AgentScope? = null,
        profile: String = activeProfile(context),
    ) = ensureMigratedImpl(context, runtime, scope, profile)

    /**
     * Non-destructively migrates legacy `.antigem/memory` and `.antigem_bridge/memory` from all
     * installed Linux distro rootfs homes and Termux home into the app-owned shared memory store.
     * O(1) no-op once each legacy source has a verified migration receipt.
     */
    fun ensureSharedMemoryMigrated(
        context: Context,
        profile: String = activeProfile(context),
    ) = ensureSharedMemoryMigratedImpl(context, profile)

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
    ): MigrationReceipt? = migrateDirectoryNonDestructiveImpl(context, sourceDir, targetDir, sourceKey)

    /**
     * Lossless, non-destructive single-file migration (e.g. legacy `~/.gitconfig` -> `xdg/config/git/config`).
     * Never modifies the source and never overwrites an already-existing target file.
     */
    fun migrateSingleFileNonDestructive(
        context: Context,
        sourceFile: File,
        targetFile: File,
        sourceKey: String,
    ): MigrationReceipt? = migrateSingleFileNonDestructiveImpl(context, sourceFile, targetFile, sourceKey)

    internal fun migrateFileNonDestructive(
        sourceFile: File,
        targetFile: File,
        receiptFile: File,
        lockFile: File,
        onFailure: ((Exception) -> Unit)? = null,
    ): MigrationReceipt? = migrateFileNonDestructiveImpl(sourceFile, targetFile, receiptFile, lockFile, onFailure)

    /** Advisory cross-process file lock for coordinating concurrent writes to persistent Agent data. */
    fun <T> withAgentLock(
        context: Context,
        scope: AgentScope,
        profile: String = activeProfile(context),
        action: () -> T,
    ): T = withAgentLockImpl(context, scope, profile, action)

    internal fun migrateTreeNonDestructive(
        sourceDir: File,
        targetDir: File,
        receiptFile: File,
        lockFile: File,
        onFailure: ((Exception) -> Unit)? = null,
    ): MigrationReceipt? = migrateTreeNonDestructiveImpl(sourceDir, targetDir, receiptFile, lockFile, onFailure)

    internal fun sqliteBasePath(relativePath: Path): Path? = sqliteBasePathImpl(relativePath)

    internal fun runtimeMigrationDoneFile(migrationsDir: File, runtimeKey: String, profile: String): File =
        runtimeMigrationDoneFileImpl(migrationsDir, runtimeKey, profile)

    internal fun isRuntimeMigrationDone(migrationsDir: File, runtimeKey: String, profile: String): Boolean =
        isRuntimeMigrationDoneImpl(migrationsDir, runtimeKey, profile)

    internal fun markRuntimeMigrationDone(migrationsDir: File, runtimeKey: String, profile: String) =
        markRuntimeMigrationDoneImpl(migrationsDir, runtimeKey, profile)

    /**
     * Rewrites stale `threads.rollout_path` prefixes inside the migrated target Codex `state_5.sqlite`
     * copy (never modifying the legacy source) so Codex CLI resume/archive stays valid across distros.
     */
    internal fun rewriteCodexStateRolloutPaths(
        targetCodexDir: File,
        legacyPrefixes: List<String>,
        canonicalGuestCodexDir: String,
    ): Int = rewriteCodexStateRolloutPathsImpl(targetCodexDir, legacyPrefixes, canonicalGuestCodexDir)

    internal fun isReceiptVerified(receiptFile: File): Boolean = isReceiptVerifiedImpl(receiptFile)
}
