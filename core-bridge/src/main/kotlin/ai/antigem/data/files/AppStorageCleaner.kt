package ai.antigem.data.files

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.domain.model.AgentKind
import android.content.Context
import java.io.File
import java.nio.file.Files

/**
 * Comprehensive 4-layer storage auditor and cleaner for Agclio:
 *
 * 1. Full Breakdown: Linux runtimes, shared CLI components, per-Agent persistent data,
 *    chat attachments, ACP transcripts, and all reclaimable caches/residuals.
 * 2. One-Click Safe Cleanup: Clears app/CLI caches, downloaded Linux rootfs image archives,
 *    Linux/Termux package manager caches (apt/npm/pip/uv/yarn/pnpm/cargo/stale tmp),
 *    and install/staging residuals without touching credentials, logins, projects, or chat history.
 * 3. Redundant Tools & Unused Environments: Inactive CLI releases, CLI binaries belonging to
 *    currently disabled Agents, and non-selected Linux distro environments.
 * 4. History & Attachment Governance: Orphan attachments, time-based history pruning (30d/90d),
 *    and per-Agent history clearing that strictly targets whitelisted session/transcript subpaths
 *    and NEVER touches auth tokens, API keys, settings, or shared memory.
 */
object AppStorageCleaner {

    private const val LINUX_TMP_GRACE_MS = 60L * 60 * 1000 // 1 hour
    private const val ACTIVE_DOWNLOAD_GRACE_MS = 5L * 60 * 1000 // 5 minutes
    private const val DAY_MS = 24L * 60 * 60 * 1000

    enum class RedundantToolKind {
        OLD_RELEASE,
        DISABLED_AGENT_TOOL,
        UNUSED_LINUX_DISTRO,
        RETIRED_LOCAL_RUNTIME,
    }

    data class RedundantToolItem(
        val id: String,
        val kind: RedundantToolKind,
        val title: String,
        val subtitle: String,
        val bytes: Long,
        val targets: List<File>,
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
        val linuxImageCacheBytes: Long,
        val linuxPackageCacheBytes: Long,
        val installStagingBytes: Long,
    ) {
        val totalBytes: Long
            get() = previewCacheBytes +
                transferCacheBytes +
                agentCliCacheBytes +
                linuxImageCacheBytes +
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

        val linuxRuntimesBytes = safeDirSize(File(filesDir, "linux-runtimes")) +
            safeDirSize(File(filesDir, "usr")) +
            safeDirSize(File(filesDir, "home")) +
            safeDirSize(File(filesDir, "chroot"))

        val sharedComponentsBytes = safeDirSize(File(filesDir, "components")) +
            safeDirSize(File(filesDir, "agy-hub-preview")) +
            safeDirSize(File(filesDir, "render-bundle")) +
            safeDirSize(File(filesDir, "${AgentPersistentStorage.HOST_DIR_NAME}/${AgentPersistentStorage.ACP_TOOLS_DIR_NAME}"))

        val acpHistoryBytes = safeDirSize(File(filesDir, "acp-transcripts")) +
            safeDirSize(File(filesDir, "acp-attachments"))

        val linuxImageCacheBytes = scanLinuxImageCacheBytes(cacheDir, now)
        val linuxPackageCacheBytes = scanLinuxPackageCacheBytes(filesDir, now)
        val installStagingBytes = scanInstallStagingTargets(filesDir, cacheDir).sumOf { safeDirSize(it) }

        val safeCache = SafeCacheSummary(
            previewCacheBytes = baseBreakdown.previewCacheBytes,
            transferCacheBytes = baseBreakdown.transferCacheBytes,
            agentCliCacheBytes = baseBreakdown.agentCacheBytes,
            linuxImageCacheBytes = linuxImageCacheBytes,
            linuxPackageCacheBytes = linuxPackageCacheBytes,
            installStagingBytes = installStagingBytes,
        )

        val redundantTools = scanRedundantTools(context)
        val agentHistories = inspectAgentHistories(context)
        val olderThan30d = scanHistoryOlderThanBytes(context, days = 30, now = now)
        val olderThan90d = scanHistoryOlderThanBytes(context, days = 90, now = now)

        return FullStorageReport(
            linuxRuntimesBytes = linuxRuntimesBytes,
            sharedComponentsBytes = sharedComponentsBytes,
            agentPersistentBytes = baseBreakdown.agentPersistentBytes,
            chatAttachmentsBytes = baseBreakdown.chatAttachmentsBytes,
            acpHistoryBytes = acpHistoryBytes,
            safeCache = safeCache,
            orphanFilesCount = baseBreakdown.orphanFilesCount,
            orphanFilesBytes = baseBreakdown.orphanFilesBytes,
            redundantTools = redundantTools,
            agentHistories = agentHistories,
            historyOlderThan30DaysBytes = olderThan30d,
            historyOlderThan90DaysBytes = olderThan90d,
        )
    }

