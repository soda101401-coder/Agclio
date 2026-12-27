package ai.antigem.data.files

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.history.UnifiedConversationStore
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.ManagedCliStorage
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.domain.model.AgentKind
import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Comprehensive 4-layer storage auditor and cleaner for Agclio:
 *
 * 1. Full Breakdown: Linux runtimes, shared CLI components, per-Agent persistent data,
 *    chat attachments, ACP transcripts, and all reclaimable caches/residuals.
 * 2. One-Click Safe Cleanup: Clears app/CLI caches,
 *    Linux/Termux package manager caches (apt/npm/pip/uv/yarn/pnpm/cargo/stale tmp),
 *    and install/staging residuals without touching credentials, logins, projects, or chat history.
 * 3. Redundant Tools & Unused Environments: Inactive CLI releases, CLI binaries belonging to
 *    currently disabled Agents, and explicitly selected retired runtimes.
 * 4. History & Attachment Governance: Orphan attachments, time-based history pruning (30d/90d),
 *    and per-Agent history clearing that strictly targets whitelisted session/transcript subpaths
 *    and NEVER touches auth tokens, API keys, settings, or shared memory.
 */
object AppStorageCleaner {

    private const val LINUX_TMP_GRACE_MS = 60L * 60 * 1000 // 1 hour
    private const val DAY_MS = 24L * 60 * 60 * 1000

    enum class RedundantToolKind {
        OLD_RELEASE,
        INACTIVE_ENVIRONMENT_CLI,
        DISABLED_AGENT_TOOL,
        RETIRED_LOCAL_RUNTIME,
    }

    data class RedundantToolItem(
        val id: String,
        val kind: RedundantToolKind,
        val title: String,
        val subtitle: String,
        val bytes: Long,
        val targets: List<File>,
        val cliGeneration: ManagedCliStorage.InactiveGeneration? = null,
    )

    enum class AgentHistoryTarget(val displayName: String) {
        AGY("Antigravity (AGY)"),
        CLAUDE("Claude Code"),
        CODEX("Codex"),
        OPENCODE("OpenCode"),
        DSH("DeepSeek Harness"),
        UNIFIED_AND_ACP("统一历史与 ACP 记录"),
    }

    data class AgentHistorySummary(
        val target: AgentHistoryTarget,
        val bytes: Long,
        val fileCount: Int,
        val description: String,
    )

    data class SafeCacheSummary(
        val previewCacheBytes: Long,
        val transferCacheBytes: Long,
        val agentCliCacheBytes: Long,
        val linuxPackageCacheBytes: Long,
        val installStagingBytes: Long,
    ) {
        val totalBytes: Long
            get() = previewCacheBytes +
                transferCacheBytes +
                agentCliCacheBytes +
                linuxPackageCacheBytes +
                installStagingBytes
    }

    data class FullStorageReport(
        val linuxRuntimesBytes: Long,
        val sharedComponentsBytes: Long,
        val agentPersistentBytes: Long,
        val chatAttachmentsBytes: Long,
        val acpHistoryBytes: Long,
        val safeCache: SafeCacheSummary,
        val orphanFilesCount: Int,
        val orphanFilesBytes: Long,
        val redundantTools: List<RedundantToolItem>,
        val agentHistories: List<AgentHistorySummary>,
        val historyOlderThan30DaysBytes: Long,
        val historyOlderThan90DaysBytes: Long,
    ) {
        val bulkRedundantTools: List<RedundantToolItem>
            get() = redundantTools.filterNot { it.kind == RedundantToolKind.RETIRED_LOCAL_RUNTIME }
        val totalAgentHistoryBytes: Long
            get() = agentHistories.sumOf { it.bytes }
    }

    // ------------------------------------------------------------------------
    // Layer 1: Full Audit
    // ------------------------------------------------------------------------

