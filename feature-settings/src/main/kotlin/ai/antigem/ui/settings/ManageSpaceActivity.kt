package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.files.AppStorageCleaner
import ai.antigem.data.files.AttachedFiles
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.HubMediaResolver
import ai.antigem.theme.GeminiTheme
import ai.antigem.theme.isSystemInDarkThemeRobust
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionGroup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import android.app.ActivityManager
import android.app.usage.StorageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.storage.StorageManager
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ManageSpaceActivity : ComponentActivity() {

    private val authPreferences: AuthPreferences by lazy { AuthPreferences.getInstance(applicationContext) }

    companion object {
        fun getComponentName(context: Context): ComponentName {
            return ComponentName(context, ManageSpaceActivity::class.java)
        }

        fun isShieldEnabled(context: Context): Boolean {
            return try {
                val state = context.packageManager.getComponentEnabledSetting(getComponentName(context))
                state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                    state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            } catch (_: Exception) {
                true
            }
        }

        fun setShieldEnabled(context: Context, enabled: Boolean) {
            try {
                val newState = if (enabled) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                } else {
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                }
                context.packageManager.setComponentEnabledSetting(
                    getComponentName(context),
                    newState,
                    PackageManager.DONT_KILL_APP
                )
            } catch (e: Exception) {
                android.util.Log.e("ManageSpaceActivity", "Failed to update ManageSpaceActivity enabled state: ${e.message}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val initialThemeMode = remember { authPreferences.getThemeModeSync() }
            val themeMode by authPreferences.themeMode.collectAsState(initial = initialThemeMode)
            val isSystemDark = isSystemInDarkThemeRobust()
            val useDarkTheme = when (themeMode) {
                "DARK" -> true
                "LIGHT" -> false
                else -> isSystemDark
            }

            GeminiTheme(darkTheme = useDarkTheme) {
                ai.antigem.ui.components.AppNotificationHost {
                    ManageSpaceScreen(
                        onBack = { finish() },
                        onFactoryReset = {
                            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                            am?.clearApplicationUserData()
                        }
                    )
                }
            }
        }
    }
}

private fun emptyStorageReport(): AppStorageCleaner.FullStorageReport =
    AppStorageCleaner.FullStorageReport(
        linuxRuntimesBytes = 0L,
        sharedComponentsBytes = 0L,
        agentPersistentBytes = 0L,
        chatAttachmentsBytes = 0L,
        acpHistoryBytes = 0L,
        safeCache = AppStorageCleaner.SafeCacheSummary(0L, 0L, 0L, 0L, 0L, 0L),
        orphanFilesCount = 0,
        orphanFilesBytes = 0L,
        redundantTools = emptyList(),
        agentHistories = emptyList(),
        historyOlderThan30DaysBytes = 0L,
        historyOlderThan90DaysBytes = 0L,
    )

@Composable
internal fun ManageSpaceScreen(
    onBack: () -> Unit,
    onFactoryReset: () -> Unit,
    showHeader: Boolean = true,
    applyPageGutter: Boolean = showHeader,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    var totalDataBytes by remember { mutableLongStateOf(0L) }
    var report by remember { mutableStateOf(emptyStorageReport()) }
    var hasScanned by remember { mutableStateOf(false) }
    var isCalculating by remember { mutableStateOf(false) }
    var isCleaning by remember { mutableStateOf(false) }
    val isBusy = isCalculating || isCleaning
    var lastActionMessage by remember { mutableStateOf<String?>(null) }

    var pendingDeleteTool by remember { mutableStateOf<AppStorageCleaner.RedundantToolItem?>(null) }
    var confirmCleanAllTools by remember { mutableStateOf(false) }
    var confirmCleanOrphans by remember { mutableStateOf(false) }
    var pendingPruneHistoryDays by remember { mutableStateOf<Int?>(null) }
    var pendingClearAgentHistory by remember { mutableStateOf<AppStorageCleaner.AgentHistorySummary?>(null) }
    var showResetConfirmation by remember { mutableStateOf(false) }
    var resetCountdown by remember { mutableIntStateOf(5) }

    fun refreshSizes() {
        if (isBusy) return
        scope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) {
                isCalculating = true
            }
            var total = 0L
            var calculatedViaStats = false

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    val storageStatsManager = context.getSystemService(Context.STORAGE_STATS_SERVICE) as? StorageStatsManager
                    if (storageStatsManager != null) {
                        val stats = storageStatsManager.queryStatsForPackage(
                            StorageManager.UUID_DEFAULT,
                            context.packageName,
                            Process.myUserHandle()
                        )
                        total = stats.dataBytes + stats.appBytes
                        calculatedViaStats = true
                    }
                } catch (e: Exception) {
                    android.util.Log.w("ManageSpaceActivity", "StorageStatsManager query failed: ${e.message}")
                }
            }

            if (!calculatedViaStats) {
                try {
                    val cache = AppStorageCleaner.safeDirSize(context.cacheDir) +
                        AppStorageCleaner.safeDirSize(context.codeCacheDir)
                    val dataDir = context.dataDir
                    total = if (dataDir != null && dataDir.exists()) {
                        AppStorageCleaner.safeDirSize(dataDir)
                    } else {
                        AppStorageCleaner.safeDirSize(context.filesDir) + cache
                    }
                } catch (_: Exception) {}
            }

            val fullReport = runCatching { AppStorageCleaner.inspectAll(context) }
                .getOrElse { emptyStorageReport() }

            withContext(Dispatchers.Main) {
                totalDataBytes = total
                report = fullReport
                hasScanned = true
                isCalculating = false
            }
        }
    }

    LaunchedEffect(showResetConfirmation) {
        if (!showResetConfirmation) return@LaunchedEffect
        while (resetCountdown > 0) {
            delay(1000L)
            resetCountdown--
        }
    }

    val safeCacheTotal = report.safeCache.totalBytes
    val redundantTools = report.redundantTools
    val bulkRedundantTools = report.bulkRedundantTools
    val bulkRedundantBytes = bulkRedundantTools.sumOf { it.bytes }
    val nonEmptyAgentHistories = remember(report.agentHistories) {
        report.agentHistories.filter { it.bytes > 0L }
    }

    val scroll = rememberScrollState()
    val content: @Composable () -> Unit = {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
                .navigationBarsPadding()
                .then(if (applyPageGutter) Modifier.padding(SettingsDesign.PageGutter) else Modifier),
            verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
        ) {
            lastActionMessage?.let { msg ->
                DsHintBanner(
                    text = msg,
                    tone = DsStatusTone.SUCCESS,
                )
            }

            // ================================================================
            // Manual Scan Trigger (no auto-scan on open or after each deletion)
            // ================================================================
            DsActionGroup(
                actions = listOf(
                    DsAction(
                        label = when {
                            isCalculating -> "正在扫描存储空间…"
                            isCleaning -> "正在清理选中项…"
                            hasScanned -> "重新扫描存储空间"
                            else -> "开始扫描存储空间"
                        },
                        onClick = { refreshSizes() },
                        kind = if (hasScanned) DsButtonKind.SECONDARY else DsButtonKind.PRIMARY,
                        enabled = !isBusy,
                    )
                )
            )
            if (!hasScanned && !isCalculating) {
                Hint("点击上方「开始扫描存储空间」后才会统计磁盘占用；清理单项后会自动更新数值，不再重复全盘扫描。")
            }

            val sizeText: (Long) -> String? = { bytes ->
                when {
                    isCalculating -> null
                    !hasScanned -> "未扫描"
                    else -> Formatter.formatFileSize(context, bytes)
                }
            }

            // ================================================================
            // Layer 1: Full App Storage Breakdown
            // ================================================================
            DsSectionHeader("存储占用总览")
            DsSettingsGroup(6) { index ->
                when (index) {
                    0 -> DsSettingsRow(
                        title = stringResource(R.string.manage_space_activity_total_app_footprint),
                        subtitle = "包含应用本体、Linux 环境、工具链、模型数据与缓存",
                        icon = DsRoundedIcons.Storage,
                        trailingText = when {
                            isCalculating -> stringResource(R.string.manage_space_activity_calculating_storage)
                            !hasScanned -> "未扫描"
                            else -> Formatter.formatFileSize(context, totalDataBytes)
                        }
                    )
                    1 -> DsSettingsRow(
                        title = "Linux 运行环境",
                        subtitle = "已安装的独立 Linux 发行版与用户主目录",
                        icon = DsRoundedIcons.Terminal,
                        trailingText = sizeText(report.linuxRuntimesBytes)
                    )
                    2 -> DsSettingsRow(
                        title = "共享组件与 CLI 工具",
                        subtitle = "各模型 CLI、本地引擎、渲染包与 ACP 工具链",
                        icon = DsRoundedIcons.Download,
                        trailingText = sizeText(report.sharedComponentsBytes)
                    )
                    3 -> DsSettingsRow(
                        title = stringResource(R.string.manage_space_activity_agent_persistent_data),
                        subtitle = stringResource(R.string.manage_space_activity_agent_persistent_data_sub),
                        icon = DsRoundedIcons.Agent,
                        trailingText = sizeText(report.agentPersistentBytes)
                    )
                    4 -> DsSettingsRow(
                        title = "聊天附件与 ACP 历史",
                        subtitle = if (hasScanned) {
                            "去重附件（${Formatter.formatFileSize(context, report.chatAttachmentsBytes)}）与 ACP 记录（${Formatter.formatFileSize(context, report.acpHistoryBytes)}）"
                        } else {
                            "去重附件与 ACP 历史记录（扫描后显示占用）"
                        },
                        icon = DsRoundedIcons.File,
                        trailingText = sizeText(report.chatAttachmentsBytes + report.acpHistoryBytes)
                    )
                    else -> DsSettingsRow(
                        title = "可安全清理的缓存与残留",
                        subtitle = "包含应用缓存、镜像下载包、Linux 包管理缓存与安装残留",
                        icon = DsRoundedIcons.Brush,
                        trailingText = sizeText(safeCacheTotal)
                    )
                }
            }

            // ================================================================
            // Layer 2: One-Click Comprehensive Safe Cleanup
            // ================================================================
            DsSectionHeader("一键全面安全清理")
            DsActionGroup(
                actions = listOf(
                    DsAction(
                        label = when {
                            isCalculating -> "正在扫描可清理空间…"
                            isCleaning -> "正在清理缓存…"
                            !hasScanned -> "请先点击上方扫描可清理空间"
                            else -> "一键安全清理（可释放 ${Formatter.formatFileSize(context, safeCacheTotal)}）"
                        },
                        onClick = {
                            isCleaning = true
                            scope.launch(Dispatchers.IO) {
                                val reclaimed = runCatching {
                                    AppStorageCleaner.clearAllSafeStorage(
                                        context = context,
                                        onClearRamCache = { HubMediaResolver.clearRamCache() },
                                    )
                                }.getOrDefault(0L)
                                withContext(Dispatchers.Main) {
                                    val delta = if (reclaimed > 0L) reclaimed else safeCacheTotal
                                    totalDataBytes = (totalDataBytes - delta).coerceAtLeast(0L)
                                    report = report.copy(
                                        safeCache = AppStorageCleaner.SafeCacheSummary(0L, 0L, 0L, 0L, 0L, 0L)
                                    )
                                    lastActionMessage = "已完成全面安全清理，本次释放 ${Formatter.formatFileSize(context, reclaimed)}。"
                                    isCleaning = false
                                }
                            }
                        },
                        kind = DsButtonKind.PRIMARY,
                        enabled = !isBusy && hasScanned && safeCacheTotal > 0L,
                    )
                )
            )
            DsSettingsGroup(5) { index ->
                val sc = report.safeCache
                when (index) {
                    0 -> DsSettingsRow(
                        title = "预览图、传输与 DSH 附件缓存",
                        subtitle = "图片缩略图、临时传输文件、DSH 历史图与日志",
                        icon = DsRoundedIcons.Brush,
                        trailingText = sizeText(sc.previewCacheBytes + sc.transferCacheBytes)
                    )
                    1 -> DsSettingsRow(
                        title = "CLI 运行与编译缓存",
                        subtitle = "XDG 缓存、Node 编译缓存与代码缓存（保留活跃锁文件）",
                        icon = DsRoundedIcons.Terminal,
                        trailingText = sizeText(sc.agentCliCacheBytes)
                    )
                    2 -> DsSettingsRow(
                        title = "Linux 镜像下载缓存",
                        subtitle = "安装发行版时留下的 rootfs 压缩包（已安装环境不受影响）",
                        icon = DsRoundedIcons.Download,
                        trailingText = sizeText(sc.linuxImageCacheBytes)
                    )
                    3 -> DsSettingsRow(
                        title = "Linux 包管理缓存",
                        subtitle = "apt / npm / pip / uv / yarn / pnpm / cargo 缓存与过期 tmp",
                        icon = DsRoundedIcons.Storage,
                        trailingText = sizeText(sc.linuxPackageCacheBytes)
                    )
                    else -> DsSettingsRow(
                        title = "安装、回滚与组件下载残留",
                        subtitle = "中断的临时安装包、usr.rollback 与组件下载缓存",
                        icon = DsRoundedIcons.Warning,
                        trailingText = sizeText(sc.installStagingBytes)
                    )
                }
            }
            Hint("一键安全清理绝不会删除你的登录凭证、API 配置、项目代码、聊天历史或正在使用的模型工具。")

            // ================================================================
            // Layer 3: Redundant Tools & Unused Environments
            // ================================================================
            DsSectionHeader("多余工具与闲置环境")
            if (bulkRedundantTools.isNotEmpty()) {
                DsActionGroup(
                    actions = listOf(
                        DsAction(
                            label = stringResource(R.string.manage_space_bulk_tools, Formatter.formatFileSize(context, bulkRedundantBytes)),
                            onClick = { confirmCleanAllTools = true },
                            kind = DsButtonKind.SECONDARY,
                            enabled = !isBusy,
                        )
                    )
                )
            }
            if (isCalculating && redundantTools.isEmpty()) {
                DsLoadingRow(label = stringResource(R.string.manage_space_activity_scanning))
            } else if (!hasScanned) {
                DsEmptyState(
                    icon = DsRoundedIcons.Search,
                    title = "尚未扫描多余工具与环境",
                    subtitle = "点击顶部「开始扫描存储空间」后检测旧版 CLI、已禁用模型的工具包及闲置 Linux 发行版。",
                    kind = DsEmptyStateKind.INLINE
                )
            } else if (redundantTools.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Storage,
                    title = "未发现多余工具或闲置环境",
                    subtitle = "旧版 CLI、已禁用模型的工具包及未选中的 Linux 发行版会显示在这里。",
                    kind = DsEmptyStateKind.INLINE
                )
            } else {
                DsSettingsGroup(redundantTools.size) { index ->
                    val item = redundantTools[index]
                    DsSettingsRow(
                        title = item.title,
                        subtitle = "${item.subtitle} · ${Formatter.formatFileSize(context, item.bytes)}",
                        icon = DsRoundedIcons.Terminal,
                        trailing = {
                            DsButton(
                                text = stringResource(R.string.manage_space_activity_clean_item),
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                                enabled = !isBusy,
                                onClick = { pendingDeleteTool = item }
                            )
                        }
                    )
                }
            }

            // ================================================================
            // Layer 4: History & Attachment Governance
            // ================================================================
            DsSectionHeader("历史记录与附件管理")
            val historyGovernanceRows = buildList {
                if (report.orphanFilesCount > 0) add("orphans")
                add("prune30")
                add("prune90")
            }
            DsSettingsGroup(historyGovernanceRows.size) { index ->
                when (historyGovernanceRows[index]) {
                    "orphans" -> DsSettingsRow(
                        title = stringResource(R.string.manage_space_activity_orphan_files),
                        subtitle = stringResource(
                            R.string.manage_space_activity_orphan_files_sub,
                            report.orphanFilesCount,
                            Formatter.formatFileSize(context, report.orphanFilesBytes)
                        ),
                        icon = DsRoundedIcons.Warning,
                        trailing = {
                            DsButton(
                                text = stringResource(R.string.manage_space_activity_clean_item),
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                                enabled = !isBusy,
                                onClick = { confirmCleanOrphans = true }
                            )
                        }
                    )
                    "prune30" -> DsSettingsRow(
                        title = "清理 30 天前的对话历史与日志",
                        subtitle = if (hasScanned) {
                            "预计可释放 ${Formatter.formatFileSize(context, report.historyOlderThan30DaysBytes)}（保留最近 30 天记录与所有登录配置）"
                        } else {
                            "扫描后显示可释放空间（保留最近 30 天记录与所有登录配置）"
                        },
                        icon = DsRoundedIcons.History,
                        trailing = {
                            DsButton(
                                text = stringResource(R.string.manage_space_activity_clean_item),
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                                enabled = !isBusy && hasScanned && report.historyOlderThan30DaysBytes > 0L,
                                onClick = { pendingPruneHistoryDays = 30 }
                            )
                        }
                    )
                    else -> DsSettingsRow(
                        title = "清理 90 天前的对话历史与日志",
                        subtitle = if (hasScanned) {
                            "预计可释放 ${Formatter.formatFileSize(context, report.historyOlderThan90DaysBytes)}（保留最近 90 天记录与所有登录配置）"
                        } else {
                            "扫描后显示可释放空间（保留最近 90 天记录与所有登录配置）"
                        },
                        icon = DsRoundedIcons.History,
                        trailing = {
                            DsButton(
                                text = stringResource(R.string.manage_space_activity_clean_item),
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                                enabled = !isBusy && hasScanned && report.historyOlderThan90DaysBytes > 0L,
                                onClick = { pendingPruneHistoryDays = 90 }
                            )
                        }
                    )
                }
            }

            if (nonEmptyAgentHistories.isNotEmpty()) {
                DsSettingsGroup(nonEmptyAgentHistories.size) { index ->
                    val entry = nonEmptyAgentHistories[index]
                    DsSettingsRow(
                        title = "按模型清理历史：${entry.target.displayName}",
                        subtitle = "${entry.fileCount} 个历史/日志文件 · ${Formatter.formatFileSize(context, entry.bytes)}",
                        icon = DsRoundedIcons.Agent,
                        trailing = {
                            DsButton(
                                text = stringResource(R.string.manage_space_activity_clean_item),
                                kind = DsButtonKind.TEXT,
                                size = DsButtonSize.COMPACT,
                                enabled = !isBusy,
                                onClick = { pendingClearAgentHistory = entry }
                            )
                        }
                    )
                }
            }
            Hint("历史记录清理仅针对各模型的会话与日志子目录，严格保留登录态、API 密钥、配置文件与共享记忆。")

            // ================================================================
            // Danger Zone: Factory Reset
            // ================================================================
            DsSectionHeader(stringResource(R.string.manage_space_activity_danger_zone_factory_reset))
            DsSettingsGroup(1) {
                DsSettingsRow(
                    title = stringResource(R.string.manage_space_activity_wipe_all_app_data),
                    icon = DsRoundedIcons.Delete,
                    destructive = true,
                    showChevron = true,
                    onClick = {
                        resetCountdown = 5
                        showResetConfirmation = true
                    }
                )
            }
            Hint(stringResource(R.string.manage_space_activity_performs_a_complete_wipe_of_all_app))
        }
    }

    if (showHeader) {
        DsPageFrame(
            header = {
                SettingsTopBar(
                    stringResource(R.string.settings_dialog_open_space_manager_preview),
                    onBack,
                    scrolled = scroll.value > 0
                )
            }
        ) { content() }
    } else {
        content()
    }

    // ========================================================================
    // Confirmation Dialogs
    // ========================================================================

    if (confirmCleanOrphans) {
        val orphanCount = report.orphanFilesCount
        val orphanBytes = report.orphanFilesBytes
        DsConfirmDialog(
            title = stringResource(R.string.manage_space_activity_confirm_orphans),
            message = stringResource(
                R.string.manage_space_activity_confirm_orphans_body,
                orphanCount,
                Formatter.formatFileSize(context, orphanBytes)
            ),
            confirmLabel = stringResource(R.string.manage_space_activity_clean_item),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                confirmCleanOrphans = false
                isCleaning = true
                scope.launch(Dispatchers.IO) {
                    runCatching { AttachedFiles.pruneOrphans(context) }
                    withContext(Dispatchers.Main) {
                        totalDataBytes = (totalDataBytes - orphanBytes).coerceAtLeast(0L)
                        report = report.copy(
                            orphanFilesCount = 0,
                            orphanFilesBytes = 0L,
                            chatAttachmentsBytes = (report.chatAttachmentsBytes - orphanBytes).coerceAtLeast(0L)
                        )
                        lastActionMessage = "已清理 $orphanCount 个孤立附件（约 ${Formatter.formatFileSize(context, orphanBytes)}）。"
                        isCleaning = false
                    }
                }
            },
            onDismiss = { confirmCleanOrphans = false }
        )
    }

    pendingDeleteTool?.let { item ->
        DsConfirmDialog(
            title = "确认清理：${item.title}",
            message = if (item.kind == AppStorageCleaner.RedundantToolKind.RETIRED_LOCAL_RUNTIME) {
                stringResource(R.string.manage_space_retired_runtime_warning, Formatter.formatFileSize(context, item.bytes))
            } else "${item.subtitle}\n\n预计释放：${Formatter.formatFileSize(context, item.bytes)}",
            confirmLabel = stringResource(R.string.manage_space_activity_clean_item),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                pendingDeleteTool = null
                isCleaning = true
                scope.launch(Dispatchers.IO) {
                    val reclaimed = runCatching { AppStorageCleaner.deleteRedundantTool(item) }.getOrDefault(0L)
                    withContext(Dispatchers.Main) {
                        val delta = if (reclaimed > 0L) reclaimed else item.bytes
                        totalDataBytes = (totalDataBytes - delta).coerceAtLeast(0L)
                        report = report.copy(
                            redundantTools = report.redundantTools.filterNot { it == item }
                        )
                        lastActionMessage = "已清理「${item.title}」，释放 ${Formatter.formatFileSize(context, reclaimed)}。"
                        isCleaning = false
                    }
                }
            },
            onDismiss = { pendingDeleteTool = null }
        )
    }

    if (confirmCleanAllTools) {
        val snapshot = bulkRedundantTools
        DsConfirmDialog(
            title = stringResource(R.string.manage_space_bulk_tools_title),
            message = stringResource(R.string.manage_space_bulk_tools_detail, snapshot.size, Formatter.formatFileSize(context, bulkRedundantBytes)),
            confirmLabel = stringResource(R.string.manage_space_activity_clean_all),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                confirmCleanAllTools = false
                isCleaning = true
                scope.launch(Dispatchers.IO) {
                    val reclaimed = snapshot.sumOf {
                        runCatching { AppStorageCleaner.deleteRedundantTool(it) }.getOrDefault(0L)
                    }
                    withContext(Dispatchers.Main) {
                        val removed = snapshot.toSet()
                        val delta = if (reclaimed > 0L) reclaimed else snapshot.sumOf { it.bytes }
                        totalDataBytes = (totalDataBytes - delta).coerceAtLeast(0L)
                        report = report.copy(
                            redundantTools = report.redundantTools.filterNot { it in removed }
                        )
                        lastActionMessage = "已清理 ${snapshot.size} 项多余工具与环境，共释放 ${Formatter.formatFileSize(context, reclaimed)}。"
                        isCleaning = false
                    }
                }
            },
            onDismiss = { confirmCleanAllTools = false }
        )
    }

    pendingPruneHistoryDays?.let { days ->
        val expectedBytes = if (days == 30) report.historyOlderThan30DaysBytes else report.historyOlderThan90DaysBytes
        DsConfirmDialog(
            title = "清理 $days 天前的历史记录",
            message = "将删除各模型超过 $days 天未更新的会话历史与运行日志（预计释放 ${Formatter.formatFileSize(context, expectedBytes)}）。\n\n登录凭证、API 配置、项目代码与共享记忆将被严格保留。",
            confirmLabel = stringResource(R.string.manage_space_activity_clean_item),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                pendingPruneHistoryDays = null
                isCleaning = true
                scope.launch(Dispatchers.IO) {
                    val reclaimed = runCatching { AppStorageCleaner.pruneHistoryOlderThanDays(context, days) }.getOrDefault(0L)
                    withContext(Dispatchers.Main) {
                        val delta = if (reclaimed > 0L) reclaimed else expectedBytes
                        totalDataBytes = (totalDataBytes - delta).coerceAtLeast(0L)
                        report = report.copy(
                            historyOlderThan30DaysBytes = if (days <= 30) 0L else (report.historyOlderThan30DaysBytes - delta).coerceAtLeast(0L),
                            historyOlderThan90DaysBytes = if (days <= 90) 0L else (report.historyOlderThan90DaysBytes - delta).coerceAtLeast(0L)
                        )
                        lastActionMessage = "已清理 $days 天前的历史记录，释放 ${Formatter.formatFileSize(context, reclaimed)}。"
                        isCleaning = false
                    }
                }
            },
            onDismiss = { pendingPruneHistoryDays = null }
        )
    }

    pendingClearAgentHistory?.let { entry ->
        DsConfirmDialog(
            title = "清空 ${entry.target.displayName} 历史记录",
            message = "${entry.description}\n\n将清理 ${entry.fileCount} 个文件，预计释放 ${Formatter.formatFileSize(context, entry.bytes)}。此操作不可撤销。",
            confirmLabel = stringResource(R.string.manage_space_activity_clean_item),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                pendingClearAgentHistory = null
                isCleaning = true
                scope.launch(Dispatchers.IO) {
                    val reclaimed = runCatching { AppStorageCleaner.clearAgentHistory(context, entry.target) }.getOrDefault(0L)
                    withContext(Dispatchers.Main) {
                        val delta = if (reclaimed > 0L) reclaimed else entry.bytes
                        totalDataBytes = (totalDataBytes - delta).coerceAtLeast(0L)
                        report = report.copy(
                            agentHistories = report.agentHistories.filterNot { it.target == entry.target }
                        )
                        lastActionMessage = "已清空「${entry.target.displayName}」历史记录，释放 ${Formatter.formatFileSize(context, reclaimed)}。"
                        isCleaning = false
                    }
                }
            },
            onDismiss = { pendingClearAgentHistory = null }
        )
    }

    if (showResetConfirmation) {
        val confirmText = if (resetCountdown > 0) {
            stringResource(R.string.manage_space_activity_reset_countdown, stringResource(R.string.manage_space_activity_delete_everything), resetCountdown)
        } else {
            stringResource(R.string.manage_space_activity_delete_everything)
        }
        DsConfirmDialog(
            title = stringResource(R.string.manage_space_activity_confirm_full_reset),
            message = stringResource(R.string.manage_space_activity_are_you_sure_you_want_to_wipe),
            confirmLabel = confirmText,
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            confirmEnabled = resetCountdown == 0,
            onConfirm = {
                if (resetCountdown == 0) {
                    showResetConfirmation = false
                    onFactoryReset()
                }
            },
            onDismiss = { showResetConfirmation = false },
            destructive = true
        )
    }
}