    // ------------------------------------------------------------------------
    // Layer 2: One-Click Comprehensive Safe Cleanup
    // ------------------------------------------------------------------------

    /**
     * Runs a comprehensive safe cleanup across:
     * - Preview, transfer, DSH attachment, loose temp/log/deb, and stale CLI caches (`CacheJanitor`)
     * - Downloaded Linux rootfs image cache (`cacheDir/linux-image-cache-v1`)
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

        // 2. Downloaded Linux rootfs image archives (cacheDir/linux-image-cache-v1)
        reclaimed += clearLinuxImageCache(context.cacheDir, now)

        // 3. Linux & Termux internal package caches (apt/npm/pip/uv/yarn/pnpm/cargo/stale tmp)
        reclaimed += clearLinuxPackageCaches(context.filesDir, now)

        // 4. Install/staging/rollback residuals & component download caches
        scanInstallStagingTargets(context.filesDir, context.cacheDir).forEach { target ->
            reclaimed += safeDeleteFileOrDir(target)
        }

        return reclaimed
    }

    private fun scanLinuxImageCacheBytes(cacheDir: File, now: Long): Long {
        val dir = File(cacheDir, "linux-image-cache-v1")
        if (!dir.isDirectory) return 0L
        var total = 0L
        walkRegularFiles(dir) { file ->
            if (!isActiveDownload(file, now)) total += file.length()
        }
        return total
    }

    private fun clearLinuxImageCache(cacheDir: File, now: Long): Long {
        val dir = File(cacheDir, "linux-image-cache-v1")
        if (!dir.isDirectory) return 0L
        var reclaimed = 0L
        dir.walkBottomUp()
            .onEnter { sub -> !isSymlink(sub) }
            .forEach { entry ->
                if (entry == dir) return@forEach
                if (isSymlink(entry)) {
                    runCatching { Files.deleteIfExists(entry.toPath()) }
                } else if (entry.isFile && !isActiveDownload(entry, now)) {
                    val sz = entry.length()
                    if (entry.delete()) reclaimed += sz
                } else if (entry.isDirectory && entry.list().isNullOrEmpty()) {
                    entry.delete()
                }
            }
        return reclaimed
    }

    private fun linuxPackageCacheDirs(filesDir: File): List<Pair<File, Boolean>> {
        // Pair(directory, isAptOrTmpStaleOnly)
        // true  -> keep dir, only delete .deb / partial / stale > 1h non-lock files
        // false -> safe cache dir, delete all non-lock children while keeping dir intact
        val targets = mutableListOf<Pair<File, Boolean>>()

        fun addRootfsCaches(rootfs: File) {
            if (!rootfs.isDirectory || isSymlink(rootfs)) return
            targets += File(rootfs, "var/cache/apt/archives") to true
            targets += File(rootfs, "tmp") to true
            val homeRoots = listOf(File(rootfs, "root")) +
                File(rootfs, "home").listFiles().orEmpty().filter { it.isDirectory && !isSymlink(it) }
            homeRoots.forEach { home ->
                targets += File(home, ".npm/_cacache") to false
                targets += File(home, ".cache/pip") to false
                targets += File(home, ".cache/uv") to false
                targets += File(home, ".cache/yarn") to false
                targets += File(home, ".cache/pnpm") to false
                targets += File(home, ".cargo/registry/cache") to false
            }
        }

        // Independent Linux runtimes
        val runtimesDir = File(filesDir, "linux-runtimes")
        if (runtimesDir.isDirectory) {
            runtimesDir.listFiles().orEmpty().forEach { distroDir ->
                if (distroDir.isDirectory && !isSymlink(distroDir)) {
                    addRootfsCaches(File(distroDir, "rootfs"))
                }
            }
        }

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

    private fun shouldCleanLinuxCacheFile(file: File, root: File, isAptOrTmp: Boolean, now: Long): Boolean {
        if (CacheJanitor.isActiveLockOrSocket(file.name)) return false
        if (!isAptOrTmp) return true
        // For apt/archives: clean .deb files and files inside partial/
        if (root.name == "archives") {
            return file.name.endsWith(".deb") || file.parentFile?.name == "partial"
        }
        // For tmp/: only clean files older than LINUX_TMP_GRACE_MS
        return (now - file.lastModified()) > LINUX_TMP_GRACE_MS
    }

    private fun scanLinuxPackageCacheBytes(filesDir: File, now: Long): Long {
        var total = 0L
        linuxPackageCacheDirs(filesDir).forEach { (dir, isAptOrTmp) ->
            walkRegularFiles(dir) { file ->
                if (shouldCleanLinuxCacheFile(file, dir, isAptOrTmp, now)) {
                    total += file.length()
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

        return targets.filter { safeDirSize(it) > 0L }
    }

    // ------------------------------------------------------------------------
    // Layer 3: Redundant Tools & Unused Environments
    // ------------------------------------------------------------------------

    fun scanRedundantTools(context: Context): List<RedundantToolItem> {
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
        val specs = listOf(
            DisabledAgentSpec(AgentKind.CLAUDE, "Claude Code", listOf("claude")),
            DisabledAgentSpec(AgentKind.CODEX, "Codex", listOf("codex")),
            DisabledAgentSpec(AgentKind.OPENCODE, "OpenCode", listOf("opencode")),
            DisabledAgentSpec(AgentKind.DSH, "DeepSeek Harness", listOf("dsh")),
            DisabledAgentSpec(AgentKind.AGY, "Antigravity (AGY)", listOf("agy"), listOf(File(filesDir, "agy-hub-preview"))),
        )
        val nativePackagesRoot = File(componentsRoot, "native-packages")
        specs.forEach { spec ->
            if (spec.kind in enabledAgents) return@forEach
            val matchedDirs = mutableListOf<File>()
            spec.componentKeys.forEach { key ->
                val compDir = File(componentsRoot, key)
                if (compDir.exists()) matchedDirs += compDir
                if (nativePackagesRoot.isDirectory) {
                    nativePackagesRoot.listFiles().orEmpty().forEach { pkgDir ->
                        if (pkgDir.name.equals(key, ignoreCase = true) ||
                            pkgDir.name.startsWith("$key-", ignoreCase = true)
                        ) {
                            matchedDirs += pkgDir
                        }
                    }
                }
            }
            spec.extraDirs.filter { it.exists() }.forEach { matchedDirs += it }

            val distinctDirs = matchedDirs.distinctBy { it.absolutePath }
            val totalSz = distinctDirs.sumOf { safeDirSize(it) }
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

        // 3. Unused / non-selected Linux distro environments under filesDir/linux-runtimes/
        val currentRuntime = runCatching { RuntimeEnvironments.current(context) }.getOrNull()
        val activeDistroContainer = currentRuntime?.let { RuntimeEnvironments.independentDistro(it)?.container }

        val runtimesDir = File(filesDir, "linux-runtimes")
        if (runtimesDir.isDirectory) {
            runtimesDir.listFiles().orEmpty().forEach { distroDir ->
                if (!distroDir.isDirectory || isSymlink(distroDir)) return@forEach
                val containerName = distroDir.name
                if (containerName == activeDistroContainer) return@forEach
                val sz = safeDirSize(distroDir)
                if (sz > 0L) {
                    val distroTitle = LinuxTerminalRuntime.entries
                        .firstOrNull { it.container == containerName }?.title ?: containerName
                    found += RedundantToolItem(
                        id = "unused-linux:$containerName",
                        kind = RedundantToolKind.UNUSED_LINUX_DISTRO,
                        title = "未使用的 Linux 环境：$distroTitle",
                        subtitle = "非当前选中的 Linux 发行版（删除不影响 agent-data 持久数据与登录态）",
                        bytes = sz,
                        targets = listOf(distroDir),
                    )
                }
            }
        }

        // 4. Legacy Termux filesDir/usr footprint when user is no longer running Termux
        if (currentRuntime?.identity?.type != RuntimeEnvironmentType.TERMUX) {
            val legacyUsr = File(filesDir, "usr")
            if (legacyUsr.isDirectory && !isSymlink(legacyUsr)) {
                val sz = safeDirSize(legacyUsr)
                if (sz > 0L) {
                    found += RedundantToolItem(
                        id = "legacy-termux-usr",
                        kind = RedundantToolKind.RETIRED_LOCAL_RUNTIME,
                        title = "旧版 Termux 运行时残留 (files/usr)",
                        subtitle = "旧版 Termux 的运行目录，删除前请确认所需文件已备份",
                        bytes = sz,
                        targets = listOf(legacyUsr),
                    )
                }
            }
        }

        // 5. Legacy rooted Ubuntu chroot footprint (retired)
        val legacyChroot = File(filesDir, "chroot")
        if (legacyChroot.isDirectory && !isSymlink(legacyChroot)) {
            val sz = safeDirSize(legacyChroot)
            if (sz > 0L) {
                found += RedundantToolItem(
                    id = "legacy-ubuntu-chroot",
                    kind = RedundantToolKind.RETIRED_LOCAL_RUNTIME,
                    title = "旧版 Ubuntu chroot 残留 (files/chroot)",
                    subtitle = "旧版 Ubuntu chroot 的应用目录，删除前请确认所需文件已备份",
                    bytes = sz,
                    targets = listOf(legacyChroot),
                )
            }
        }

        return found.sortedByDescending { it.bytes }
    }

    @Synchronized
    fun deleteRedundantTool(item: RedundantToolItem): Long {
        return item.targets.sumOf { safeDeleteFileOrDir(it) }
    }

    // ------------------------------------------------------------------------
    // Layer 4: History & Attachment Governance (Strict Whitelist — Never Touches Auth/Config)
    // ------------------------------------------------------------------------

    private fun readOnlyProfileAgentDir(context: Context, scope: AgentPersistentStorage.AgentScope, profile: String): File =
        File(context.applicationContext.filesDir, "${AgentPersistentStorage.HOST_DIR_NAME}/profiles/$profile/${scope.dirName}")

    private fun whitelistedHistoryPaths(context: Context, target: AgentHistoryTarget): List<File> {
        val profile = AgentPersistentStorage.activeProfile(context)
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
            AgentHistoryTarget.UNIFIED_AND_ACP -> {
                listOf(
                    readOnlyProfileAgentDir(context, AgentPersistentStorage.AgentScope.CONVERSATIONS, profile),
                    File(filesDir, "acp-transcripts"),
                    File(filesDir, "acp-attachments"),
                )
            }
        }
    }

    private fun inspectAgentHistories(context: Context): List<AgentHistorySummary> {
        return AgentHistoryTarget.entries.map { target ->
            var bytes = 0L
            var count = 0
            whitelistedHistoryPaths(context, target).forEach { path ->
                if (!path.exists() || isSymlink(path)) return@forEach
                if (path.isFile) {
                    bytes += path.length()
                    count += 1
                } else {
                    walkRegularFiles(path) { file ->
                        bytes += file.length()
                        count += 1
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
    }

    private fun scanHistoryOlderThanBytes(context: Context, days: Int, now: Long): Long {
        val cutoff = now - days.toLong() * DAY_MS
        var total = 0L
        AgentHistoryTarget.entries.forEach { target ->
            whitelistedHistoryPaths(context, target).forEach { path ->
                if (!path.exists() || isSymlink(path)) return@forEach
                if (path.isFile) {
                    if (path.lastModified() in 1L until cutoff) total += path.length()
                } else {
                    walkRegularFiles(path) { file ->
                        if (file.lastModified() in 1L until cutoff) total += file.length()
                    }
                }
            }
        }
        return total
    }

    /**
     * Deletes whitelisted history/transcript/log files older than [days] days.
     * Never touches credentials, auth tokens, settings, or shared memory.
     */
    @Synchronized
    fun pruneHistoryOlderThanDays(context: Context, days: Int): Long {
        if (days <= 0) return 0L
        val cutoff = System.currentTimeMillis() - days.toLong() * DAY_MS
        var reclaimed = 0L
        AgentHistoryTarget.entries.forEach { target ->
            whitelistedHistoryPaths(context, target).forEach { path ->
                if (!path.exists() || isSymlink(path)) return@forEach
                if (path.isFile) {
                    if (path.lastModified() in 1L until cutoff) {
                        val sz = path.length()
                        if (path.delete()) reclaimed += sz
                    }
                } else {
                    path.walkBottomUp()
                        .onEnter { sub -> !isSymlink(sub) }
                        .forEach { entry ->
                            if (entry == path || isSymlink(entry)) return@forEach
                            if (entry.isFile && entry.lastModified() in 1L until cutoff) {
                                val sz = entry.length()
                                if (entry.delete()) reclaimed += sz
                            } else if (entry.isDirectory && entry.list().isNullOrEmpty()) {
                                entry.delete()
                            }
                        }
                }
            }
        }
        return reclaimed
    }