    fun inspectAll(context: Context): FullStorageReport {
        val filesDir = context.filesDir
        val cacheDir = context.cacheDir
        val now = System.currentTimeMillis()

        val baseBreakdown = runCatching { CacheJanitor.inspectStorage(context) }.getOrElse {
            CacheJanitor.StorageBreakdown(0L, 0L, 0L, 0L, 0L, 0, 0L)
        }

        val linuxRuntimeRootBytes = safeDirSize(File(filesDir, "linux-runtimes"))
        val legacyUsrBytes = safeDirSize(File(filesDir, "usr"))
        val homeBytes = safeDirSize(File(filesDir, "home"))
        val legacyChrootBytes = safeDirSize(File(filesDir, "chroot"))
        val linuxRuntimesBytes = linuxRuntimeRootBytes + legacyUsrBytes + homeBytes + legacyChrootBytes

        val sharedComponentBytes = safeDirSize(File(filesDir, "components"))
        val agyHubPreviewBytes = safeDirSize(File(filesDir, "agy-hub-preview"))
        val sharedComponentsBytes = sharedComponentBytes + agyHubPreviewBytes +
            safeDirSize(File(filesDir, "render-bundle")) +
            safeDirSize(File(filesDir, "${AgentPersistentStorage.HOST_DIR_NAME}/${AgentPersistentStorage.ACP_TOOLS_DIR_NAME}"))

        val linuxPackageCacheBytes = scanLinuxPackageCacheBytes(filesDir, now)
        val installStagingBytes = scanInstallStagingTargets(filesDir, cacheDir).sumOf { safeDirSize(it) }

        val safeCache = SafeCacheSummary(
            previewCacheBytes = baseBreakdown.previewCacheBytes,
            transferCacheBytes = baseBreakdown.transferCacheBytes,
            agentCliCacheBytes = baseBreakdown.agentCacheBytes,
            linuxPackageCacheBytes = linuxPackageCacheBytes,
            installStagingBytes = installStagingBytes,
        )

        val redundantTools = scanRedundantTools(context, legacyUsrBytes, legacyChrootBytes, agyHubPreviewBytes)
        val history = inspectAgentHistories(context, now)

        return FullStorageReport(
            linuxRuntimesBytes = linuxRuntimesBytes,
            sharedComponentsBytes = sharedComponentsBytes,
            agentPersistentBytes = baseBreakdown.agentPersistentBytes,
            chatAttachmentsBytes = baseBreakdown.chatAttachmentsBytes,
            acpHistoryBytes = history.acpBytes,
            safeCache = safeCache,
            orphanFilesCount = baseBreakdown.orphanFilesCount,
            orphanFilesBytes = baseBreakdown.orphanFilesBytes,
            redundantTools = redundantTools,
            agentHistories = history.agents,
            historyOlderThan30DaysBytes = history.olderThan30DaysBytes,
            historyOlderThan90DaysBytes = history.olderThan90DaysBytes,
        )
    }

    // ------------------------------------------------------------------------
    // Layer 2: One-Click Comprehensive Safe Cleanup
    // ------------------------------------------------------------------------

    /**
     * Runs a comprehensive safe cleanup across:
     * - Preview, transfer, DSH attachment, loose temp/log/deb, and stale CLI caches (`CacheJanitor`)
     * - Linux & Termux internal package caches (apt/npm/pip/uv/yarn/pnpm/cargo/stale tmp)
     * - Install/staging/rollback residuals and component download caches
     *
     * Never deletes login tokens, credentials, settings, active CLIs, user projects, or chat history.
     */
    @Synchronized
    fun clearAllSafeStorage(
        context: Context,
        onClearRamCache: (() -> Unit)? = null,
    ): Long {
        val now = System.currentTimeMillis()
        var reclaimed = 0L

        // 1. Standard CacheJanitor safe caches (including stale non-lock agent-xdg-cache files)
        reclaimed += runCatching {
            CacheJanitor.clearSafeCache(context, onClearRamCache = onClearRamCache)
        }.getOrDefault(0L)

        // 2. Termux package caches (apt/npm/pip/uv/yarn/pnpm/cargo/stale tmp)
        reclaimed += clearLinuxPackageCaches(context.filesDir, now)

        // 3. Install/staging/rollback residuals & component download caches
        scanInstallStagingTargets(context.filesDir, context.cacheDir)
            .filter { safeDirSize(it) > 0L }
            .forEach { target ->
                reclaimed += safeDeleteFileOrDir(target)
            }

        return reclaimed
    }

