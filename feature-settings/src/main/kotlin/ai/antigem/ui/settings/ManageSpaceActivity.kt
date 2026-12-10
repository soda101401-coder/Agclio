package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.files.AttachedFiles
import ai.antigem.data.files.CacheJanitor
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.HubMediaResolver
import ai.antigem.theme.GeminiTheme
import ai.antigem.theme.isSystemInDarkThemeRobust
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionGroup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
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
import java.io.File
import java.nio.file.Files

private data class ResidualStorageItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val bytes: Long,
    val target: File
)

private fun safeDirSize(root: File?): Long {
    if (root == null || !root.exists()) return 0L
    if (root.isFile) {
        return runCatching { if (Files.isSymbolicLink(root.toPath())) 0L else root.length() }.getOrDefault(0L)
    }
    var total = 0L
    runCatching {
        root.walkTopDown()
            .onEnter { dir -> runCatching { !Files.isSymbolicLink(dir.toPath()) }.getOrDefault(false) }
            .forEach { f ->
                runCatching {
                    if (f.isFile && !Files.isSymbolicLink(f.toPath())) total += f.length()
                }
            }
    }
    return total
}

private fun resolveActiveReleaseName(targetDir: File): String? = runCatching {
    val active = File(targetDir, "active")
    if (!active.exists() && !Files.isSymbolicLink(active.toPath())) return null
    if (Files.isSymbolicLink(active.toPath())) {
        Files.readSymbolicLink(active.toPath()).fileName?.toString()?.takeIf { it.isNotBlank() }
    } else if (active.isFile) {
        active.readText().trim().takeIf { it.isNotBlank() }
    } else {
        active.canonicalFile.name.takeIf { it.isNotBlank() }
    }
}.getOrNull()

