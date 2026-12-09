package ai.antigem.ui.settings

import androidx.compose.foundation.layout.navigationBarsPadding
import ai.antigem.ui.designsystem.DsEmptyState

import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent

import ai.antigem.ui.designsystem.DsIndeterminateProgress
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsProgress

import ai.antigem.ui.designsystem.DsStatusTone

import ai.antigem.ui.designsystem.DsHintBanner

import ai.antigem.theme.AntiGemDesign

import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.SharedAndroidSdk
import ai.antigem.data.local.SharedTool
import ai.antigem.data.local.SharedToolInventory
import ai.antigem.data.local.SharedTools
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsContentDialog
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.Icon
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalUriHandler
import ai.antigem.ui.components.bouncyVerticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import android.text.format.Formatter
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun SharedToolsScreen(cardBg: Color) {
    val context = LocalContext.current
    val states by SharedTools.states.collectAsState()
    val runtimeFlow = remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
    val runtime by runtimeFlow.collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    // Completion revisions survive StateFlow conflation for very short version changes.
    val revisions = states.mapValues { it.value.inventoryRevision }
    var inventoryRetry by remember { mutableStateOf(0) }
    val inventoryResult by produceState<Result<Map<SharedTool, ai.antigem.data.local.SharedToolInventory>>?>(null, revisions, inventoryRetry) {
        value = null
        try {
            value = Result.success(SharedTools.inventory(context))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            value = Result.failure(failure)
        }
    }
    val inventory = inventoryResult?.getOrNull()
    val sdkStatus by produceState<SharedAndroidSdk.SdkStatus?>(null, revisions, runtime.id) {
        value = SharedAndroidSdk.prepare(context, runtime.id)
    }
    val currentEnvDevTools by produceState<Map<SharedTool, SharedTools.EnvToolStatus>>(emptyMap(), revisions, inventoryRetry, runtime.id) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val currentId = runtime.id
            val env = SharedTools.installedEnvironment(context, currentId)
                ?: return@withContext emptyMap()
            SharedTool.entries.filterNot { it.sdkData }.associateWith { tool ->
                SharedTools.inspectEnvironmentDevTool(context, env, tool)
            }
        }
    }
    var menuTool by remember { mutableStateOf<SharedTool?>(null) }
    var licenseTool by remember { mutableStateOf<SharedTool?>(null) }
    var versionTool by remember { mutableStateOf<SharedTool?>(null) }
    var advancedTool by remember { mutableStateOf<SharedTool?>(null) }
    var confirmRemoveTool by remember { mutableStateOf<SharedTool?>(null) }
    confirmRemoveTool?.let { tool ->
        val sizeText = inventory?.get(tool)?.takeIf { it.bytes > 0L }?.let { Formatter.formatFileSize(context, it.bytes) }
        DsConfirmDialog(
            title = "卸载并删除 ${tool.title}",
            message = buildString {
                append("将停用挂载并永久删除已下载的 ${tool.title} 文件")
                if (sizeText != null) append("（释放约 $sizeText）")
                append("，之后随时可重新安装。")
            },
            confirmLabel = "卸载并删除",
            dismissLabel = "取消",
            destructive = true,
            onDismiss = { confirmRemoveTool = null },
            onConfirm = {
                confirmRemoveTool = null
                SharedTools.remove(context, tool)
            }
        )
    }
    advancedTool?.let { tool ->
        val info = inventory?.get(tool)
        val envTool = currentEnvDevTools[tool]
        val busy = states[tool]?.running == true
        val canImportPortable = SharedTools.canImportPortableTool(context, tool)
        val alreadyInStore = envTool?.version != null &&
            info?.releases?.any { it.version == envTool.version } == true
        val canExportPortable = envTool?.path?.startsWith("/opt/agclio/kernel-tools/") == true && !alreadyInStore
        val canInstallNative = SharedTools.canInstallNative(context, tool)
        DsContentDialog(
            onDismiss = { advancedTool = null },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(vertical = 12.dp)
            ) {
                DsSectionHeader("${tool.title} · 高级操作", modifier = Modifier.padding(horizontal = SettingsDesign.PageGutter))
                if (canImportPortable) {
                    DsActionItem(
                        text = {
                            Column {
                                Text("离线复制到当前 Linux 环境")
                                Text(
                                    "复制已下载版本到当前容器，不依赖运行时挂载",
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        enabled = !busy,
                        onClick = { advancedTool = null; SharedTools.importPortableTool(context, tool) },
                    )
                }
                if (canExportPortable) {
                    DsActionItem(
                        text = {
                            Column {
                                Text("导出当前版本到公共仓库")
                                Text(
                                    "保留当前安装，不自动切换其他环境",
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        enabled = !busy,
                        onClick = { advancedTool = null; SharedTools.exportPortableTool(context, tool, runtime.id) },
                    )
                }
                if (canInstallNative) {
                    DsActionItem(
                        text = {
                            Column {
                                Text("使用原生包管理器安装")
                                Text(
                                    "通过当前环境的软件源安装原生软件包",
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        enabled = !busy,
                        onClick = { advancedTool = null; SharedTools.installNative(context, tool) },
                    )
                    DsActionItem(
                        text = {
                            Column {
                                Text("仅使用本地原生缓存安装")
                                Text(
                                    "不联网下载，缺少依赖或索引时直接报错",
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        enabled = !busy,
                        onClick = { advancedTool = null; SharedTools.installNative(context, tool, cachedOnly = true) },
                    )
                }
            }
        }
    }
    versionTool?.let { tool ->
        var attempts by remember(tool) { mutableStateOf(0) }
        val choices by produceState<Result<List<String>>?>(null, tool, attempts) {
            value = null
            try {
                value = Result.success(SharedTools.onlineVersions(context, tool))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                value = Result.failure(failure)
            }
        }
        val installed = inventory?.get(tool)
        DsContentDialog(
            onDismiss = { versionTool = null },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(vertical = 12.dp)
            ) {
                DsSectionHeader(
                    stringResource(R.string.shared_tools_online_versions, tool.title),
                    modifier = Modifier.padding(horizontal = SettingsDesign.PageGutter)
                )
                val result = choices
                when {
                    result == null -> DsLoadingRow(stringResource(R.string.shared_tools_loading), modifier = Modifier.padding(horizontal = SettingsDesign.PageGutter))
                    result.isFailure -> {
                        DsHintBanner(
                            text = result.exceptionOrNull()?.message.orEmpty(),
                            tone = DsStatusTone.DANGER,
                            modifier = Modifier.padding(horizontal = SettingsDesign.PageGutter)
                        )
                        DsActionItem(text = { Text(stringResource(R.string.shared_tools_retry)) },
                            onClick = { attempts++ })
                    }
                    result.getOrNull().isNullOrEmpty() -> DsEmptyState(icon = DsRoundedIcons.Download, title = stringResource(R.string.shared_tools_no_online_versions))
                    else -> result.getOrThrow().forEach { release ->
                        val local = installed?.releases?.any { it.version == release } == true
                        DsActionItem(text = {
                            Column {
                                Text(release)
                                if (local) Text(stringResource(R.string.shared_tools_online_installed),
                                    style = AntiGemDesign.typography.rowSubtitle)
                            }
                        }, selected = installed?.active == release,
                            enabled = states[tool]?.running != true && installed?.active != release,
                            onClick = {
                                versionTool = null
                                if (local) SharedTools.select(context, tool, release)
                                else SharedTools.install(context, tool, requestedVersion = release)
                            })
                    }
                }
            }
        }
    }
    val uriHandler = LocalUriHandler.current
    licenseTool?.let { tool ->
        DsContentDialog(
            onDismiss = { licenseTool = null },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                DsSectionHeader(
                    stringResource(R.string.shared_tools_sdk_license),
                    modifier = Modifier.padding(horizontal = SettingsDesign.PageGutter)
                )
                Text(stringResource(R.string.shared_tools_sdk_license_note), modifier = Modifier.padding(SettingsDesign.PageGutter),
                    style = AntiGemDesign.typography.rowSubtitle)
                DsActionItem(text = { Text(stringResource(R.string.shared_tools_sdk_terms)) },
                    onClick = { uriHandler.openUri("https://developer.android.com/studio#terms-and-conditions") })
                DsActionItem(text = { Text(stringResource(R.string.shared_tools_sdk_accept)) },
                    onClick = { licenseTool = null; SharedTools.install(context, tool, acceptedSdkLicense = true) })
                DsActionItem(text = { Text(stringResource(R.string.shared_tools_sdk_cancel)) },
                    onClick = { licenseTool = null })
            }
        }
    }
    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        if (inventoryResult == null) DsLoadingRow(stringResource(R.string.shared_tools_loading))
        inventoryResult?.exceptionOrNull()?.let { error ->
            DsHintBanner(text = error.message.orEmpty(), tone = DsStatusTone.DANGER)
        }
        inventory?.let { data ->
            Text(stringResource(R.string.shared_tools_storage,
                Formatter.formatFileSize(context, data.values.sumOf { it.bytes })),
                style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val cacheBytes = data.values.sumOf { it.cacheBytes }
            if (cacheBytes > 0L) Text(stringResource(R.string.shared_tools_cached_downloads,
                Formatter.formatFileSize(context, cacheBytes)),
                style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        CliRepositoryImportSection(cardBg = cardBg, runtime = runtime, refreshRevision = inventoryRetry)
        val localCliSandboxFlow = remember(context) { ai.antigem.data.local.LocalCliSandboxPrefs.observeEnabled(context) }
        val localCliSandbox by localCliSandboxFlow.collectAsState()
        DsSettingsGroup(1, containerColor = cardBg) {
            DsSettingsRow(
                title = "CLI 嵌套沙盒",
                subtitle = "默认关闭（安卓已有应用沙盒，避免 PRoot/Termux 下 bubblewrap 报错）；开启后允许 Codex / Claude / AGY / Paseo 使用原生沙盒，新建或重连会话生效",
                onClick = {
                    ai.antigem.data.local.LocalCliSandboxPrefs.setEnabled(context, !localCliSandbox)
                },
                trailing = {
                    ai.antigem.ui.designsystem.DsSwitch(
                        checked = localCliSandbox,
                        onCheckedChange = { enabled ->
                            ai.antigem.data.local.LocalCliSandboxPrefs.setEnabled(context, enabled)
                        }
                    )
                }
            )
        }
        val groups = listOf(
            R.string.shared_tools_languages to listOf(SharedTool.NODE, SharedTool.PYTHON, SharedTool.BUN, SharedTool.GO, SharedTool.RUST, SharedTool.JAVA, SharedTool.UV),
            R.string.shared_tools_commands to listOf(SharedTool.GIT, SharedTool.RIPGREP, SharedTool.JQ, SharedTool.FD, SharedTool.CODEX_ACP),
            R.string.shared_tools_build to listOf(SharedTool.GRADLE, SharedTool.CMAKE, SharedTool.NINJA),
            R.string.shared_tools_android to listOf(SharedTool.ANDROID_BUILD_TOOLS, SharedTool.ANDROID_PLATFORM_36,
                SharedTool.ANDROID_PLATFORM_37_1, SharedTool.ANDROID_JAVA_TOOLS, SharedTool.ANDROID_NDK_28)
        )
        groups.forEach { (label, tools) ->
            DsSectionHeader(stringResource(label))
            if (label == R.string.shared_tools_android) {
                var showSdkNote by remember { mutableStateOf(false) }
                DsDisclosureHeader(title = "Android SDK / NDK 说明", expanded = showSdkNote, onToggle = { showSdkNote = !showSdkNote }, compact = true)
                DsExpandableContent(expanded = showSdkNote) {
                    Text(stringResource(R.string.shared_tools_android_note), style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val sdk = sdkStatus
                val missing = sdk?.missing.orEmpty()
                val canImportSdk = SharedTools.canImportAndroidSdk(context, runtime.id)
                val importingSdk = states[SharedTool.ANDROID_BUILD_TOOLS]?.running == true
                DsSettingsGroup(if (canImportSdk) 2 else 1, containerColor = cardBg) { index ->
                    if (index == 1) {
                        DsSettingsRow(title = "离线导入 Android SDK",
                            subtitle = "独立安装到当前 Linux 环境，包含已下载的 SDK / NDK 组件",
                            enabled = !importingSdk && sdk != null && missing.isEmpty(),
                            onClick = { SharedTools.importAndroidSdk(context, runtime.id) })
                    } else DsSettingsRow(title = stringResource(R.string.shared_tools_sdk_view),
                        subtitle = when {
                            sdk == null -> stringResource(R.string.shared_tools_loading)
                            sdk.error != null -> sdk.error
                            missing.isNotEmpty() -> missing.joinToString(" · ") { it.title }
                            else -> if (sdk.assembled) "当前环境独立安装" else "仓库已就绪，请导入当前环境"
                        },
                        trailingText = when {
                            sdk == null -> null
                            sdk.assembled -> stringResource(R.string.shared_tools_sdk_assembled)
                            else -> stringResource(R.string.shared_tools_sdk_pending)
                        })
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                tools.forEach { tool ->
                    val state = states[tool]
                    val info = inventory?.get(tool)
                    val version = info?.active
                    val hasReleases = info?.releases?.isNotEmpty() == true
                    val busy = state?.running == true
                    val retry = state?.retryInstall == true
                    val downloadedBytes = state?.downloadedBytes
                    val totalBytes = state?.totalBytes
                    val extracting = state?.extracting == true
                    val downloadFraction = if (downloadedBytes != null && totalBytes != null && totalBytes > 0L && !extracting) {
                        (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                    } else null
                    val envTool = currentEnvDevTools[tool]
                    val readyInEnv = envTool?.installed == true && envTool.compatible
                    val installedAny = version != null || readyInEnv || hasReleases
                    val status = when {
                        busy && extracting -> "解压中"
                        busy && downloadFraction != null -> "${(downloadFraction * 100).toInt()}%"
                        busy && downloadedBytes != null -> stringResource(R.string.shared_tools_downloaded,
                            Formatter.formatFileSize(context, downloadedBytes))
                        busy -> stringResource(R.string.shared_tools_working)
                        readyInEnv -> envTool?.version ?: version ?: "已安装"
                        version != null -> version
                        hasReleases -> "已暂停挂载"
                        inventoryResult?.isFailure == true -> "读取失败"
                        inventory == null -> stringResource(R.string.shared_tools_loading)
                        else -> tool.source
                    }
                    val sizeLabel = info?.takeIf { it.bytes > 0L }?.let { Formatter.formatFileSize(context, it.bytes) }
                    val metaLine = buildList {
                        add(status)
                        if (sizeLabel != null && installedAny) add(sizeLabel)
                    }.joinToString(" · ")
                    val alreadyInStore = envTool?.version != null &&
                        info?.releases?.any { it.version == envTool.version } == true
                    val hasAdvancedActions = SharedTools.canImportPortableTool(context, tool) ||
                        (envTool?.path?.startsWith("/opt/agclio/kernel-tools/") == true && !alreadyInStore) ||
                        SharedTools.canInstallNative(context, tool)
                    val cacheBytes = info?.cacheBytes ?: 0L
                    val hasMenuItems = installedAny || tool.onlineVersions || hasAdvancedActions || cacheBytes > 0L

                    SettingsContentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                                ) {
                                    if (readyInEnv || version != null) {
                                        Box(
                                            Modifier
                                                .size(7.dp)
                                                .clip(CircleShape)
                                                .background(QuotaGreen)
                                        )
                                    }
                                    Text(
                                        text = tool.title,
                                        style = AntiGemDesign.typography.rowTitle,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Text(
                                    text = metaLine,
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            when {
                                busy -> DsButton(
                                    text = stringResource(R.string.shared_tools_cancel),
                                    kind = DsButtonKind.SECONDARY,
                                    minHeight = 34.dp,
                                    onClick = { SharedTools.cancel(tool) }
                                )
                                retry -> DsButton(
                                    text = stringResource(R.string.shared_tools_retry),
                                    kind = DsButtonKind.PRIMARY,
                                    minHeight = 34.dp,
                                    enabled = SharedTools.supported(context),
                                    onClick = {
                                        if (tool.sdkData) licenseTool = tool
                                        else SharedTools.install(context, tool, requestedVersion = state?.requestedVersion)
                                    }
                                )
                                !installedAny -> DsButton(
                                    text = stringResource(R.string.shared_tools_install),
                                    kind = DsButtonKind.PRIMARY,
                                    minHeight = 34.dp,
                                    enabled = SharedTools.supported(context),
                                    onClick = {
                                        if (tool.sdkData) licenseTool = tool
                                        else SharedTools.install(context, tool)
                                    }
                                )
                                version == null && hasReleases -> DsButton(
                                    text = "恢复挂载",
                                    kind = DsButtonKind.SECONDARY,
                                    minHeight = 34.dp,
                                    onClick = {
                                        info?.releases?.firstOrNull()?.version?.let { v ->
                                            SharedTools.select(context, tool, v)
                                        }
                                    }
                                )
                            }

                            if (hasMenuItems && !busy) {
                                Box {
                                    DsIconButton(
                                        icon = DsRoundedIcons.More,
                                        label = "${tool.title} 更多操作",
                                        onClick = { menuTool = tool },
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    DsAnchoredPopup(
                                        expanded = menuTool == tool,
                                        onDismissRequest = { if (menuTool == tool) menuTool = null },
                                        fitContent = true
                                    ) {
                                        if (installedAny) {
                                            DsActionItem(
                                                text = { Text("更新到最新版") },
                                                leadingIcon = { Icon(DsRoundedIcons.Refresh, null) },
                                                enabled = SharedTools.supported(context),
                                                onClick = {
                                                    menuTool = null
                                                    if (tool.sdkData) licenseTool = tool
                                                    else SharedTools.install(context, tool)
                                                }
                                            )
                                        }
                                        if (info != null && info.releases.size > 1) {
                                            info.releases.forEach { release ->
                                                DsActionItem(
                                                    text = { Text("切换为 ${release.version}") },
                                                    leadingIcon = {
                                                        if (version == release.version) Icon(DsRoundedIcons.Check, null)
                                                        else Icon(DsRoundedIcons.Download, null)
                                                    },
                                                    selected = version == release.version,
                                                    onClick = {
                                                        menuTool = null
                                                        if (version != release.version) {
                                                            SharedTools.select(context, tool, release.version)
                                                        }
                                                    }
                                                )
                                            }
                                        }
                                        if (tool.onlineVersions) {
                                            DsActionItem(
                                                text = { Text(if (installedAny) "安装其他版本…" else "选择版本安装…") },
                                                leadingIcon = { Icon(DsRoundedIcons.Download, null) },
                                                enabled = SharedTools.supported(context),
                                                onClick = { menuTool = null; versionTool = tool }
                                            )
                                        }
                                        if (version != null) {
                                            DsActionItem(
                                                text = { Text("暂停挂载") },
                                                leadingIcon = { Icon(DsRoundedIcons.Stop, null) },
                                                onClick = { menuTool = null; SharedTools.select(context, tool, null) }
                                            )
                                        }
                                        if (cacheBytes > 0L) {
                                            DsActionItem(
                                                text = { Text("清理缓存（${Formatter.formatFileSize(context, cacheBytes)}）") },
                                                leadingIcon = { Icon(DsRoundedIcons.Delete, null) },
                                                enabled = SharedTools.supported(context),
                                                onClick = { menuTool = null; SharedTools.clearDownloadCache(context, tool) }
                                            )
                                        }
                                        if (hasAdvancedActions) {
                                            DsActionItem(
                                                text = { Text("高级安装方式…") },
                                                leadingIcon = { Icon(DsRoundedIcons.Settings, null) },
                                                onClick = { menuTool = null; advancedTool = tool }
                                            )
                                        }
                                        if (hasReleases || version != null) {
                                            DsHairlineDivider()
                                            DsActionItem(
                                                text = { Text("卸载并删除", color = AppColors.danger) },
                                                leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = AppColors.danger) },
                                                onClick = { menuTool = null; confirmRemoveTool = tool }
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (busy) {
                            val barModifier = Modifier.fillMaxWidth().padding(top = AntiGemDesign.spacing.sm)
                            when {
                                extracting -> DsIndeterminateProgress("正在校验并解压…", modifier = barModifier)
                                downloadFraction != null && downloadedBytes != null && totalBytes != null ->
                                    DsProgress(
                                        progress = downloadFraction,
                                        label = "${Formatter.formatFileSize(context, downloadedBytes)} / ${Formatter.formatFileSize(context, totalBytes)}",
                                        modifier = barModifier,
                                        showPercent = true
                                    )
                                else -> DsIndeterminateProgress(status, modifier = barModifier)
                            }
                        }

                        if (!state?.message.isNullOrBlank()) {
                            if (state?.failed == true) {
                                DsHintBanner(
                                    text = state?.message.orEmpty(),
                                    tone = DsStatusTone.DANGER,
                                    modifier = Modifier.padding(top = AntiGemDesign.spacing.sm)
                                )
                            } else {
                                Text(
                                    text = state?.message.orEmpty(),
                                    modifier = Modifier.padding(top = AntiGemDesign.spacing.xs),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = AntiGemDesign.typography.rowSubtitle
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CliRepositoryImportSection(
    cardBg: Color,
    runtime: ai.antigem.data.local.RuntimeEnvironment,
    refreshRevision: Int,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cliJobs by remember(context) { LocalCliJobs.observe(context) }.collectAsState(initial = emptyMap())
    var refreshTick by remember { mutableStateOf(0) }
    val revisions = cliJobs.mapValues { it.value.inventoryRevision }
    val environments by produceState<List<SharedTools.EnvironmentTarget>>(emptyList(), refreshTick, refreshRevision, runtime) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            SharedTools.installedEnvironments(context)
        }
    }
    val envStatuses by produceState<Map<String, List<SharedTools.EnvToolStatus>>?>(null, environments, runtime, refreshTick, refreshRevision, revisions) {
        val inspected = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            environments.associate { env -> env.id to SharedTools.cliTools.map { tool ->
                SharedTools.inspectEnvironmentCli(context, env, tool.id)
            } }
        }
        value = inspected
        // Only the selected environment needs live version fallback; known releases are immediate.
        val current = inspected[runtime.id].orEmpty()
        if (current.any { it.installed && it.compatible && it.version == null }) {
            val resolved = current.map { SharedTools.readCliVersionForDisplay(runtime, it) }
            value = inspected + (runtime.id to resolved)
        }
    }
    val cliInventoryResult by produceState<Result<Map<String, SharedToolInventory>>?>(null, refreshTick, refreshRevision, revisions) {
        value = null
        try {
            value = Result.success(SharedTools.cliInventories(context))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            value = Result.failure(failure)
        }
    }
    val cliInventories = cliInventoryResult?.getOrNull().orEmpty()
    val currentStatuses = envStatuses?.get(runtime.id).orEmpty().associateBy { it.toolId }
    val jobBusy = cliJobs.values.any { it.running }
    var showImportSheet by remember { mutableStateOf(false) }
    var showCaptureSheet by remember { mutableStateOf(false) }
    var selectedTools by remember { mutableStateOf(setOf("agy", "codex")) }
    var selectedEnvs by remember { mutableStateOf<Set<String>>(emptySet()) }
    var importBusy by remember { mutableStateOf(false) }
    var importFeedback by remember { mutableStateOf<List<SharedTools.ImportOutcome>>(emptyList()) }

    DsSectionHeader("Agent CLI · ${environments.firstOrNull { it.id == runtime.id }?.title ?: runtime.id}")
    cliInventoryResult?.exceptionOrNull()?.let {
        DsHintBanner(text = it.message ?: "CLI 仓库读取失败", tone = DsStatusTone.DANGER)
    }

    DsSettingsGroup(SharedTools.cliTools.size, containerColor = cardBg) { index ->
        val tool = SharedTools.cliTools[index]
        val job = cliJobs[tool.id]
        val running = job?.running == true
        val downloaded = job?.downloadedBytes
        val total = job?.totalBytes
        val extracting = job?.extracting == true
        val cliFraction = if (downloaded != null && total != null && total > 0L && !extracting) {
            (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        } else null
        val installed = currentStatuses[tool.id]
        val check = rememberComponentUpdateCheck(runtime.identity to tool.id, installed?.version,
            Triple(job?.inventoryRevision, refreshTick, refreshRevision), running)
        val checkResult = check.result
        val latest = checkResult?.getOrNull()
        val comparison = latest?.let { version ->
            installed?.version?.let { if (version == it) 0 else SharedTools.compareCliVersions(version, it) }
        }
        val hasUpdate = latest != null && (comparison == null || comparison > 0)
        val isChecking = check.checking
        val installedLabel = when {
            installed?.installed == true -> installed.version ?: "版本未知"
            envStatuses == null -> "读取中"
            installed == null -> "环境未就绪"
            else -> "未安装"
        }
        val subtitle = when {
            running && extracting -> "正在校验并解压…"
            running && cliFraction != null && downloaded != null && total != null ->
                "正在下载 · ${(cliFraction * 100).toInt()}%（${Formatter.formatFileSize(context, downloaded)} / ${Formatter.formatFileSize(context, total)}）"
            running && downloaded != null ->
                "正在下载：${Formatter.formatFileSize(context, downloaded)}"
            running -> if (job?.kind == "install") "正在安装…" else "正在更新…"
            installed?.installed == true && !installed.compatible -> "$installedLabel · 不兼容"
            isChecking -> "$installedLabel · 检查中…"
            checkResult?.isFailure == true -> "$installedLabel · 检查失败：${checkResult.exceptionOrNull()?.message.orEmpty()}"
            comparison == null && latest != null -> stringResource(R.string.agclio_component_version_unknown, latest)
            hasUpdate -> "$installedLabel → $latest"
            comparison == 0 -> "$installedLabel · 已是最新版"
            comparison != null && comparison < 0 -> "$installedLabel · 当前版本较新"
            else -> installedLabel
        }
        val actionLabel = when {
            running -> "进行中"
            installed == null -> "读取中"
            !installed.installed -> "安装"
            !installed.compatible -> "重新安装"
            hasUpdate -> "更新"
            else -> "检查更新"
        }
        val mark = ai.antigem.ui.components.BrandMarks.forProvider(tool.id, tool.title)
        Column {
            DsSettingsRow(
                title = tool.title,
                subtitle = subtitle,
                leading = {
                    if (mark != null) ai.antigem.ui.components.BrandLogo(mark, size = 24.dp)
                    else androidx.compose.material3.Icon(DsRoundedIcons.Terminal, contentDescription = null,
                        modifier = Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                },
                trailing = {
                    DsButton(
                        text = actionLabel,
                        kind = if (hasUpdate || installed?.installed == false) DsButtonKind.PRIMARY else DsButtonKind.TEXT,
                        loading = isChecking || running,
                        enabled = installed != null && runtime.isInstalled && LocalCliJobs.available(context) &&
                            !jobBusy && !isChecking,
                        onClick = {
                            if (installed == null || ai.antigem.data.local.RuntimeEnvironments.current(context).identity != runtime.identity)
                                return@DsButton
                            if (!installed.installed || !installed.compatible || hasUpdate) {
                                if (LocalCliJobs.start(context, tool.id, if (installed.installed) "update" else "install", runtime.identity) != null)
                                    check.clear()
                            } else {
                                check.start(scope) { SharedTools.latestCliVersion(context, tool.id, runtime.id) }
                            }
                        }
                    )
                },
            )
            if (running) {
                val barModifier = Modifier.fillMaxWidth()
                    .padding(horizontal = SettingsDesign.PageGutter)
                    .padding(bottom = AntiGemDesign.spacing.sm)
                if (cliFraction != null) {
                    DsProgress(progress = cliFraction, label = subtitle, modifier = barModifier, showPercent = true)
                } else {
                    DsIndeterminateProgress(subtitle, modifier = barModifier)
                }
            }
        }
    }

    if (environments.size > 1) {
        DsSettingsGroup(1, containerColor = cardBg) {
            DsSettingsRow(
                title = "跨环境同步 CLI",
                subtitle = "已检测到 ${environments.size} 个运行环境，可按需导入或采集兼容二进制",
                enabled = !importBusy,
                onClick = {
                    selectedEnvs = environments.map { it.id }.toSet()
                    showImportSheet = true
                },
            )
        }
    }

    if (importBusy) {
        DsLoadingRow("正在离线导入组件到目标环境…")
    }
    if (importFeedback.isNotEmpty()) {
        val failed = importFeedback.filterNot { it.success }
        val text = importFeedback.joinToString("\n") {
            val status = if (it.success) "成功" else "失败"
            "[$status] [${it.environmentTitle}] ${it.toolId}: ${it.message}"
        }
        DsHintBanner(
            text = text,
            tone = if (failed.isEmpty()) DsStatusTone.SUCCESS else DsStatusTone.WARNING,
        )
    }

    if (showImportSheet) {
        DsContentDialog(
            onDismiss = { showImportSheet = false },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()).padding(vertical = 12.dp)
            ) {
                DsSectionHeader("选择要导入的工具", modifier = Modifier.padding(horizontal = SettingsDesign.PageGutter))
                SharedTools.cliTools.forEach { tool ->
                    val checked = tool.id in selectedTools
                    val cached = cliInventories[tool.id]?.releases?.firstOrNull()?.version
                    DsActionItem(
                        text = {
                            Column {
                                Text(tool.title)
                                Text(
                                    cached?.let { "本地仓库版本：$it" } ?: "本地仓库无缓存（需先下载）",
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        selected = checked,
                        onClick = {
                            selectedTools = if (checked) selectedTools - tool.id else selectedTools + tool.id
                        },
                    )
                }
                DsSectionHeader("选择目标运行环境", modifier = Modifier.padding(horizontal = SettingsDesign.PageGutter))
                DsActionItem(
                    text = { Text("全选全部已安装环境 (${environments.size})") },
                    selected = selectedEnvs.size == environments.size && environments.isNotEmpty(),
                    onClick = {
                        selectedEnvs = if (selectedEnvs.size == environments.size) emptySet()
                        else environments.map { it.id }.toSet()
                    },
                )
                environments.forEach { env ->
                    val checked = env.id in selectedEnvs
                    DsActionItem(
                        text = { Text("${env.title} (${env.libc.name.lowercase()})") },
                        selected = checked,
                        onClick = {
                            selectedEnvs = if (checked) selectedEnvs - env.id else selectedEnvs + env.id
                        },
                    )
                }
                DsHairlineDivider(Modifier.padding(vertical = 4.dp))
                DsActionItem(
                    text = { Text("开始离线导入（不复制账户与配置）") },
                    enabled = selectedTools.isNotEmpty() && selectedEnvs.isNotEmpty() && !importBusy,
                    onClick = {
                        showImportSheet = false
                        importBusy = true
                        importFeedback = emptyList()
                        val tools = selectedTools.toList()
                        val envs = selectedEnvs.toList()
                        scope.launch {
                            try {
                                importFeedback = SharedTools.importCliBatch(context, tools, envs)
                                refreshTick++
                            } finally {
                                importBusy = false
                            }
                        }
                    },
                )
                DsActionItem(
                    text = { Text("从已有环境采集到公共仓库…") },
                    enabled = !importBusy,
                    onClick = {
                        showImportSheet = false
                        showCaptureSheet = true
                    },
                )
            }
        }
    }

    if (showCaptureSheet) {
        DsContentDialog(
            onDismiss = { showCaptureSheet = false },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(vertical = 12.dp)
            ) {
                DsSectionHeader("从已有环境采集可复用 CLI 到软件仓库", modifier = Modifier.padding(horizontal = SettingsDesign.PageGutter))
                var anyCandidate = false
                environments.forEach { env ->
                    val installed = envStatuses?.get(env.id).orEmpty().filter { it.installed && it.compatible }
                    installed.forEach { item ->
                        anyCandidate = true
                        DsActionItem(
                            text = {
                                Column {
                                    Text("${env.title} · ${item.toolId}")
                                    Text(item.path.orEmpty(), style = AntiGemDesign.typography.rowSubtitle)
                                }
                            },
                            onClick = {
                                showCaptureSheet = false
                                importBusy = true
                                scope.launch {
                                    try {
                                        importFeedback = listOf(
                                            SharedTools.importCliFromEnvironmentToStore(context, item.toolId, env)
                                        )
                                        refreshTick++
                                    } finally {
                                        importBusy = false
                                    }
                                }
                            },
                        )
                    }
                }
                if (!anyCandidate) {
                    DsEmptyState(icon = DsRoundedIcons.Download, title = "当前各环境中暂无可采集的兼容 CLI")
                }
            }
        }
    }
}