    private fun linuxPackageCacheDirs(filesDir: File): List<Pair<File, Boolean>> {
        // Pair(directory, isAptOrTmpStaleOnly)
        // true  -> keep dir, only delete .deb / partial / stale > 1h non-lock files
        // false -> safe cache dir, delete all non-lock children while keeping dir intact
        val targets = mutableListOf<Pair<File, Boolean>>()

        // Termux runtime under filesDir/usr & filesDir/home
        val usrDir = File(filesDir, "usr")
        if (usrDir.isDirectory && !isSymlink(usrDir)) {
            targets += File(usrDir, "var/cache/apt/archives") to true
            targets += File(usrDir, "tmp") to true
        }
        val termuxHome = File(filesDir, "home")
        if (termuxHome.isDirectory && !isSymlink(termuxHome)) {
            targets += File(termuxHome, ".npm/_cacache") to false
            targets += File(termuxHome, ".cache/pip") to false
            targets += File(termuxHome, ".cache/uv") to false
            targets += File(termuxHome, ".cache/yarn") to false
            targets += File(termuxHome, ".cache/pnpm") to false
            targets += File(termuxHome, ".cargo/registry/cache") to false
        }

        return targets.filter { it.first.isDirectory && !isSymlink(it.first) }
    }

    private fun shouldCleanLinuxCacheFile(
        file: File, root: File, isAptOrTmp: Boolean, now: Long, scanned: BasicFileAttributes? = null
    ): Boolean {
        if (CacheJanitor.isActiveLockOrSocket(file.name)) return false
        if (!isAptOrTmp) return true
        // For apt/archives: clean .deb files and files inside partial/
        if (root.name == "archives") {
            return file.name.endsWith(".deb") || file.parentFile?.name == "partial"
        }
        // For tmp/: only clean files older than LINUX_TMP_GRACE_MS
        val modified = scanned?.lastModifiedTime()?.toMillis() ?: file.lastModified()
        return (now - modified) > LINUX_TMP_GRACE_MS
    }

    private fun scanLinuxPackageCacheBytes(filesDir: File, now: Long): Long {
        var total = 0L
        linuxPackageCacheDirs(filesDir).forEach { (dir, isAptOrTmp) ->
            walkRegularFiles(dir) { file, attrs ->
                if (shouldCleanLinuxCacheFile(file.toFile(), dir, isAptOrTmp, now, attrs)) {
                    total += attrs.size()
                }
            }
        }
        return total
    }

    private fun clearLinuxPackageCaches(filesDir: File, now: Long): Long {
        var reclaimed = 0L
        linuxPackageCacheDirs(filesDir).forEach { (dir, isAptOrTmp) ->
            dir.walkBottomUp()
                .onEnter { sub -> !isSymlink(sub) }
                .forEach { entry ->
                    if (entry == dir) return@forEach
                    if (isSymlink(entry)) return@forEach
                    if (entry.isFile && shouldCleanLinuxCacheFile(entry, dir, isAptOrTmp, now)) {
                        val sz = entry.length()
                        if (entry.delete()) reclaimed += sz
                    } else if (entry.isDirectory && entry.name != "partial" && entry.list().isNullOrEmpty()) {
                        entry.delete()
                    }
                }
        }
        return reclaimed
    }

