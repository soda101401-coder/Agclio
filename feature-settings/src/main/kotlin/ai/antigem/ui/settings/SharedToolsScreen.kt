package ai.antigem.ui.settings

import androidx.compose.foundation.layout.navigationBarsPadding
import ai.antigem.ui.designsystem.DsEmptyState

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
import ai.antigem.ui.designsystem.DsActionSheet
import ai.antigem.ui.designsystem.DsActionItem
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
    var expanded by remember { mutableStateOf<SharedTool?>(null) }
    var licenseTool by remember { mutableStateOf<SharedTool?>(null) }
    var versionTool by remember { mutableStateOf<SharedTool?>(null) }
    var advancedTool by remember { mutableStateOf<SharedTool?>(null) }
    advancedTool?.let { tool ->
        val info = inventory?.get(tool)
        val envTool = currentEnvDevTools[tool]
        val busy = states[tool]?.running == true
        val canImportPortable = SharedTools.canImportPortableTool(context, tool)
        val alreadyInStore = envTool?.version != null &&
            info?.releases?.any { it.version == envTool.version } == true
        val canExportPortable = envTool?.path?.startsWith("/opt/agclio/kernel-tools/") == true && !alreadyInStore
        val canInstallNative = SharedTools.canInstallNative(context, tool)
        DsActionSheet(onDismiss = { advancedTool = null }) { launch ->
            DsSectionHeader("${tool.title} · 高级操作")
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
                    onClick = launch { SharedTools.importPortableTool(context, tool) },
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
                    onClick = launch { SharedTools.exportPortableTool(context, tool, runtime.id) },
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
                    onClick = launch { SharedTools.installNative(context, tool) },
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
                    onClick = launch { SharedTools.installNative(context, tool, cachedOnly = true) },
                )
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
        DsActionSheet(onDismiss = { versionTool = null }) { launch ->
            DsSectionHeader(stringResource(R.string.shared_tools_online_versions, tool.title))
            Text(stringResource(R.string.shared_tools_online_note), modifier = Modifier.padding(SettingsDesign.PageGutter),
                style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val result = choices
            when {
                result == null -> DsLoadingRow(stringResource(R.string.shared_tools_loading), modifier = Modifier.padding(horizontal = SettingsDesign.PageGutter))
                result.isFailure -> {
                    DsHintBanner(text = result.exceptionOrNull()?.message.orEmpty(), tone = DsStatusTone.DANGER)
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
                        onClick = launch {
                            if (local) SharedTools.select(context, tool, release)
                            else SharedTools.install(context, tool, requestedVersion = release)
                        })
                }
            }
        }
    }
    val uriHandler = LocalUriHandler.current
    licenseTool?.let { tool ->
        DsActionSheet(onDismiss = { licenseTool = null }) { launch ->
            DsSectionHeader(stringResource(R.string.shared_tools_sdk_license))
            Text(stringResource(R.string.shared_tools_sdk_license_note), modifier = Modifier.padding(SettingsDesign.PageGutter),
                style = AntiGemDesign.typography.rowSubtitle)
            DsActionItem(text = { Text(stringResource(R.string.shared_tools_sdk_terms)) },
                onClick = { uriHandler.openUri("https://developer.android.com/studio#terms-and-conditions") })
            DsActionItem(text = { Text(stringResource(R.string.shared_tools_sdk_accept)) },
                onClick = launch { SharedTools.install(context, tool, acceptedSdkLicense = true) })
            DsActionItem(text = { Text(stringResource(R.string.shared_tools_sdk_cancel)) },
                onClick = launch {})
        }
    }
    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).navigationBarsPadding().padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        Text(stringResource(R.string.shared_tools_description), style = AntiGemDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (inventoryResult == null) DsLoadingRow(stringResource(R.string.shared_tools_loading))
        inventoryResult?.exceptionOrNull()?.let { error ->
            DsHintBanner(text = error.message.orEmpty(), tone = DsStatusTone.DANGER)
            DsSettingsGroup(1, containerColor = cardBg) {
                DsSettingsRow(title = stringResource(R.string.shared_tools_retry), onClick = { inventoryRetry++ })
            }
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
                Text(stringResource(R.string.shared_tools_android_note), style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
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
            DsSettingsGroup(tools.size, containerColor = cardBg) { index ->
                val tool = tools[index]
                val state = states[tool]
                val info = inventory?.get(tool)
                val version = info?.active
                val busy = state?.running == true
                val downloadedBytes = state?.downloadedBytes
                val totalBytes = state?.totalBytes
                val extracting = state?.extracting == true
                val downloadFraction = if (downloadedBytes != null && totalBytes != null && totalBytes > 0L && !extracting) {
                    (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                } else null
                val opened = expanded == tool
                val envTool = currentEnvDevTools[tool]
                val status = when {
                    busy && extracting -> "解压中"
                    busy && downloadFraction != null -> "${(downloadFraction * 100).toInt()}%"
                    busy && downloadedBytes != null -> stringResource(R.string.shared_tools_downloaded,
                        Formatter.formatFileSize(context, downloadedBytes))
                    busy -> stringResource(R.string.shared_tools_working)
                    envTool?.installed == true && envTool.compatible ->
                        envTool.version ?: "已就绪"
                    inventoryResult?.isFailure == true -> "—"
                    inventory == null -> stringResource(R.string.shared_tools_loading)
                    version != null -> version
                    info?.releases?.isNotEmpty() == true -> stringResource(R.string.shared_tools_disabled)
                    else -> stringResource(R.string.shared_tools_not_installed)
                }
                val sizeLabel = info?.takeIf { it.bytes > 0L }?.let { Formatter.formatFileSize(context, it.bytes) }
                val rowSubtitle = buildList {
                    add(tool.source)
                    if (envTool?.installed == true && envTool.compatible) add("当前环境已就绪")
                    if (sizeLabel != null) add(sizeLabel)
                }.joinToString(" · ")
                val alreadyInStore = envTool?.version != null &&
                    info?.releases?.any { it.version == envTool.version } == true
                val hasAdvancedActions = SharedTools.canImportPortableTool(context, tool) ||
                    (envTool?.path?.startsWith("/opt/agclio/kernel-tools/") == true && !alreadyInStore) ||
                    SharedTools.canInstallNative(context, tool)
                Column {
                    DsSettingsRow(title = tool.title, subtitle = rowSubtitle,
                        trailingText = status, expanded = opened,
                        onClick = { expanded = if (opened) null else tool })
                    if (busy) {
                        val barModifier = Modifier.fillMaxWidth()
                            .padding(horizontal = SettingsDesign.PageGutter)
                            .padding(bottom = AntiGemDesign.spacing.sm)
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
                    DsExpandableContent(expanded = opened) {
                        if (info != null && info.releases.size > 1) {
                            DsSectionHeader(stringResource(R.string.shared_tools_versions,
                                Formatter.formatFileSize(context, info.bytes)))
                            info.releases.forEach { release ->
                                DsSettingsRow(title = release.version,
                                    subtitle = Formatter.formatFileSize(context, release.bytes),
                                    trailingText = stringResource(if (version == release.version)
                                        R.string.shared_tools_active else R.string.shared_tools_activate),
                                    enabled = !busy && version != release.version,
                                    onClick = { SharedTools.select(context, tool, release.version) })
                            }
                        }
                        val retry = state?.retryInstall == true
                        if (!busy && !retry && version != null) {
                            ComponentUpdateActions(tool, version, SharedTools.supported(context), busy,
                                state?.inventoryRevision, queryLatest = { SharedTools.latestComponentVersion(context, tool) }) {
                                if (tool.sdkData) licenseTool = tool
                                else SharedTools.install(context, tool)
                            }
                        } else {
                            DsSettingsRow(title = stringResource(if (busy) R.string.shared_tools_cancel
                                else if (retry) R.string.shared_tools_retry else R.string.shared_tools_install),
                                icon = if (busy) DsRoundedIcons.Stop else DsRoundedIcons.Download,
                                enabled = busy || SharedTools.supported(context),
                                onClick = {
                                    if (busy) SharedTools.cancel(tool)
                                    else if (tool.sdkData) licenseTool = tool
                                    else SharedTools.install(context, tool, requestedVersion = state?.requestedVersion)
                                })
                        }
                        if (tool.onlineVersions) {
                            DsSettingsRow(title = stringResource(R.string.shared_tools_choose_version),
                                enabled = !busy && SharedTools.supported(context),
                                onClick = { versionTool = tool })
                        }
                        val cacheBytes = info?.cacheBytes ?: 0L
                        if (cacheBytes > 0L) {
                            DsSettingsRow(title = stringResource(R.string.shared_tools_clear_cache),
                                subtitle = Formatter.formatFileSize(context, cacheBytes),
                                enabled = !busy && SharedTools.supported(context),
                                onClick = { SharedTools.clearDownloadCache(context, tool) })
                        }
                        if (version != null) {
                            DsSettingsRow(title = stringResource(R.string.shared_tools_disable),
                                subtitle = stringResource(R.string.shared_tools_disable_note),
                                enabled = !busy, onClick = { SharedTools.select(context, tool, null) })
                        }
                        if (hasAdvancedActions) {
                            DsSettingsRow(title = "高级操作",
                                subtitle = "离线复制、原生包管理器安装等",
                                enabled = !busy,
                                onClick = { advancedTool = tool })
                        }
                        if (!state?.message.isNullOrBlank()) {
                            if (state?.failed == true) DsHintBanner(text = state?.message.orEmpty(), tone = DsStatusTone.DANGER,
                                modifier = Modifier.padding(AntiGemDesign.spacing.sm))
                            else Text(state?.message.orEmpty(), modifier = Modifier.padding(AntiGemDesign.spacing.md),
                                color = MaterialTheme.colorScheme.onSurfaceVariant, style = AntiGemDesign.typography.rowSubtitle)
                        }
                    }
                }
            }
        }
        Text(stringResource(R.string.shared_tools_scope), style = AntiGemDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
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
        DsSettingsRow(title = "重新读取版本", onClick = { refreshTick++ })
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
        DsActionSheet(onDismiss = { showImportSheet = false }) { launch ->
            DsSectionHeader("选择要导入的工具")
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
            DsSectionHeader("选择目标运行环境")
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
            DsActionItem(
                text = { Text("开始离线导入（不复制账户与配置）") },
                enabled = selectedTools.isNotEmpty() && selectedEnvs.isNotEmpty() && !importBusy,
                onClick = launch {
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

    if (showCaptureSheet) {
        DsActionSheet(onDismiss = { showCaptureSheet = false }) { launch ->
            DsSectionHeader("从已有环境采集可复用 CLI 到软件仓库")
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
                        onClick = launch {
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