/** Scans app-private directories for removable residual CLI releases, download caches, and temp staging files. */
private fun scanResidualItems(context: Context): List<ResidualStorageItem> {
    val found = mutableListOf<ResidualStorageItem>()
    val filesDir = context.filesDir ?: return emptyList()

    // 1. Managed CLIs & shared tools under files/components
    val componentsRoot = File(filesDir, "components")
    if (componentsRoot.isDirectory) {
        componentsRoot.listFiles().orEmpty().forEach { componentDir ->
            if (!componentDir.isDirectory) return@forEach
            val compName = componentDir.name
            // Download cache under component
            val compCache = File(componentDir, "cache")
            if (compCache.exists()) {
                val sz = safeDirSize(compCache)
                if (sz > 0L) {
                    found += ResidualStorageItem(
                        id = compCache.absolutePath,
                        title = "$compName 下载缓存",
                        subtitle = "components/$compName/cache",
                        bytes = sz,
                        target = compCache
                    )
                }
            }
            // Temp/partial files directly inside component
            componentDir.listFiles().orEmpty().forEach { child ->
                val cname = child.name
                if (cname.endsWith(".tmp") || cname.endsWith(".part") || cname.startsWith("staging")) {
                    val sz = safeDirSize(child)
                    if (sz > 0L) {
                        found += ResidualStorageItem(
                            id = child.absolutePath,
                            title = "$compName 临时安装残留",
                            subtitle = "components/$compName/$cname",
                            bytes = sz,
                            target = child
                        )
                    }
                    return@forEach
                }
                if (!child.isDirectory || cname == "cache") return@forEach
                // Target dir (e.g., linux-arm64 / android-arm64): check inactive old releases
                val releasesDir = File(child, "releases")
                if (releasesDir.isDirectory) {
                    val activeName = resolveActiveReleaseName(child)
                    releasesDir.listFiles().orEmpty().forEach { rel ->
                        val rname = rel.name
                        val isTemp = rname.endsWith(".tmp") || rname.endsWith(".part")
                        val isInactiveRelease = activeName != null && rname != activeName
                        if (isTemp || isInactiveRelease) {
                            val sz = safeDirSize(rel)
                            if (sz > 0L) {
                                found += ResidualStorageItem(
                                    id = rel.absolutePath,
                                    title = if (isTemp) "$compName 临时版本残留" else "$compName 旧版本 ($rname)",
                                    subtitle = if (isTemp) "中断的安装包残留" else "非当前激活版本（当前：$activeName）",
                                    bytes = sz,
                                    target = rel
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // 2. Render bundle cache & partial downloads under files/render-bundle
    val renderRoot = File(filesDir, "render-bundle")
    if (renderRoot.isDirectory) {
        val renderCache = File(renderRoot, "cache")
        if (renderCache.exists()) {
            val sz = safeDirSize(renderCache)
            if (sz > 0L) {
                found += ResidualStorageItem(
                    id = renderCache.absolutePath,
                    title = "STEM 渲染缓存",
                    subtitle = "render-bundle/cache",
                    bytes = sz,
                    target = renderCache
                )
            }
        }
        renderRoot.listFiles().orEmpty().forEach { child ->
            if (child.name.endsWith(".part") || child.name.endsWith(".tmp")) {
                val sz = safeDirSize(child)
                if (sz > 0L) {
                    found += ResidualStorageItem(
                        id = child.absolutePath,
                        title = "渲染包临时下载残留",
                        subtitle = "render-bundle/${child.name}",
                        bytes = sz,
                        target = child
                    )
                }
            }
        }
    }

    // 3. Stale temp archives/downloads in filesDir root
    filesDir.listFiles().orEmpty().forEach { child ->
        val n = child.name
        if (n.endsWith(".part") || n.endsWith(".tmp") || n.startsWith("tmp-")) {
            val sz = safeDirSize(child)
            if (sz > 0L) {
                found += ResidualStorageItem(
                    id = child.absolutePath,
                    title = "临时文件 ($n)",
                    subtitle = "应用目录残留临时文件",
                    bytes = sz,
                    target = child
                )
            }
        }
    }

    return found.sortedByDescending { it.bytes }
}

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

@Composable
internal fun ManageSpaceScreen(
    onBack: () -> Unit,
    onFactoryReset: () -> Unit,
    showHeader: Boolean = true
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()

    var totalDataBytes by remember { mutableLongStateOf(0L) }
    var breakdown by remember {
        mutableStateOf(
            CacheJanitor.StorageBreakdown(
                agentPersistentBytes = 0L,
                chatAttachmentsBytes = 0L,
                previewCacheBytes = 0L,
                transferCacheBytes = 0L,
                agentCacheBytes = 0L,
                orphanFilesCount = 0,
                orphanFilesBytes = 0L,
            )
        )
    }
    var isCalculating by remember { mutableStateOf(true) }
    var residualItems by remember { mutableStateOf<List<ResidualStorageItem>>(emptyList()) }
    var pendingDeleteItem by remember { mutableStateOf<ResidualStorageItem?>(null) }
    var confirmCleanAllResiduals by remember { mutableStateOf(false) }
    var confirmCleanOrphans by remember { mutableStateOf(false) }
    var showResetConfirmation by remember { mutableStateOf(false) }
    var resetCountdown by remember { mutableIntStateOf(5) }

    fun refreshSizes() {
        scope.launch(Dispatchers.IO) {
            isCalculating = true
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
                    val cache = safeDirSize(context.cacheDir) + safeDirSize(context.codeCacheDir)
                    val dataDir = context.dataDir
                    total = if (dataDir != null && dataDir.exists()) {
                        safeDirSize(dataDir)
                    } else {
                        safeDirSize(context.filesDir) + cache
                    }
                } catch (_: Exception) {}
            }

            val inspected = runCatching { CacheJanitor.inspectStorage(context) }.getOrElse {
                CacheJanitor.StorageBreakdown(0L, 0L, 0L, 0L, 0L, 0, 0L)
            }
            val scanned = runCatching { scanResidualItems(context) }.getOrDefault(emptyList())

            withContext(Dispatchers.Main) {
                totalDataBytes = total
                breakdown = inspected
                residualItems = scanned
                isCalculating = false
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshSizes()
    }

    LaunchedEffect(showResetConfirmation) {
        if (!showResetConfirmation) return@LaunchedEffect
        while (resetCountdown > 0) {
            delay(1000L)
            resetCountdown--
        }
    }

    val residualTotalBytes = remember(residualItems) { residualItems.sumOf { it.bytes } }
    val scroll = rememberScrollState()
    val content: @Composable () -> Unit = {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
                .navigationBarsPadding()
                .then(if (showHeader) Modifier.padding(SettingsDesign.PageGutter) else Modifier),
            verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
        ) {
            DsSectionHeader(stringResource(R.string.manage_space_activity_total_app_footprint))
            DsSettingsGroup(6) { index ->
                when (index) {
                    0 -> DsSettingsRow(
                        title = stringResource(R.string.manage_space_activity_total_app_footprint),
                        icon = DsRoundedIcons.Storage,
                        trailingText = if (isCalculating) stringResource(R.string.manage_space_activity_calculating_storage)
                        else Formatter.formatFileSize(context, totalDataBytes)
                    )
                    1 -> DsSettingsRow(
                        title = stringResource(R.string.manage_space_activity_agent_persistent_data),
                        subtitle = stringResource(R.string.manage_space_activity_agent_persistent_data_sub),
                        icon = DsRoundedIcons.Agent,
                        trailingText = if (isCalculating) null else Formatter.formatFileSize(context, breakdown.agentPersistentBytes)
                    )
                    2 -> DsSettingsRow(
                        title = stringResource(R.string.manage_space_activity_chat_attachments),
                        subtitle = stringResource(R.string.manage_space_activity_chat_attachments_sub),
                        icon = DsRoundedIcons.File,
                        trailingText = if (isCalculating) null else Formatter.formatFileSize(context, breakdown.chatAttachmentsBytes)
                    )
                    3 -> DsSettingsRow(
                        title = stringResource(R.string.manage_space_activity_preview_cache),
                        icon = DsRoundedIcons.Brush,
                        trailingText = if (isCalculating) null else Formatter.formatFileSize(context, breakdown.previewCacheBytes)
                    )
                    4 -> DsSettingsRow(
                        title = stringResource(R.string.manage_space_activity_transfer_cache),
                        icon = DsRoundedIcons.Download,
                        trailingText = if (isCalculating) null else Formatter.formatFileSize(context, breakdown.transferCacheBytes)
                    )
                    else -> DsSettingsRow(
                        title = stringResource(R.string.manage_space_activity_agent_cache),
                        icon = DsRoundedIcons.Terminal,
                        trailingText = if (isCalculating) null else Formatter.formatFileSize(context, breakdown.agentCacheBytes)
                    )
                }
            }
            val safeActionsCount = if (breakdown.orphanFilesCount > 0) 2 else 1
            DsSettingsGroup(safeActionsCount) { index ->
                when (index) {
                    0 -> DsSettingsRow(
                        title = stringResource(R.string.manage_space_activity_clear_temporary_cache),
                        icon = DsRoundedIcons.Brush,
                        trailingText = if (isCalculating) null else Formatter.formatFileSize(context, breakdown.totalSafeCacheBytes),
                        enabled = !isCalculating,
                        onClick = {
                            isCalculating = true
                            scope.launch(Dispatchers.IO) {
                                runCatching {
                                    CacheJanitor.clearSafeCache(
                                        context,
                                        onClearRamCache = { HubMediaResolver.clearRamCache() },
                                    )
                                }
                                refreshSizes()
                            }
                        }
                    )
                    else -> DsSettingsRow(
                        title = stringResource(R.string.manage_space_activity_orphan_files),
                        subtitle = stringResource(
                            R.string.manage_space_activity_orphan_files_sub,
                            breakdown.orphanFilesCount,
                            Formatter.formatFileSize(context, breakdown.orphanFilesBytes)
                        ),
                        icon = DsRoundedIcons.Warning,
                        trailing = {
                            DsButton(
                                text = stringResource(R.string.manage_space_activity_clean_item),
                                kind = DsButtonKind.TEXT,
                                size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT,
                                enabled = !isCalculating,
                                onClick = { confirmCleanOrphans = true }
                            )
                        }
                    )
                }
            }
            Hint(stringResource(R.string.manage_space_activity_safe_to_clear_removes_temporary_logs_and))

            DsSectionHeader(stringResource(R.string.manage_space_activity_cleanup_title))
            if (residualItems.isNotEmpty()) {
                DsActionGroup(actions = listOf(
                    DsAction(
                        stringResource(R.string.manage_space_activity_clean_all_size, Formatter.formatFileSize(context, residualTotalBytes)),
                        { confirmCleanAllResiduals = true },
                        DsButtonKind.SECONDARY,
                        enabled = !isCalculating
                    )
                ))
            }
            if (isCalculating && residualItems.isEmpty()) {
                DsLoadingRow(label = stringResource(R.string.manage_space_activity_scanning))
            } else if (residualItems.isEmpty()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Storage,
                    title = stringResource(R.string.manage_space_activity_empty),
                    subtitle = stringResource(R.string.manage_space_activity_review),
                    kind = DsEmptyStateKind.INLINE
                )
            } else {
                DsSettingsGroup(residualItems.size) { index ->
                    val item = residualItems[index]
                    DsSettingsRow(
                        title = item.title,
                        subtitle = "${item.subtitle} · ${Formatter.formatFileSize(context, item.bytes)}",
                        icon = DsRoundedIcons.Terminal,
                        trailing = {
                            DsButton(
                                text = stringResource(R.string.manage_space_activity_clean_item),
                                kind = DsButtonKind.TEXT,
                                size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT,
                                enabled = !isCalculating,
                                onClick = { pendingDeleteItem = item }
                            )
                        }
                    )
                }
            }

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
    if (showHeader) DsPageFrame(
        header = { SettingsTopBar(stringResource(R.string.settings_dialog_open_space_manager_preview), onBack, scrolled = scroll.value > 0) }
    ) { content() }
    else content()

    if (confirmCleanOrphans) {
        val orphanCount = breakdown.orphanFilesCount
        val orphanBytes = breakdown.orphanFilesBytes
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
                isCalculating = true
                scope.launch(Dispatchers.IO) {
                    runCatching { AttachedFiles.pruneOrphans(context) }
                    refreshSizes()
                }
            },
            onDismiss = { confirmCleanOrphans = false }
        )
    }

    pendingDeleteItem?.let { item ->
        DsConfirmDialog(
            title = stringResource(R.string.manage_space_activity_confirm_item, item.title),
            message = stringResource(R.string.manage_space_activity_confirm_item_body, item.subtitle, Formatter.formatFileSize(context, item.bytes)),
            confirmLabel = stringResource(R.string.manage_space_activity_clean_item),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                pendingDeleteItem = null
                isCalculating = true
                scope.launch(Dispatchers.IO) {
                    runCatching { item.target.deleteRecursively() }
                    refreshSizes()
                }
            },
            onDismiss = { pendingDeleteItem = null }
        )
    }

    if (confirmCleanAllResiduals) {
        val snapshot = residualItems
        DsConfirmDialog(
            title = stringResource(R.string.manage_space_activity_confirm_all),
            message = stringResource(R.string.manage_space_activity_confirm_all_body, snapshot.size, Formatter.formatFileSize(context, residualTotalBytes)),
            confirmLabel = stringResource(R.string.manage_space_activity_clean_all),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                confirmCleanAllResiduals = false
                isCalculating = true
                scope.launch(Dispatchers.IO) {
                    snapshot.forEach { runCatching { it.target.deleteRecursively() } }
                    refreshSizes()
                }
            },
            onDismiss = { confirmCleanAllResiduals = false }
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