    private fun scanInstallStagingTargets(filesDir: File, cacheDir: File): List<File> {
        val targets = mutableListOf<File>()

        // Cache-side deb extract temp folders
        if (cacheDir.isDirectory) {
            cacheDir.listFiles().orEmpty().forEach { child ->
                val n = child.name
                if (n == "deb_extract_tmp" || n.startsWith("deb_tmp_")) {
                    targets += child
                }
            }
        }

        // Rollback & staging directories in filesDir
        listOf("usr.rollback", "usr.staging", ".extension-staging").forEach { name ->
            val f = File(filesDir, name)
            if (f.exists()) targets += f
        }

        // Loose temp files in filesDir root
        filesDir.listFiles().orEmpty().forEach { child ->
            val n = child.name
            if (n.endsWith(".part") || n.endsWith(".tmp") || n.startsWith("tmp-")) {
                targets += child
            }
        }

        // Component download caches & temp staging files (never touches active binaries)
        val componentsRoot = File(filesDir, "components")
        if (componentsRoot.isDirectory) {
            componentsRoot.listFiles().orEmpty().forEach { compDir ->
                if (!compDir.isDirectory || isSymlink(compDir)) return@forEach
                val compCache = File(compDir, "cache")
                if (compCache.exists()) targets += compCache
                compDir.listFiles().orEmpty().forEach { child ->
                    val cname = child.name
                    if (cname.endsWith(".tmp") || cname.endsWith(".part") || cname.startsWith("staging")) {
                        targets += child
                    }
                }
            }
        }

        // Render bundle cache & partial downloads
        val renderRoot = File(filesDir, "render-bundle")
        if (renderRoot.isDirectory) {
            val renderCache = File(renderRoot, "cache")
            if (renderCache.exists()) targets += renderCache
            renderRoot.listFiles().orEmpty().forEach { child ->
                if (child.name.endsWith(".part") || child.name.endsWith(".tmp")) {
                    targets += child
                }
            }
        }

        return targets
    }

    // ------------------------------------------------------------------------
    // Layer 3: Redundant Tools & Unused Environments
    // ------------------------------------------------------------------------