    /**
     * Clears only whitelisted history/session/log subpaths for a specific [target].
     * Strictly preserves login credentials, settings, and shared memory.
     */
    @Synchronized
    fun clearAgentHistory(context: Context, target: AgentHistoryTarget): Long {
        var reclaimed = 0L
        whitelistedHistoryPaths(context, target).forEach { path ->
            if (!path.exists() || isSymlink(path)) return@forEach
            if (path.isFile) {
                val sz = path.length()
                if (path.delete()) reclaimed += sz
            } else {
                // Keep top-level whitelisted directory itself if it may be expected by daemons; clear children.
                path.listFiles().orEmpty().forEach { child ->
                    reclaimed += safeDeleteFileOrDir(child)
                }
            }
        }
        return reclaimed
    }

    // ------------------------------------------------------------------------
    // Safe Symlink-Aware File Utilities
    // ------------------------------------------------------------------------

    private fun isSymlink(file: File): Boolean =
        runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)

    private fun isActiveDownload(file: File, now: Long): Boolean =
        file.name.endsWith(".part") ||
            file.name.endsWith(".tmp") ||
            (now - file.lastModified()) in 0L until ACTIVE_DOWNLOAD_GRACE_MS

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

    private fun walkRegularFiles(root: File, onFile: (File) -> Unit) {
        if (!root.exists() || isSymlink(root)) return
        if (root.isFile) {
            onFile(root)
            return
        }
        runCatching {
            root.walkTopDown()
                .onEnter { dir -> !isSymlink(dir) }
                .forEach { entry ->
                    if (entry.isFile && !isSymlink(entry)) onFile(entry)
                }
        }
    }

    fun safeDirSize(root: File?): Long {
        if (root == null || !root.exists() || isSymlink(root)) return 0L
        if (root.isFile) return root.length()
        var total = 0L
        walkRegularFiles(root) { total += it.length() }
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
