package com.agclio.ui.settings

import com.agclio.ui.designsystem.dsGroupedCanvasColor
import com.agclio.ui.designsystem.LocalPageHeaderHeight
import androidx.compose.foundation.layout.fillMaxWidth
import com.agclio.core.resources.R
import com.agclio.data.files.AppStorageCleaner
import com.agclio.data.files.AttachedFiles
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.HubMediaResolver
import com.agclio.theme.GeminiTheme
import com.agclio.theme.applyAgclioWindowEdgeToEdge
import com.agclio.theme.resolveAppDarkTheme
import com.agclio.ui.designsystem.DsAction
import com.agclio.ui.designsystem.DsActionGroup
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusTone
import android.app.ActivityManager
import android.app.usage.StorageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Process
import android.os.storage.StorageManager
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.agclio.ui.designsystem.DsDangerRow
import androidx.compose.ui.unit.dp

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
        val initialBarStyle = when (authPreferences.getThemeModeSync()) {
            "DARK" -> SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
            "LIGHT" -> SystemBarStyle.light(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            )
            else -> SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            )
        }
        enableEdgeToEdge(
            statusBarStyle = initialBarStyle,
            navigationBarStyle = initialBarStyle
        )
        applyAgclioWindowEdgeToEdge(window)

        setContent {
            val initialThemeMode = remember { authPreferences.getThemeModeSync() }
            val themeMode by authPreferences.themeMode.collectAsStateWithLifecycle(initialValue = initialThemeMode)
            val useDarkTheme = resolveAppDarkTheme(themeMode)

            GeminiTheme(darkTheme = useDarkTheme, groupedSystemBars = true) {
                com.agclio.ui.components.AppNotificationHost {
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
        safeCache = AppStorageCleaner.SafeCacheSummary(0L, 0L, 0L, 0L, 0L),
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
    var lastAction by remember { mutableStateOf<Pair<String, DsStatusTone>?>(null) }

    fun reportAction(message: String, tone: DsStatusTone = DsStatusTone.SUCCESS) {
        lastAction = message to tone
    }

    var pendingDeleteTool by remember { mutableStateOf<AppStorageCleaner.RedundantToolItem?>(null) }
    var confirmCleanAllTools by remember { mutableStateOf(false) }
    var confirmCleanOrphans by remember { mutableStateOf(false) }
    var pendingPruneHistoryDays by remember { mutableStateOf<Int?>(null) }
    var pendingClearAgentHistory by remember { mutableStateOf<AppStorageCleaner.AgentHistorySummary?>(null) }
    var showResetConfirmation by remember { mutableStateOf(false) }
    var resetCountdown by remember { mutableIntStateOf(5) }

    fun cleanHistory(
        action: suspend () -> AppStorageCleaner.HistoryCleanup,
        successMessage: (String) -> String,
    ) {
        val previousReport = report
        isCleaning = true
        scope.launch {
            try {
                val (result, updatedReport) = withContext(Dispatchers.IO) {
                    action() to AppStorageCleaner.refreshHistoryReport(context, previousReport)
                }
                totalDataBytes = (totalDataBytes - result.reclaimedBytes).coerceAtLeast(0L)
                report = updatedReport
                val freed = Formatter.formatFileSize(context, result.reclaimedBytes)
                if (result.unifiedHistoryPending) {
                    reportAction(
                        context.getString(R.string.storage_manage_history_cleanup_pending, freed),
                        DsStatusTone.WARNING,
                    )
                } else reportAction(successMessage(freed))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                android.util.Log.w("ManageSpaceActivity", "Could not confirm history cleanup", failure)
                reportAction(context.getString(R.string.storage_manage_history_cleanup_failed), DsStatusTone.DANGER)
            } finally {
                isCleaning = false
            }
        }
    }

    fun refreshSizes() {
        if (isBusy) return
        scope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) {
                isCalculating = true
            }
            var total = 0L
            var calculatedViaStats = false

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

            if (!calculatedViaStats) {
                try {
                    val dataDir = context.dataDir
                    total = if (dataDir != null && dataDir.exists()) {
                        AppStorageCleaner.safeDirSize(dataDir)
                    } else {
                        val cache = AppStorageCleaner.safeDirSize(context.cacheDir) +
                            AppStorageCleaner.safeDirSize(context.codeCacheDir)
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

    val unifiedHistoryLabel = stringResource(R.string.storage_manage_unified_history)
    fun historyLabel(target: AppStorageCleaner.AgentHistoryTarget): String =
        if (target == AppStorageCleaner.AgentHistoryTarget.UNIFIED_AND_ACP) unifiedHistoryLabel else target.displayName

    val scroll = rememberScrollState()
    val content: @Composable () -> Unit = {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
                .then(if (!showHeader) Modifier.navigationBarsPadding() else Modifier)
                .padding(top = LocalPageHeaderHeight.current)
                .then(if (applyPageGutter) Modifier.padding(SettingsDesign.PageGutter) else Modifier),
            verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
        ) {
            lastAction?.let { (message, tone) ->
                DsHintBanner(text = message, tone = tone)
            }

            // ================================================================
            // Manual Scan Trigger (no auto-scan on open or after each deletion)
            // ================================================================
            if (!hasScanned) {
                DsSettingsGroup(1) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(SettingsDesign.PageGutter),
                        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
                    ) {
                        if (isCalculating) {
                            DsLoadingRow(label = stringResource(R.string.storage_manage_scanning))
                        } else {
                            DsEmptyState(
                                icon = DsRoundedIcons.Storage,
                                title = stringResource(R.string.storage_manage_overview),
                                subtitle = stringResource(R.string.storage_manage_scan_footer),
                                kind = DsEmptyStateKind.INLINE
                            )
                        }
                        DsButton(
                            text = if (isCalculating) stringResource(R.string.storage_manage_scanning) else stringResource(R.string.storage_manage_scan),
                            onClick = { refreshSizes() },
                            modifier = Modifier.fillMaxWidth(),
                            kind = DsButtonKind.PRIMARY,
                            enabled = !isBusy,
                            loading = isCalculating,
                        )
                    }
                }
            } else {
                DsSettingsGroup(1) {
                    DsSettingsRow(
                        title = when {
                            isCalculating -> stringResource(R.string.storage_manage_scanning)
                            isCleaning -> stringResource(R.string.storage_manage_cleaning_items)
                            else -> stringResource(R.string.storage_manage_rescan)
                        },
                        icon = DsRoundedIcons.Refresh,
                        showChevron = !isBusy,
                        enabled = !isBusy,
                        onClick = { refreshSizes() },
                    )
                }

                val sizeText: (Long) -> String? = { bytes ->
                    if (isCalculating) null else Formatter.formatFileSize(context, bytes)
                }

            // ================================================================
            // Layer 1: Full App Storage Breakdown
            // ================================================================
            DsSectionHeader(stringResource(R.string.storage_manage_overview))
            DsSettingsGroup(6, dividerStartIndent = 54.dp) { index ->
                when (index) {
                    0 -> DsSettingsRow(
                        title = stringResource(R.string.manage_space_activity_total_app_footprint),
                        subtitle = stringResource(R.string.storage_manage_app_storage_sub),
                        icon = DsRoundedIcons.Storage,
                        trailingText = if (isCalculating) {
                            stringResource(R.string.manage_space_activity_calculating_storage)
                        } else {
                            Formatter.formatFileSize(context, totalDataBytes)
                        }
                    )
                    1 -> DsSettingsRow(
                        title = stringResource(R.string.storage_manage_linux_title),
                        subtitle = stringResource(R.string.storage_manage_linux_sub),
                        icon = DsRoundedIcons.Terminal,
                        trailingText = sizeText(report.linuxRuntimesBytes)
                    )
                    2 -> DsSettingsRow(
                        title = stringResource(R.string.storage_manage_tools_title),
                        subtitle = stringResource(R.string.storage_manage_tools_sub),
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
                        title = stringResource(R.string.storage_manage_attachments_title),
                        subtitle = if (hasScanned) {
                            stringResource(R.string.storage_manage_attachments_with_sizes, Formatter.formatFileSize(context, report.chatAttachmentsBytes), Formatter.formatFileSize(context, report.acpHistoryBytes))
                        } else {
                            stringResource(R.string.storage_manage_attachments_sub)
                        },
                        icon = DsRoundedIcons.File,
                        trailingText = sizeText(report.chatAttachmentsBytes + report.acpHistoryBytes)
                    )
                    else -> DsSettingsRow(
                        title = stringResource(R.string.storage_manage_safe_cache_title),
                        subtitle = stringResource(R.string.storage_manage_safe_cache_sub),
                        icon = DsRoundedIcons.Brush,
                        trailingText = sizeText(safeCacheTotal)
                    )
                }
            }

            // ================================================================
            // Layer 2: One-Click Comprehensive Safe Cleanup
            // ================================================================
            DsSectionHeader(stringResource(R.string.storage_manage_safe_section))
            if (hasScanned && safeCacheTotal > 0L) {
                DsButton(
                    text = if (isCleaning) stringResource(R.string.storage_manage_cleaning_cache) else stringResource(R.string.storage_manage_clean_cache, Formatter.formatFileSize(context, safeCacheTotal)),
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
                                totalDataBytes = (totalDataBytes - reclaimed).coerceAtLeast(0L)
                                report = report.copy(
                                    safeCache = AppStorageCleaner.SafeCacheSummary(0L, 0L, 0L, 0L, 0L)
                                )
                                reportAction(context.getString(R.string.storage_manage_cache_cleaned, Formatter.formatFileSize(context, reclaimed)))
                                isCleaning = false
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    kind = DsButtonKind.PRIMARY,
                    enabled = !isBusy,
                    loading = isCleaning,
                )
            }
            DsSettingsGroup(4, dividerStartIndent = 54.dp) { index ->
                val sc = report.safeCache
                when (index) {
                    0 -> DsSettingsRow(
                        title = stringResource(R.string.storage_manage_preview_title),
                        subtitle = stringResource(R.string.storage_manage_preview_sub),
                        icon = DsRoundedIcons.Brush,
                        trailingText = sizeText(sc.previewCacheBytes + sc.transferCacheBytes)
                    )
                    1 -> DsSettingsRow(
                        title = stringResource(R.string.storage_manage_cli_cache_title),
                        subtitle = stringResource(R.string.storage_manage_cli_cache_sub),
                        icon = DsRoundedIcons.Terminal,
                        trailingText = sizeText(sc.agentCliCacheBytes)
                    )
                    2 -> DsSettingsRow(
                        title = stringResource(R.string.storage_manage_package_cache_title),
                        subtitle = stringResource(R.string.storage_manage_package_cache_sub),
                        icon = DsRoundedIcons.Storage,
                        trailingText = sizeText(sc.linuxPackageCacheBytes)
                    )
                    else -> DsSettingsRow(
                        title = stringResource(R.string.storage_manage_installer_cache_title),
                        subtitle = stringResource(R.string.storage_manage_installer_cache_sub),
                        icon = DsRoundedIcons.Warning,
                        trailingText = sizeText(sc.installStagingBytes)
                    )
                }
            }
            SettingsSectionFooter(stringResource(R.string.storage_manage_safe_footer))

            // ================================================================
            // Layer 3: Redundant Tools & Unused Environments
            // ================================================================
            DsSectionHeader(stringResource(R.string.storage_manage_unused_section))
            if (bulkRedundantTools.isNotEmpty()) {
                DsDangerRow(
                    label = stringResource(R.string.manage_space_bulk_tools, Formatter.formatFileSize(context, bulkRedundantBytes)),
                    icon = DsRoundedIcons.Delete,
                    enabled = !isBusy,
                    onClick = { confirmCleanAllTools = true },
                )
            }
            if (isCalculating && redundantTools.isEmpty()) {
                DsLoadingRow(label = stringResource(R.string.manage_space_activity_scanning))
            } else if (!hasScanned) {
                DsEmptyState(
                    icon = DsRoundedIcons.Search,
                    title = stringResource(R.string.storage_manage_unused_not_scanned),
                    subtitle = stringResource(R.string.storage_manage_unused_scan_hint),
                    kind = DsEmptyStateKind.INLINE
                )
            } else if (redundantTools.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Storage,
                    title = stringResource(R.string.storage_manage_unused_empty),
                    kind = DsEmptyStateKind.INLINE
                )
            } else {
                DsSettingsGroup(redundantTools.size, dividerStartIndent = 54.dp) { index ->
                    val item = redundantTools[index]
                    DsSettingsRow(
                        title = item.title,
                        subtitle = if (item.cliGeneration != null) stringResource(
                            R.string.storage_manage_inactive_cli_subtitle, item.subtitle, Formatter.formatFileSize(context, item.bytes)
                        ) else "${item.subtitle} · ${Formatter.formatFileSize(context, item.bytes)}",
                        icon = DsRoundedIcons.Terminal,
                        trailingText = stringResource(R.string.manage_space_activity_clean_item),
                        showChevron = true,
                        enabled = !isBusy,
                        onClick = { pendingDeleteTool = item }
                    )
                }
            }

            // ================================================================
            // Layer 4: History & Attachment Governance
            // ================================================================
            DsSectionHeader(stringResource(R.string.storage_manage_history_section))
            val historyGovernanceRows = buildList {
                if (report.orphanFilesCount > 0) add("orphans")
                add("prune30")
                add("prune90")
            }
            DsSettingsGroup(historyGovernanceRows.size, dividerStartIndent = 54.dp) { index ->
                when (historyGovernanceRows[index]) {
                    "orphans" -> DsSettingsRow(
                        title = stringResource(R.string.manage_space_activity_orphan_files),
                        subtitle = stringResource(
                            R.string.manage_space_activity_orphan_files_sub,
                            report.orphanFilesCount,
                            Formatter.formatFileSize(context, report.orphanFilesBytes)
                        ),
                        icon = DsRoundedIcons.Warning,
                        trailingText = stringResource(R.string.manage_space_activity_clean_item),
                        showChevron = true,
                        enabled = !isBusy,
                        onClick = { confirmCleanOrphans = true }
                    )
                    "prune30" -> DsSettingsRow(
                        title = stringResource(R.string.storage_manage_prune_row_title, 30),
                        subtitle = if (hasScanned) {
                            stringResource(R.string.storage_manage_prune_row_size, Formatter.formatFileSize(context, report.historyOlderThan30DaysBytes))
                        } else {
                            stringResource(R.string.storage_manage_prune_row_scan)
                        },
                        icon = DsRoundedIcons.History,
                        trailingText = stringResource(R.string.manage_space_activity_clean_item),
                        showChevron = true,
                        enabled = !isBusy && hasScanned && report.historyOlderThan30DaysBytes > 0L,
                        onClick = { pendingPruneHistoryDays = 30 }
                    )
                    else -> DsSettingsRow(
                        title = stringResource(R.string.storage_manage_prune_row_title, 90),
                        subtitle = if (hasScanned) {
                            stringResource(R.string.storage_manage_prune_row_size, Formatter.formatFileSize(context, report.historyOlderThan90DaysBytes))
                        } else {
                            stringResource(R.string.storage_manage_prune_row_scan)
                        },
                        icon = DsRoundedIcons.History,
                        trailingText = stringResource(R.string.manage_space_activity_clean_item),
                        showChevron = true,
                        enabled = !isBusy && hasScanned && report.historyOlderThan90DaysBytes > 0L,
                        onClick = { pendingPruneHistoryDays = 90 }
                    )
                }
            }

            if (nonEmptyAgentHistories.isNotEmpty()) {
                DsSettingsGroup(nonEmptyAgentHistories.size, dividerStartIndent = 54.dp) { index ->
                    val entry = nonEmptyAgentHistories[index]
                    DsSettingsRow(
                        title = stringResource(R.string.storage_manage_agent_history_row, historyLabel(entry.target)),
                        subtitle = stringResource(R.string.storage_manage_agent_history_row_size, entry.fileCount, Formatter.formatFileSize(context, entry.bytes)),
                        icon = DsRoundedIcons.Agent,
                        trailingText = stringResource(R.string.manage_space_activity_clean_item),
                        showChevron = true,
                        enabled = !isBusy,
                        onClick = { pendingClearAgentHistory = entry }
                    )
                }
            }
            SettingsSectionFooter(stringResource(R.string.storage_manage_history_footer))
            }

            // ================================================================
            // Danger Zone: Factory Reset
            // ================================================================
            DsSectionHeader(stringResource(R.string.manage_space_activity_danger_zone_factory_reset))
            DsDangerRow(
                label = stringResource(R.string.manage_space_activity_wipe_all_app_data),
                icon = DsRoundedIcons.Delete,
                onClick = {
                    resetCountdown = 5
                    showResetConfirmation = true
                }
            )
            SettingsSectionFooter(stringResource(R.string.manage_space_activity_performs_a_complete_wipe_of_all_app))
        }
    }

    if (showHeader) {
        DsPageFrame(
            overlayHeader = true,
            containerColor = dsGroupedCanvasColor(),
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
                        reportAction(context.getString(R.string.storage_manage_orphans_cleaned, orphanCount, Formatter.formatFileSize(context, orphanBytes)))
                        isCleaning = false
                    }
                }
            },
            onDismiss = { confirmCleanOrphans = false }
        )
    }

    fun cleanTools(items: List<AppStorageCleaner.RedundantToolItem>, successMessage: (Int, String) -> String) {
        isCleaning = true
        scope.launch {
            try {
                val removed = withContext(Dispatchers.IO) {
                    items.mapNotNull { item ->
                        try {
                            item to AppStorageCleaner.deleteRedundantTool(context, item)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            android.util.Log.w("ManageSpaceActivity", "Tool cleanup not confirmed for ${item.id}", failure)
                            null
                        }
                    }
                }
                val reclaimed = removed.sumOf { it.second }
                val environmentBytes = removed.sumOf { (item, bytes) -> if (item.cliGeneration != null) bytes else 0L }
                totalDataBytes = (totalDataBytes - reclaimed).coerceAtLeast(0L)
                val ids = removed.mapTo(mutableSetOf()) { it.first.id }
                report = report.copy(
                    linuxRuntimesBytes = (report.linuxRuntimesBytes - environmentBytes).coerceAtLeast(0L),
                    redundantTools = report.redundantTools.filterNot { it.id in ids },
                )
                val freed = Formatter.formatFileSize(context, reclaimed)
                if (removed.size < items.size) {
                    reportAction(context.getString(R.string.storage_manage_tool_cleanup_incomplete, freed), DsStatusTone.WARNING)
                } else reportAction(successMessage(removed.size, freed))
            } finally {
                isCleaning = false
            }
        }
    }

    pendingDeleteTool?.let { item ->
        DsConfirmDialog(
            title = stringResource(R.string.storage_manage_confirm_clean_title, item.title),
            message = if (item.kind == AppStorageCleaner.RedundantToolKind.RETIRED_LOCAL_RUNTIME) {
                stringResource(R.string.manage_space_retired_runtime_warning, Formatter.formatFileSize(context, item.bytes))
            } else stringResource(R.string.storage_manage_confirm_clean_detail, item.subtitle, Formatter.formatFileSize(context, item.bytes)),
            confirmLabel = stringResource(R.string.manage_space_activity_clean_item),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                pendingDeleteTool = null
                cleanTools(listOf(item)) { _, freed ->
                    context.getString(R.string.storage_manage_item_cleaned, item.title, freed)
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
                cleanTools(snapshot) { count, freed ->
                    context.getString(R.string.storage_manage_tools_cleaned, count, freed)
                }
            },
            onDismiss = { confirmCleanAllTools = false }
        )
    }

    pendingPruneHistoryDays?.let { days ->
        val expectedBytes = if (days == 30) report.historyOlderThan30DaysBytes else report.historyOlderThan90DaysBytes
        DsConfirmDialog(
            title = stringResource(R.string.storage_manage_confirm_prune_title, days),
            message = stringResource(R.string.storage_manage_confirm_prune_body, days, Formatter.formatFileSize(context, expectedBytes)),
            confirmLabel = stringResource(R.string.manage_space_activity_clean_item),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                pendingPruneHistoryDays = null
                cleanHistory({ AppStorageCleaner.pruneHistoryOlderThanDays(context, days) }) { freed ->
                    context.getString(R.string.storage_manage_history_pruned, days, freed)
                }
            },
            onDismiss = { pendingPruneHistoryDays = null }
        )
    }

    pendingClearAgentHistory?.let { entry ->
        val label = historyLabel(entry.target)
        val scopeMessage = if (entry.target == AppStorageCleaner.AgentHistoryTarget.UNIFIED_AND_ACP) {
            stringResource(R.string.storage_manage_unified_history_scope)
        } else {
            stringResource(R.string.storage_manage_agent_history_scope)
        }
        DsConfirmDialog(
            title = stringResource(R.string.storage_manage_confirm_agent_history_title, label),
            message = stringResource(R.string.storage_manage_confirm_agent_history_body, scopeMessage, entry.fileCount, Formatter.formatFileSize(context, entry.bytes)),
            confirmLabel = stringResource(R.string.manage_space_activity_clean_item),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                pendingClearAgentHistory = null
                cleanHistory({ AppStorageCleaner.clearAgentHistory(context, entry.target) }) { freed ->
                    context.getString(R.string.storage_manage_agent_history_cleared, label, freed)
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