    private fun scanRedundantTools(
        context: Context,
        legacyUsrBytes: Long,
        legacyChrootBytes: Long,
        agyHubPreviewBytes: Long,
    ): List<RedundantToolItem> {
        val found = mutableListOf<RedundantToolItem>()
        val filesDir = context.filesDir ?: return emptyList()
        val enabledAgents = runCatching { AgentPreferences.enabledSync(context) }.getOrDefault(AgentKind.entries.toSet())

        // 1. Inactive old releases under filesDir/components/<comp>/<target>/releases/
        val componentsRoot = File(filesDir, "components")
        if (componentsRoot.isDirectory) {
            componentsRoot.listFiles().orEmpty().forEach { componentDir ->
                if (!componentDir.isDirectory || isSymlink(componentDir)) return@forEach
                val compName = componentDir.name
                if (compName == "native-packages") return@forEach
                componentDir.listFiles().orEmpty().forEach { child ->
                    if (!child.isDirectory || isSymlink(child) || child.name == "cache") return@forEach
                    val releasesDir = File(child, "releases")
                    if (!releasesDir.isDirectory) return@forEach
                    val activeName = resolveActiveReleaseName(child)
                    releasesDir.listFiles().orEmpty().forEach { rel ->
                        val rname = rel.name
                        val isTemp = rname.endsWith(".tmp") || rname.endsWith(".part")
                        val isInactiveRelease = activeName != null && rname != activeName
                        if (isTemp || isInactiveRelease) {
                            val sz = safeDirSize(rel)
                            if (sz > 0L) {
                                found += RedundantToolItem(
                                    id = "rel:${rel.absolutePath}",
                                    kind = RedundantToolKind.OLD_RELEASE,
                                    title = if (isTemp) "$compName 临时版本残留" else "$compName 旧版本 ($rname)",
                                    subtitle = if (isTemp) "中断的安装包残留" else "非当前激活版本（当前：$activeName）",
                                    bytes = sz,
                                    targets = listOf(rel),
                                )
                            }
                        }
                    }
                }
            }
        }

        // 2. Installed CLI binaries/packages belonging to currently DISABLED Agents
        data class DisabledAgentSpec(val kind: AgentKind, val label: String, val componentKeys: List<String>, val extraDirs: List<File> = emptyList())
        val agyHubPreview = File(filesDir, "agy-hub-preview")
        val specs = listOf(
            DisabledAgentSpec(AgentKind.CLAUDE, "Claude Code", listOf("claude")),
            DisabledAgentSpec(AgentKind.CODEX, "Codex", listOf("codex")),
            DisabledAgentSpec(AgentKind.OPENCODE, "OpenCode", listOf("opencode")),
            DisabledAgentSpec(AgentKind.DSH, "DeepSeek Harness", listOf("dsh")),
            DisabledAgentSpec(AgentKind.AGY, "Antigravity (AGY)", listOf("agy"), listOf(agyHubPreview)),
        )
        val nativePackages by lazy {
            val root = File(componentsRoot, "native-packages")
            if (root.isDirectory) root.listFiles().orEmpty() else emptyArray()
        }
        specs.forEach { spec ->
            if (spec.kind in enabledAgents) return@forEach
            val matchedDirs = mutableListOf<File>()
            spec.componentKeys.forEach { key ->
                val compDir = File(componentsRoot, key)
                if (compDir.exists()) matchedDirs += compDir
                nativePackages.forEach { pkgDir ->
                    if (pkgDir.name.equals(key, ignoreCase = true) ||
                        pkgDir.name.startsWith("$key-", ignoreCase = true)
                    ) {
                        matchedDirs += pkgDir
                    }
                }
            }
            spec.extraDirs.filter { it.exists() }.forEach { matchedDirs += it }

            val distinctDirs = matchedDirs.distinctBy { it.absolutePath }
            val totalSz = distinctDirs.sumOf { if (it == agyHubPreview) agyHubPreviewBytes else safeDirSize(it) }
            if (totalSz > 0L) {
                found += RedundantToolItem(
                    id = "disabled-agent:${spec.kind.name}",
                    kind = RedundantToolKind.DISABLED_AGENT_TOOL,
                    title = "已禁用模型工具：${spec.label}",
                    subtitle = "当前未启用该模型，删除可释放 CLI 程序空间（保留登录与历史，随时可重装）",
                    bytes = totalSz,
                    targets = distinctDirs,
                )
            }
        }

        // 3. Legacy Termux filesDir/usr footprint when user is no longer running Termux
        val currentRuntime = runCatching { RuntimeEnvironments.current(context) }.getOrNull()
        if (currentRuntime?.identity?.type != RuntimeEnvironmentType.TERMUX) {
            val legacyUsr = File(filesDir, "usr")
            if (legacyUsr.isDirectory && !isSymlink(legacyUsr) && legacyUsrBytes > 0L) {
                found += RedundantToolItem(
                    id = "legacy-termux-usr",
                    kind = RedundantToolKind.RETIRED_LOCAL_RUNTIME,
                    title = "旧版 Termux 运行时残留",
                    subtitle = "旧版 Termux 的运行目录，删除前请确认所需文件已备份",
                    bytes = legacyUsrBytes,
                    targets = listOf(legacyUsr),
                )
            }
        }

        // 4. Legacy rooted Ubuntu chroot footprint (retired)
        val legacyChroot = File(filesDir, "chroot")
        if (legacyChroot.isDirectory && !isSymlink(legacyChroot) && legacyChrootBytes > 0L) {
            found += RedundantToolItem(
                id = "legacy-ubuntu-chroot",
                kind = RedundantToolKind.RETIRED_LOCAL_RUNTIME,
                title = "旧版 Ubuntu chroot 残留",
                subtitle = "旧版 Ubuntu chroot 的应用目录，删除前请确认所需文件已备份",
                bytes = legacyChrootBytes,
                targets = listOf(legacyChroot),
            )
        }

        ManagedCliStorage.scan(context).forEach { generation ->
            found += RedundantToolItem(
                id = generation.id,
                kind = RedundantToolKind.INACTIVE_ENVIRONMENT_CLI,
                title = "${generation.tool} ${generation.version}",
                subtitle = generation.environmentTitle,
                bytes = generation.bytes,
                targets = emptyList(),
                cliGeneration = generation,
            )
        }
        return found.sortedByDescending { it.bytes }
    }

    @Synchronized
    fun deleteRedundantTool(context: Context, item: RedundantToolItem): Long =
        item.cliGeneration?.let { ManagedCliStorage.remove(context, it) }
            ?: item.targets.sumOf { safeDeleteFileOrDir(it) }

    // ------------------------------------------------------------------------
    // Layer 4: History & Attachment Governance (Strict Whitelist — Never Touches Auth/Config)
    // ------------------------------------------------------------------------

    private fun readOnlyProfileAgentDir(context: Context, scope: AgentPersistentStorage.AgentScope, profile: String): File =
        File(context.applicationContext.filesDir, "${AgentPersistentStorage.HOST_DIR_NAME}/profiles/$profile/${scope.dirName}")

    private fun acpHistoryPaths(filesDir: File): List<File> =
        listOf(File(filesDir, "acp-transcripts"), File(filesDir, "acp-attachments"))

    private fun unifiedHistoryDir(context: Context, profile: String): File =
        readOnlyProfileAgentDir(context, AgentPersistentStorage.AgentScope.CONVERSATIONS, profile)

    private fun nativeHistoryPaths(context: Context, target: AgentHistoryTarget, profile: String): List<File> {
        val filesDir = context.applicationContext.filesDir
        return when (target) {
            AgentHistoryTarget.AGY -> {
                val geminiDir = File(readOnlyProfileAgentDir(context, AgentPersistentStorage.AgentScope.AGY, profile), ".gemini")
                listOf(
                    File(geminiDir, "antigravity/conversations"),
                    File(geminiDir, "antigravity/brain"),
                    File(geminiDir, "antigravity/annotations"),
                    File(geminiDir, "tmp"),
                )
            }
            AgentHistoryTarget.CLAUDE -> {
                val claudeDir = readOnlyProfileAgentDir(context, AgentPersistentStorage.AgentScope.CLAUDE, profile)
                listOf(
                    File(claudeDir, "projects"),
                    File(claudeDir, "todos"),
                    File(claudeDir, "file-history"),
                    File(claudeDir, "debug"),
                    File(claudeDir, "session-env"),
                    File(claudeDir, "history.jsonl"),
                )
            }
            AgentHistoryTarget.CODEX -> {
                val codexDir = readOnlyProfileAgentDir(context, AgentPersistentStorage.AgentScope.CODEX, profile)
                listOf(
                    File(codexDir, "sessions"),
                    File(codexDir, "archived_sessions"),
                    File(codexDir, "log"),
                    File(codexDir, "history.jsonl"),
                )
            }
            AgentHistoryTarget.OPENCODE -> {
                val xdgData = File(readOnlyProfileAgentDir(context, AgentPersistentStorage.AgentScope.OPENCODE, profile), "data/opencode")
                listOf(
                    File(xdgData, "storage/session"),
                    File(xdgData, "storage/message"),
                    File(xdgData, "storage/part"),
                    File(xdgData, "log"),
                )
            }
            AgentHistoryTarget.DSH -> {
                val dshDir = readOnlyProfileAgentDir(context, AgentPersistentStorage.AgentScope.DSH, profile)
                listOf(
                    File(dshDir, "sessions"),
                    File(dshDir, "logs"),
                    File(dshDir, "history"),
                )
            }
            AgentHistoryTarget.UNIFIED_AND_ACP -> acpHistoryPaths(filesDir)
        }
    }

    private data class HistoryInspection(
        val agents: List<AgentHistorySummary>,
        val olderThan30DaysBytes: Long,
        val olderThan90DaysBytes: Long,
        val acpBytes: Long,
    )

    private fun inspectAgentHistories(context: Context, now: Long): HistoryInspection {
        val cutoff30 = now - 30L * DAY_MS
        val cutoff90 = now - 90L * DAY_MS
        var olderThan30DaysBytes = 0L
        var olderThan90DaysBytes = 0L
        var acpBytes = 0L
        val unscannedAcpPaths = acpHistoryPaths(context.filesDir).toMutableSet()
        val profile = AgentPersistentStorage.activeProfile(context)
        val unified = unifiedHistoryDir(context, profile)
        val agents = AgentHistoryTarget.entries.map { target ->
            var bytes = 0L
            var count = 0
            val nativePaths = nativeHistoryPaths(context, target, profile)
            val paths = if (target == AgentHistoryTarget.UNIFIED_AND_ACP) nativePaths + unified else nativePaths
            paths.forEach { path ->
                val countAcp = unscannedAcpPaths.remove(path)
                walkRegularFiles(path) { entry, attrs ->
                    val size = attrs.size()
                    val modified = attrs.lastModifiedTime().toMillis()
                    bytes += size
                    if (countAcp) acpBytes += size
                    count += 1
                    if (path != unified || entry.parent == unified.toPath().resolve("threads")) {
                        if (modified in 1L until cutoff30) olderThan30DaysBytes += size
                        if (modified in 1L until cutoff90) olderThan90DaysBytes += size
                    }
                }
            }
            val desc = when (target) {
                AgentHistoryTarget.UNIFIED_AND_ACP -> "仅清理统一会话镜像与 ACP 记录，不影响各模型登录态"
                else -> "仅清理会话历史与运行日志，严格保留登录凭证、API 配置与共享记忆"
            }
            AgentHistorySummary(
                target = target,
                bytes = bytes,
                fileCount = count,
                description = desc,
            )
        }
        // A Context with a different filesDir still gets its original ACP inventory.
        acpBytes += unscannedAcpPaths.sumOf(::safeDirSize)
        return HistoryInspection(agents, olderThan30DaysBytes, olderThan90DaysBytes, acpBytes)
    }

    data class HistoryCleanup(val reclaimedBytes: Long, val unifiedHistoryPending: Boolean = false)

    suspend fun pruneHistoryOlderThanDays(context: Context, days: Int): HistoryCleanup {
        if (days <= 0) return HistoryCleanup(0)
        val cutoff = (System.currentTimeMillis() - days.toLong() * DAY_MS).coerceAtLeast(1L)
        val profile = AgentPersistentStorage.activeProfile(context)
        val paths = AgentHistoryTarget.entries.flatMap { nativeHistoryPaths(context, it, profile) }
        val nativeBytes = cleanNativeHistory(paths, cutoff)
        return cleanUnifiedHistory(context, profile, cutoff, nativeBytes)
    }

    suspend fun clearAgentHistory(context: Context, target: AgentHistoryTarget): HistoryCleanup {
        val profile = AgentPersistentStorage.activeProfile(context)
        val nativeBytes = cleanNativeHistory(nativeHistoryPaths(context, target, profile), null)
        return if (target == AgentHistoryTarget.UNIFIED_AND_ACP) {
            cleanUnifiedHistory(context, profile, null, nativeBytes)
        } else HistoryCleanup(nativeBytes)
    }

    private suspend fun cleanUnifiedHistory(
        context: Context, profile: String, cutoff: Long?, nativeBytes: Long,
    ): HistoryCleanup {
        val root = unifiedHistoryDir(context, profile)
        if (root.list().orEmpty().all { it == "threads" } && File(root, "threads").list().isNullOrEmpty()) {
            return HistoryCleanup(nativeBytes)
        }
        return UnifiedConversationStore.cleanupLocal(profile, cutoff).fold(
            onSuccess = { HistoryCleanup(nativeBytes + it) },
            onFailure = {
                android.util.Log.w("AppStorageCleaner", "Unified history cleanup was not confirmed", it)
                HistoryCleanup(nativeBytes, unifiedHistoryPending = true)
            },
        )
    }

    /** Files owned by Android or by the native CLI use their existing cleanup scope. */
    @Synchronized
    private fun cleanNativeHistory(paths: List<File>, cutoff: Long?): Long {
        var reclaimed = 0L
        for (path in paths) {
            if (!path.exists() || isSymlink(path)) continue
            if (cutoff == null) {
                if (path.isFile) reclaimed += safeDeleteFileOrDir(path)
                else path.listFiles().orEmpty().forEach { reclaimed += safeDeleteFileOrDir(it) }
            } else {
                path.walkBottomUp().onEnter { !isSymlink(it) }.forEach { entry ->
                    if (isSymlink(entry)) return@forEach
                    if (entry.isFile && entry.lastModified() in 1L until cutoff) {
                        val size = entry.length()
                        if (entry.delete()) reclaimed += size
                    } else if (entry != path && entry.isDirectory && entry.list().isNullOrEmpty()) {
                        entry.delete()
                    }
                }
            }
        }
        return reclaimed
    }

    fun refreshHistoryReport(context: Context, report: FullStorageReport): FullStorageReport {
        val history = inspectAgentHistories(context, System.currentTimeMillis())
        return report.copy(
            acpHistoryBytes = history.acpBytes,
            agentHistories = history.agents,
            historyOlderThan30DaysBytes = history.olderThan30DaysBytes,
            historyOlderThan90DaysBytes = history.olderThan90DaysBytes,
        )
    }

    // ------------------------------------------------------------------------
    // Safe Symlink-Aware File Utilities
    // ------------------------------------------------------------------------

    private fun isSymlink(file: File): Boolean =
        runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)


    private fun resolveActiveReleaseName(targetDir: File): String? = runCatching {
        val active = File(targetDir, "active")
        if (!active.exists() && !isSymlink(active)) return null
        if (isSymlink(active)) {
            Files.readSymbolicLink(active.toPath()).fileName?.toString()?.takeIf { it.isNotBlank() }
        } else if (active.isFile) {
            active.readText().trim().takeIf { it.isNotBlank() }
        } else {
            active.canonicalFile.name.takeIf { it.isNotBlank() }
        }
    }.getOrNull()

    private fun walkRegularFiles(root: File, onFile: (Path, BasicFileAttributes) -> Unit) {
        runCatching {
            // Reuse the walk's attributes without following symbolic links.
            Files.walkFileTree(root.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile) onFile(file, attrs)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE
                override fun postVisitDirectory(dir: Path, exc: IOException?) = FileVisitResult.CONTINUE
            })
        }
    }

    fun safeDirSize(root: File?): Long {
        if (root == null) return 0L
        var total = 0L
        walkRegularFiles(root) { _, attrs -> total += attrs.size() }
        return total
    }

    /**
     * Safely deletes a file or directory without ever following symbolic links.
     * Symlinks themselves are unlinked without touching their targets.
     */
    fun safeDeleteFileOrDir(target: File): Long {
        if (!target.exists() && !isSymlink(target)) return 0L
        if (isSymlink(target)) {
            runCatching { Files.deleteIfExists(target.toPath()) }
            return 0L
        }
        if (target.isFile) {
            val sz = target.length()
            return if (target.delete()) sz else 0L
        }
        var reclaimed = 0L
        runCatching {
            target.walkBottomUp()
                .onEnter { sub -> !isSymlink(sub) }
                .forEach { entry ->
                    if (isSymlink(entry)) {
                        runCatching { Files.deleteIfExists(entry.toPath()) }
                    } else if (entry.isFile) {
                        val sz = entry.length()
                        if (entry.delete()) reclaimed += sz
                    } else if (entry.isDirectory) {
                        entry.delete()
                    }
                }
        }
        return reclaimed
    }
}
