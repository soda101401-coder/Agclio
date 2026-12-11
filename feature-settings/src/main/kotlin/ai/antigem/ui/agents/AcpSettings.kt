package ai.antigem.ui.agents

import android.app.Application
import android.text.format.Formatter
import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpAgentInstaller
import ai.antigem.data.agent.acp.AcpCatalogEntry
import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.acp.AcpProvider
import ai.antigem.data.local.LinuxBrowserBridge
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.LocalPtySession
import ai.antigem.data.local.LocalTerminalManager
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.RuntimeLibc
import ai.antigem.data.local.SharedTool
import ai.antigem.data.local.SharedTools
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.cloud.OnAppResume
import ai.antigem.ui.components.AcpAgentIcon
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.LocalTerminalContent
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsContentDialog
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIndeterminateProgress
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPrimaryPillButton
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsTextFieldColors
import ai.antigem.ui.settings.AutoOpenAgentSignIn
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.settings.SettingsSwitch
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

private data class BuiltInAcpDownloadInfo(
    val binary: String,
    val url: String,
    val label: String,
)

private fun builtInAcpDownloadInfo(agent: AgentKind): BuiltInAcpDownloadInfo? = when (agent) {
    AgentKind.CODEX -> BuiltInAcpDownloadInfo(
        binary = "codex-acp",
        url = "https://github.com/agentclientprotocol/codex-acp",
        label = "下载 codex-acp",
    )
    AgentKind.OPENCODE -> BuiltInAcpDownloadInfo(
        binary = "opencode",
        url = "https://opencode.ai/docs/cli/",
        label = "安装 OpenCode CLI",
    )
    AgentKind.AGY -> BuiltInAcpDownloadInfo(
        binary = "agy",
        url = "https://antigravity.google",
        label = "获取 Antigravity CLI",
    )
    AgentKind.CLAUDE -> BuiltInAcpDownloadInfo(
        binary = "claude-agent-acp",
        url = "https://github.com/zed-industries/claude-code-acp",
        label = "安装 Claude Code ACP",
    )
    AgentKind.DSH -> BuiltInAcpDownloadInfo(
        binary = "dsh",
        url = "https://github.com/deepseek-ai",
        label = "安装 DeepSeek Harness",
    )
}

/** Per-agent transport mode row (Native / ACP) embedded inside each Agent's own settings hub. */
@Composable
internal fun AgentTransportModeSection(agent: AgentKind) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val preferences = remember(context) { AcpPreferences.get(context) }
    val backend = remember(context) { AcpChatBackend.get(context.applicationContext as Application) }
    val builtIn = AcpPreferences.builtIn(agent)
    val options = buildList {
        add("" to "原生")
        if (builtIn != null) add("acp" to "ACP")
    }
    if (options.size <= 1) return

    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    val cliJobs by remember(context) { LocalCliJobs.observe(context) }.collectAsState(initial = emptyMap())
    val managedAgy = LocalCliJobs.available(context) &&
        RuntimeEnvironments.independentDistro(runtime)?.libc == RuntimeLibc.GLIBC
    var selected by remember(preferences, agent) { mutableStateOf(preferences.selection(agent)) }
    val agyCompletion = cliJobs["agy"]?.takeUnless { it.running }.takeIf { agent == AgentKind.AGY }
    val builtInInstalled by produceState<Boolean?>(null, builtIn, runtime, selected, agyCompletion) {
        value = null
        val bin = builtIn?.command?.firstOrNull()
        if (selected == "acp" && bin != null) {
            value = withContext(Dispatchers.IO) {
                val executor = runtime
                executor.isInstalled && executor.supportsStdio && try {
                    executor.resolveExecutable(bin, executor.homePath)
                    true
                } catch (_: java.io.IOException) {
                    false
                }
            }
        }
    }

    DsHairlineDivider(Modifier.padding(horizontal = 16.dp))
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "传输模式",
                style = AntiGemDesign.typography.rowTitle,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            DsSlidingSelector(
                options = options.map { (id, label) -> DsSegmentOption(id, label) },
                selected = selected.takeIf { value -> options.any { it.first == value } } ?: "",
                onSelect = { id ->
                    preferences.select(agent, id)
                    selected = id
                    if (agent == AgentKind.AGY && id == "acp") backend.prepareAgyConnection()
                },
                style = DsSlidingSelectorStyle.HighContrast,
                equalWidth = false,
            )
        }
        if (selected == "acp" && builtInInstalled == false &&
            !(agent == AgentKind.AGY && managedAgy)) {
            val guide = builtInAcpDownloadInfo(agent)
            if (guide != null) {
                Spacer(Modifier.height(8.dp))
                ai.antigem.ui.designsystem.DsConnectionNotice(
                    title = stringResource(R.string.agclio_connection_disconnected),
                    detail = stringResource(R.string.agclio_connection_missing_service, guide.binary),
                    actionLabel = stringResource(R.string.agclio_connection_install_guide),
                    onAction = { runCatching { uriHandler.openUri(guide.url) } }
                )
            }
        }
    }
}

private enum class AcpCatalogFilter(val label: String) {
    ALL("全部"),
    INSTALLED("已安装"),
    BINARY("二进制"),
    PACKAGE("npx / uvx"),
}

@Composable
internal fun AcpSettings(enabled: Set<AgentKind>, showBuiltInModes: Boolean = true) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val preferences = remember(context) { AcpPreferences.get(context) }
    val backend = remember(context) { AcpChatBackend.get(context.applicationContext as Application) }
    val providers by preferences.providers.collectAsState()
    val sessions by backend.sessions.collectAsState()
    val installStates by AcpAgentInstaller.states.collectAsState()
    val sharedToolStates by SharedTools.states.collectAsState()
    val currentRuntime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    val providerProbes by backend.providerProbes.collectAsState()
    val nodeToolState = sharedToolStates[SharedTool.NODE]
    val uvToolState = sharedToolStates[SharedTool.UV]
    val envCheckRevision = (nodeToolState?.inventoryRevision ?: 0) + (uvToolState?.inventoryRevision ?: 0)
    val envInfo by produceState(
        initialValue = Triple(false, false, false),
        currentRuntime.id,
        envCheckRevision,
    ) {
        value = withContext(Dispatchers.IO) {
            val ready = currentRuntime.isInstalled && currentRuntime.supportsStdio
            if (!ready) return@withContext Triple(false, false, false)
            val resolved = runCatching {
                currentRuntime.resolveExecutables(
                    listOf("npm", "npx", "uv", "uvx"),
                    currentRuntime.homePath,
                )
            }.getOrDefault(emptyMap())
            val hasNpm = "npm" in resolved && "npx" in resolved
            val hasUv = "uv" in resolved || "uvx" in resolved
            Triple(true, hasNpm, hasUv)
        }
    }
    val runtimeReady = envInfo.first
    val hasNode = envInfo.second
    val hasUv = envInfo.third
    val isMusl = currentRuntime.capabilities.libc == RuntimeLibc.MUSL
    val runtimeLabel = RuntimeEnvironments.independentDistro(currentRuntime)?.title
        ?: currentRuntime.id.substringAfterLast(':')
    val scope = rememberCoroutineScope()

    var editing by remember { mutableStateOf<AcpProvider?>(null) }
    var editingExpandAdvanced by remember { mutableStateOf(false) }
    var accountTarget by remember { mutableStateOf<AcpProvider?>(null) }
    var deleting by remember { mutableStateOf<AcpProvider?>(null) }
    val initialCatalog = remember { backend.cachedCatalog().orEmpty() }
    var discovered by remember(currentRuntime.id) {
        mutableStateOf(backend.cachedDiscovered(currentRuntime.id).orEmpty())
    }
    var catalog by remember { mutableStateOf(initialCatalog) }
    var registryLoaded by remember { mutableStateOf(initialCatalog.isNotEmpty()) }
    var registryAvailable by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(AcpCatalogFilter.ALL) }

    fun runAction(action: suspend () -> String) {
        checking = true
        status = null
        scope.launch {
            try {
                status = action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                status = failure.message ?: "ACP 检测失败"
            } finally {
                checking = false
            }
        }
    }

    suspend fun syncCatalogAndLocal(forceRefresh: Boolean): String = coroutineScope {
        val initialKnownCatalog = catalog
        val catalogDeferred = async {
            val result = backend.fetchCatalog(forceRefresh = forceRefresh)
            catalog = result.catalog
            registryAvailable = result.registryAvailable
            registryLoaded = true
            result
        }
        suspend fun runLocalScan(entries: List<AcpCatalogEntry>): Result<List<AcpProvider>> = try {
            val found = backend.scanLocalProviders(entries)
            discovered = found
            Result.success(found)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
        val localDeferred = async { runLocalScan(initialKnownCatalog) }
        val catalogResult = catalogDeferred.await()
        val initialLocalResult = localDeferred.await()
        val newLocalCommands = catalogResult.catalog.flatMap { it.localCommands }.toSet() -
            initialKnownCatalog.flatMap { it.localCommands }.toSet()
        val finalLocalResult = if (newLocalCommands.isNotEmpty() && initialLocalResult.isSuccess) {
            runLocalScan(catalogResult.catalog)
        } else {
            initialLocalResult
        }
        val source = if (catalogResult.registryAvailable) "官方目录 ${catalogResult.catalog.size} 个" else "离线预设"
        val localSummary = finalLocalResult.fold(
            onSuccess = { "本机 ${it.size} 个" },
            onFailure = { "本机未就绪" },
        )
        "已刷新：$localSummary · $source"
    }

    LaunchedEffect(currentRuntime.id) {
        checking = true
        try {
            syncCatalogAndLocal(forceRefresh = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (catalog.isEmpty()) registryAvailable = false
            status = failure.message
        } finally {
            registryLoaded = true
            checking = false
        }
    }

    val enabledList = if (showBuiltInModes) AgentKind.entries.filter { it in enabled } else emptyList()
    if (showBuiltInModes && enabledList.isEmpty() && providers.isEmpty()) return

    val catalogById = remember(catalog) { catalog.associateBy { it.id } }
    val providersByRegistryId = remember(providers) {
        providers.mapNotNull { p -> p.registryId?.let { it to p } }.toMap()
    }

    if (showBuiltInModes) Spacer(Modifier.height(16.dp))

    // Built-in per-agent protocol switches (only when showBuiltInModes = true)
    if (enabledList.isNotEmpty()) {
        DsGroupedCard {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "传输模式（ACP）",
                    style = AntiGemDesign.typography.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(12.dp))
                DsHairlineDivider()

                val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
                    .collectAsState(initial = RuntimeEnvironments.current(context))
                val cliJobs by remember(context) { LocalCliJobs.observe(context) }.collectAsState(initial = emptyMap())
                val managedAgy = LocalCliJobs.available(context) &&
                    RuntimeEnvironments.independentDistro(runtime)?.libc == RuntimeLibc.GLIBC
                enabledList.forEachIndexed { index, agent ->
                    val builtIn = AcpPreferences.builtIn(agent)
                    var selected by remember(preferences, agent) { mutableStateOf(preferences.selection(agent)) }
                    val agyCompletion = cliJobs["agy"]?.takeUnless { it.running }.takeIf { agent == AgentKind.AGY }
                    val builtInInstalled by produceState<Boolean?>(null, builtIn, runtime, selected, agyCompletion) {
                        value = null
                        val bin = builtIn?.command?.firstOrNull()
                        if (selected == "acp" && bin != null) {
                            value = withContext(Dispatchers.IO) {
                                val executor = runtime
                                executor.isInstalled && executor.supportsStdio && try {
                                    executor.resolveExecutable(bin, executor.homePath)
                                    true
                                } catch (_: java.io.IOException) {
                                    false
                                }
                            }
                        }
                    }
                    val options = buildList {
                        add("" to "原生")
                        if (builtIn != null) add("acp" to "ACP")
                    }

                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AgentBrandLogo(
                                agent = agent,
                                size = ai.antigem.ui.components.BrandLogoSizes.Menu,
                                tone = BrandLogoTone.BrandColor,
                            )
                            val detectedBuiltIn = builtIn?.let { spec ->
                                discovered.firstOrNull { found ->
                                    found.id == spec.id ||
                                        (spec.registryId != null && found.registryId == spec.registryId) ||
                                        found.command.firstOrNull()?.substringAfterLast('/') == spec.command.firstOrNull()
                                }
                            }
                            val builtInCmdLabel = builtIn?.command?.joinToString(" ").orEmpty()
                            val nativeSubtitle = when {
                                detectedBuiltIn != null -> "$builtInCmdLabel · 本机已检测到"
                                !registryLoaded || checking -> "$builtInCmdLabel · 检测中…"
                                else -> "$builtInCmdLabel · 未检测到"
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = agent.label(),
                                    style = AntiGemDesign.typography.rowTitle,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (builtInCmdLabel.isNotEmpty()) {
                                    Text(
                                        text = nativeSubtitle,
                                        style = AntiGemDesign.typography.rowSubtitle,
                                        color = if (detectedBuiltIn != null) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            DsSlidingSelector(
                                options = options.map { (id, label) -> DsSegmentOption(id, label) },
                                selected = selected.takeIf { value -> options.any { it.first == value } } ?: "",
                                onSelect = { id ->
                                    preferences.select(agent, id)
                                    selected = id
                                    if (agent == AgentKind.AGY && id == "acp") backend.prepareAgyConnection()
                                },
                                style = DsSlidingSelectorStyle.HighContrast,
                                equalWidth = false,
                            )
                        }

                        if (selected == "acp" && builtInInstalled == false &&
                            !(agent == AgentKind.AGY && managedAgy)) {
                            val guide = builtInAcpDownloadInfo(agent)
                            if (guide != null) {
                                Spacer(Modifier.height(8.dp))
                                ai.antigem.ui.designsystem.DsConnectionNotice(
                                    title = stringResource(R.string.agclio_connection_disconnected),
                                    detail = stringResource(R.string.agclio_connection_missing_service, guide.binary),
                                    actionLabel = stringResource(R.string.agclio_connection_install_guide),
                                    onAction = { runCatching { uriHandler.openUri(guide.url) } }
                                )
                            }
                        }
                    }

                    if (index < enabledList.lastIndex) {
                        DsHairlineDivider()
                    }
                }
            }
        }
    }

    // Top overview & quick actions (aligned with SharedToolsScreen style)
    SettingsContentCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "ACP 智能体扩展",
                        style = AntiGemDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "已安装 ${providers.size} 个 · 官方目录 ${catalog.size} 个",
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DsPrimaryPillButton(
                    text = "自定义",
                    onClick = { editing = AcpProvider(AcpPreferences.newId(), "", emptyList()) },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DsButton(
                    text = if (checking) "同步中…" else "刷新目录与本机",
                    kind = DsButtonKind.SECONDARY,
                    minHeight = 36.dp,
                    modifier = Modifier.weight(1f),
                    enabled = !checking,
                    loading = checking,
                    onClick = {
                        if (!checking) {
                            runAction {
                                syncCatalogAndLocal(forceRefresh = true)
                            }
                        }
                    }
                )
            }
            DsHairlineDivider()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val libcLabel = if (isMusl) "musl" else "glibc"
                val envSummary = if (!runtimeReady) {
                    "本地 Linux 环境未就绪，请先在「系统与环境」中安装"
                } else {
                    buildList {
                        add("$runtimeLabel · $libcLabel")
                        add(if (hasNode) "Node.js 已就绪" else "缺 Node.js")
                        add(if (hasUv) "uv 已就绪" else "缺 uv")
                    }.joinToString(" · ")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (runtimeReady && hasNode) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(QuotaGreen)
                        )
                    }
                    Text(
                        text = envSummary,
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (runtimeReady && (!hasNode || !hasUv) && SharedTools.supported(context)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!hasNode) {
                            val nodeBusy = nodeToolState?.running == true
                            DsButton(
                                text = if (nodeBusy) "取消 Node.js" else "一键安装 Node.js",
                                kind = if (nodeBusy) DsButtonKind.SECONDARY else DsButtonKind.PRIMARY,
                                minHeight = 34.dp,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    if (nodeBusy) SharedTools.cancel(SharedTool.NODE)
                                    else SharedTools.install(context, SharedTool.NODE)
                                }
                            )
                        }
                        if (!hasUv) {
                            val uvBusy = uvToolState?.running == true
                            DsButton(
                                text = if (uvBusy) "取消 uv" else "一键安装 uv",
                                kind = DsButtonKind.SECONDARY,
                                minHeight = 34.dp,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    if (uvBusy) SharedTools.cancel(SharedTool.UV)
                                    else SharedTools.install(context, SharedTool.UV)
                                }
                            )
                        }
                    }
                }
                if (nodeToolState?.running == true) {
                    val frac = if (nodeToolState.downloadedBytes != null && nodeToolState.totalBytes != null && nodeToolState.totalBytes!! > 0L && !nodeToolState.extracting) {
                        (nodeToolState.downloadedBytes!!.toFloat() / nodeToolState.totalBytes!!.toFloat()).coerceIn(0f, 1f)
                    } else null
                    if (frac != null) DsProgress(progress = frac, label = "正在安装 Node.js (${(frac * 100).toInt()}%)", modifier = Modifier.fillMaxWidth())
                    else DsIndeterminateProgress(label = if (nodeToolState.extracting) "正在解压 Node.js…" else "正在安装 Node.js…", modifier = Modifier.fillMaxWidth())
                }
                if (uvToolState?.running == true) {
                    val frac = if (uvToolState.downloadedBytes != null && uvToolState.totalBytes != null && uvToolState.totalBytes!! > 0L && !uvToolState.extracting) {
                        (uvToolState.downloadedBytes!!.toFloat() / uvToolState.totalBytes!!.toFloat()).coerceIn(0f, 1f)
                    } else null
                    if (frac != null) DsProgress(progress = frac, label = "正在安装 uv (${(frac * 100).toInt()}%)", modifier = Modifier.fillMaxWidth())
                    else DsIndeterminateProgress(label = if (uvToolState.extracting) "正在解压 uv…" else "正在安装 uv…", modifier = Modifier.fillMaxWidth())
                }
                if (runtimeReady && isMusl) {
                    Text(
                        text = "当前为 Alpine (musl) 环境，仅支持 glibc 的二进制智能体将自动标灰；切换到 Ubuntu / Debian 可解锁全部 45 个 ARM64 智能体。",
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            status?.let { msg ->
                DsHintBanner(text = msg, tone = DsStatusTone.NEUTRAL)
            }
        }
    }

    // Section 1: Installed / Registered ACP Providers
    if (providers.isNotEmpty()) {
        DsSectionHeader("已安装与已添加 (${providers.size})")
        Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
            providers.forEach { provider ->
                val catalogEntry = provider.registryId?.let { catalogById[it] }
                val running = sessions.values.count {
                    it.transcript.provider.id == provider.id && (it.busy || it.connected)
                }
                val hasUpdate = catalogEntry != null &&
                    catalogEntry.version.isNotBlank() &&
                    !provider.version.isNullOrBlank() &&
                    catalogEntry.version != provider.version
                val installKey = provider.registryId ?: provider.id
                val installState = installStates[installKey]
                val busy = installState?.running == true
                var providerMenuOpen by remember(provider.id) { mutableStateOf(false) }

                SettingsContentCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            AcpAgentIcon(
                                registryId = provider.registryId,
                                name = provider.name,
                                iconUrl = provider.iconUrl ?: catalogEntry?.iconUrl,
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (provider.enabled) {
                                        Box(
                                            Modifier
                                                .size(7.dp)
                                                .clip(CircleShape)
                                                .background(QuotaGreen)
                                        )
                                    }
                                    Text(
                                        text = provider.name,
                                        style = AntiGemDesign.typography.rowTitle,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                val cachedProbe = providerProbes["${currentRuntime.id}:${provider.id}"]
                                val authTag = when {
                                    cachedProbe?.authState.equals("authenticated", ignoreCase = true) ->
                                        cachedProbe?.accountLabel?.let { "已登录 ($it)" } ?: "已登录"
                                    cachedProbe?.authState.equals("unauthenticated", ignoreCase = true) -> "未登录"
                                    else -> null
                                }
                                val subtitle = buildList {
                                    if (busy) {
                                        add(installState?.phase?.ifBlank { "处理中…" } ?: "处理中…")
                                    } else {
                                        if (authTag != null) add(authTag)
                                        when {
                                            hasUpdate && catalogEntry != null -> add("v${provider.version} → v${catalogEntry.version}")
                                            !provider.version.isNullOrBlank() -> add("v${provider.version}")
                                        }
                                        if (running > 0) add("$running 个运行会话")
                                        else if (provider.managedInstallDir != null) add("一键托管")
                                        else add(provider.command.firstOrNull()?.substringAfterLast('/').orEmpty())
                                    }
                                }.filter { it.isNotBlank() }.joinToString(" · ")
                                Text(
                                    text = subtitle,
                                    style = AntiGemDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (hasUpdate && catalogEntry != null && !busy) {
                                DsButton(
                                    text = "更新",
                                    kind = DsButtonKind.PRIMARY,
                                    minHeight = 32.dp,
                                    onClick = { AcpAgentInstaller.install(context, catalogEntry) },
                                )
                            } else {
                                DsSwitch(
                                    checked = provider.enabled,
                                    onCheckedChange = { preferences.save(provider.copy(enabled = it)) }
                                )
                            }
                            Box {
                                DsIconButton(
                                    icon = DsRoundedIcons.More,
                                    label = "${provider.name} 更多操作",
                                    onClick = { providerMenuOpen = true },
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                DsAnchoredPopup(
                                    expanded = providerMenuOpen,
                                    onDismissRequest = { providerMenuOpen = false },
                                    fitContent = true
                                ) {
                                    DsActionItem(
                                        text = { Text("账号与登录") },
                                        leadingIcon = { Icon(DsRoundedIcons.External, null) },
                                        enabled = !busy,
                                        onClick = {
                                            providerMenuOpen = false
                                            accountTarget = provider
                                        }
                                    )
                                    DsActionItem(
                                        text = { Text("验证连接") },
                                        leadingIcon = { Icon(DsRoundedIcons.Refresh, null) },
                                        enabled = !checking && !busy,
                                        onClick = {
                                            providerMenuOpen = false
                                            runAction {
                                                val result = backend.probe(provider)
                                                val auth = result.authState ?: if (result.offersLogin) "提供登录方式，当前账号未知" else "未报告登录状态"
                                                listOfNotNull(provider.name, result.version, "ACP v${result.protocol}", auth).joinToString(" · ")
                                            }
                                        }
                                    )
                                    if (catalogEntry != null && catalogEntry.supportedOnArm64) {
                                        DsActionItem(
                                            text = { Text(if (hasUpdate) "更新至 v${catalogEntry.version}" else "重新下载安装") },
                                            leadingIcon = { Icon(DsRoundedIcons.Download, null) },
                                            enabled = !busy,
                                            onClick = {
                                                providerMenuOpen = false
                                                AcpAgentInstaller.install(context, catalogEntry)
                                            }
                                        )
                                    }
                                    DsActionItem(
                                        text = { Text("编辑配置") },
                                        leadingIcon = { Icon(DsRoundedIcons.Edit, null) },
                                        onClick = { providerMenuOpen = false; editing = provider }
                                    )
                                    catalogEntry?.website?.let { url ->
                                        DsActionItem(
                                            text = { Text("打开主页") },
                                            leadingIcon = { Icon(DsRoundedIcons.External, null) },
                                            onClick = {
                                                providerMenuOpen = false
                                                runCatching { uriHandler.openUri(url) }
                                            }
                                        )
                                    }
                                    if (running > 0) {
                                        DsActionItem(
                                            text = { Text("断开会话") },
                                            leadingIcon = { Icon(DsRoundedIcons.Stop, null) },
                                            onClick = { providerMenuOpen = false; backend.disconnectProvider(provider.id) }
                                        )
                                    }
                                    DsHairlineDivider()
                                    DsActionItem(
                                        text = { Text(if (provider.managedInstallDir != null) "卸载并移除" else "移除", color = AppColors.danger) },
                                        leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = AppColors.danger) },
                                        onClick = { providerMenuOpen = false; deleting = provider }
                                    )
                                }
                            }
                        }
                        if (busy) {
                            AcpInstallProgressBar(installState)
                        }
                        installState?.error?.let { err ->
                            DsHintBanner(text = err, tone = DsStatusTone.DANGER)
                        }
                    }
                }
            }
        }
    }

    // Section 2: Locally detected CLIs on PATH (excluding native agents' built-in ACPs when shown above)
    val enabledBuiltIns = enabledList.mapNotNull { AcpPreferences.builtIn(it) }
    val newCandidates = discovered.filterNot { found ->
        found.id == "agy" || found.usesAgyAccount ||
            enabledBuiltIns.any { spec ->
                found.id == spec.id ||
                    (spec.registryId != null && found.registryId == spec.registryId) ||
                    found.command.firstOrNull()?.substringAfterLast('/') == spec.command.firstOrNull()
            } ||
            providers.any {
                it.command == found.command || (found.registryId != null && it.registryId == found.registryId)
            }
    }
    if (newCandidates.isNotEmpty()) {
        DsSectionHeader("本机已检测到 (${newCandidates.size})")
        Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
            newCandidates.forEach { candidate ->
                val catalogEntry = candidate.registryId?.let { catalogById[it] }
                SettingsContentCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        AcpAgentIcon(
                            registryId = candidate.registryId,
                            name = candidate.name,
                            iconUrl = candidate.iconUrl ?: catalogEntry?.iconUrl,
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = candidate.name,
                                style = AntiGemDesign.typography.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = candidate.command.joinToString(" "),
                                style = AntiGemDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        DsButton(
                            text = "一键添加",
                            kind = DsButtonKind.PRIMARY,
                            minHeight = 34.dp,
                            onClick = {
                                val saved = candidate.copy(
                                    id = AcpPreferences.newId(),
                                    enabled = true,
                                    iconUrl = candidate.iconUrl ?: catalogEntry?.iconUrl,
                                )
                                preferences.save(saved)
                                runAction {
                                    val result = backend.probe(saved)
                                    val auth = result.authState ?: if (result.offersLogin) "需登录" else "已就绪"
                                    listOfNotNull("已添加 ${saved.name}", result.version, "ACP v${result.protocol}", auth).joinToString(" · ")
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    // Section 3: Full Official ACP Registry (all supported agents, one-click download/install)
    DsSectionHeader("ACP 官方目录 (${catalog.size})")
    if (!registryLoaded && checking) {
        DsLoadingRow("正在加载官方 ACP 目录…")
    } else if (!registryAvailable && catalog.isEmpty()) {
        DsHintBanner(
            text = "无法连接到 ACP 官方目录，请检查网络后点击上方「刷新目录与本机」。",
            tone = DsStatusTone.WARNING,
        )
    } else if (catalog.isNotEmpty()) {
        val visibleCatalog = remember(catalog, providersByRegistryId, searchQuery, filter) {
            val q = searchQuery.trim().lowercase()
            catalog
                .filter { entry ->
                    if (entry.id == "agy" || entry.id == "antigravity-acp") return@filter false
                    val matchesFilter = when (filter) {
                        AcpCatalogFilter.ALL -> true
                        AcpCatalogFilter.INSTALLED -> entry.id in providersByRegistryId
                        AcpCatalogFilter.BINARY -> entry.hasDownloadableBinary
                        AcpCatalogFilter.PACKAGE -> entry.npx != null || entry.uvx != null
                    }
                    if (!matchesFilter) return@filter false
                    if (q.isEmpty()) true
                    else entry.name.lowercase().contains(q) ||
                        entry.id.lowercase().contains(q) ||
                        entry.description.lowercase().contains(q)
                }
                .sortedWith(
                    compareByDescending<AcpCatalogEntry> { it.id in providersByRegistryId }
                        .thenByDescending { it.supportedOnArm64 }
                        .thenBy { it.name.lowercase() }
                )
        }

        Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
            DsTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = "搜索 ${catalog.size} 个 ACP 智能体（如 Cursor、Cline、Gemini…）",
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                colors = dsTextFieldColors(dsGroupedCardColor()),
            )
            DsSlidingSelector(
                options = AcpCatalogFilter.entries.map { DsSegmentOption(it.name, it.label) },
                selected = filter.name,
                onSelect = { name ->
                    AcpCatalogFilter.entries.firstOrNull { it.name == name }?.let { filter = it }
                },
                style = DsSlidingSelectorStyle.HighContrast,
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
            )

            if (visibleCatalog.isEmpty()) {
                SettingsContentCard {
                    Text(
                        text = "未找到匹配的 ACP 智能体",
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                DsSettingsGroup(visibleCatalog.size) { index ->
                    val entry = visibleCatalog[index]
                    val installedProvider = providersByRegistryId[entry.id]
                    val installState = installStates[entry.id]
                    val busy = installState?.running == true
                    val retry = installState?.retryInstall == true
                    val hasUpdate = installedProvider != null &&
                        entry.version.isNotBlank() &&
                        !installedProvider.version.isNullOrBlank() &&
                        installedProvider.version != entry.version
                    var menuOpen by remember(entry.id) { mutableStateOf(false) }

                    val downloadedBytes = installState?.downloadedBytes
                    val totalBytes = installState?.totalBytes
                    val extracting = installState?.extracting == true
                    val downloadFraction = if (downloadedBytes != null && totalBytes != null && totalBytes > 0L && !extracting) {
                        (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                    } else null

                    val needsGlibcOnly = isMusl &&
                        entry.hasDownloadableBinary &&
                        entry.binaries.none { it.platform == "linux-aarch64-musl" && !it.archiveUrl.isNullOrBlank() } &&
                        entry.npx == null &&
                        entry.uvx == null

                    val metaLine = when {
                        busy && extracting -> "解压中…"
                        busy && downloadFraction != null -> "下载中 ${(downloadFraction * 100).toInt()}%"
                        busy && downloadedBytes != null -> "已下载 ${Formatter.formatFileSize(context, downloadedBytes)}"
                        busy -> installState?.phase?.ifBlank { "安装中…" } ?: "安装中…"
                        installedProvider != null && hasUpdate -> "v${installedProvider.version} → v${entry.version} · ${entry.primaryDistributionLabel}"
                        installedProvider != null -> buildList {
                            if (entry.version.isNotBlank()) add("v${entry.version}")
                            add(entry.primaryDistributionLabel)
                        }.joinToString(" · ")
                        !entry.supportedOnArm64 -> buildList {
                            if (entry.version.isNotBlank()) add("v${entry.version}")
                            add("暂仅支持 x86_64")
                        }.joinToString(" · ")
                        needsGlibcOnly -> buildList {
                            if (entry.version.isNotBlank()) add("v${entry.version}")
                            add("需 glibc（如 Ubuntu / Debian）")
                        }.joinToString(" · ")
                        else -> buildList {
                            if (entry.version.isNotBlank()) add("v${entry.version}")
                            add(entry.primaryDistributionLabel)
                            if (!entry.hasDownloadableBinary && entry.npx != null && !hasNode) add("需 Node.js")
                            else if (!entry.hasDownloadableBinary && entry.uvx != null && !hasUv) add("需 uv")
                        }.joinToString(" · ")
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = SettingsDesign.PageGutter, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                AcpAgentIcon(
                                    registryId = entry.id,
                                    name = entry.name,
                                    iconUrl = entry.iconUrl,
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = entry.name,
                                        style = AntiGemDesign.typography.rowTitle,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        if (installedProvider != null) {
                                            Box(
                                                Modifier
                                                    .size(6.dp)
                                                    .clip(CircleShape)
                                                    .background(QuotaGreen)
                                            )
                                        }
                                        Text(
                                            text = metaLine,
                                            style = AntiGemDesign.typography.rowSubtitle,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (entry.description.isNotBlank()) {
                                        Text(
                                            text = entry.description,
                                            style = AntiGemDesign.typography.rowSubtitle,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                when {
                                    busy -> DsButton(
                                        text = stringResource(R.string.shared_tools_cancel),
                                        kind = DsButtonKind.SECONDARY,
                                        size = DsButtonSize.COMPACT,
                                        minHeight = 34.dp,
                                        onClick = { AcpAgentInstaller.cancel(entry.id) }
                                    )
                                    !entry.supportedOnArm64 || needsGlibcOnly -> DsButton(
                                        text = if (needsGlibcOnly) "需 glibc" else "暂不支持",
                                        kind = DsButtonKind.TEXT,
                                        size = DsButtonSize.COMPACT,
                                        minHeight = 34.dp,
                                        enabled = false,
                                        onClick = {}
                                    )
                                    retry -> DsButton(
                                        text = stringResource(R.string.shared_tools_retry),
                                        kind = DsButtonKind.PRIMARY,
                                        size = DsButtonSize.COMPACT,
                                        minHeight = 34.dp,
                                        onClick = { AcpAgentInstaller.install(context, entry) }
                                    )
                                    installedProvider == null -> DsButton(
                                        text = stringResource(R.string.shared_tools_install),
                                        kind = DsButtonKind.PRIMARY,
                                        size = DsButtonSize.COMPACT,
                                        minHeight = 34.dp,
                                        onClick = { AcpAgentInstaller.install(context, entry) }
                                    )
                                    hasUpdate -> DsButton(
                                        text = "更新",
                                        kind = DsButtonKind.PRIMARY,
                                        size = DsButtonSize.COMPACT,
                                        minHeight = 34.dp,
                                        onClick = { AcpAgentInstaller.install(context, entry) }
                                    )
                                    else -> DsButton(
                                        text = "账号",
                                        kind = DsButtonKind.TEXT,
                                        size = DsButtonSize.COMPACT,
                                        minHeight = 34.dp,
                                        onClick = { accountTarget = installedProvider }
                                    )
                                }

                                if (!busy && (installedProvider != null || entry.website != null)) {
                                    Box {
                                        DsIconButton(
                                            icon = DsRoundedIcons.More,
                                            label = "${entry.name} 更多操作",
                                            onClick = { menuOpen = true },
                                            modifier = Modifier.width(32.dp).height(40.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        DsAnchoredPopup(
                                            expanded = menuOpen,
                                            onDismissRequest = { menuOpen = false },
                                            fitContent = true,
                                        ) {
                                            entry.website?.let { url ->
                                                DsActionItem(
                                                    text = { Text("打开项目主页") },
                                                    leadingIcon = { Icon(DsRoundedIcons.External, null) },
                                                    onClick = {
                                                        menuOpen = false
                                                        runCatching { uriHandler.openUri(url) }
                                                    }
                                                )
                                            }
                                            if (installedProvider != null && entry.supportedOnArm64) {
                                                DsActionItem(
                                                    text = { Text("重新安装") },
                                                    leadingIcon = { Icon(DsRoundedIcons.Download, null) },
                                                    onClick = {
                                                        menuOpen = false
                                                        AcpAgentInstaller.install(context, entry)
                                                    }
                                                )
                                                DsHairlineDivider()
                                                DsActionItem(
                                                    text = { Text("卸载并移除", color = AppColors.danger) },
                                                    leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = AppColors.danger) },
                                                    onClick = {
                                                        menuOpen = false
                                                        deleting = installedProvider
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                                }
                            }

                            if (busy) {
                                AcpInstallProgressBar(installState)
                            }
                            installState?.error?.let { err ->
                                DsHintBanner(text = err, tone = DsStatusTone.DANGER)
                            }
                    }
                }
            }
        }
    }

    accountTarget?.let { target ->
        AcpAccountDialog(
            provider = target,
            backend = backend,
            onDismiss = { accountTarget = null },
            onConfigureEnv = {
                accountTarget = null
                editingExpandAdvanced = true
                editing = target
            },
        )
    }

    deleting?.let { provider ->
        val isManaged = !provider.managedInstallDir.isNullOrBlank()
        DsConfirmDialog(
            title = if (isManaged) "卸载并移除 ${provider.name}？" else "移除 ${provider.name}？",
            message = if (isManaged) "将删除该 ACP 智能体的本地安装文件并移除配置，之后可随时重新一键安装。"
            else "历史会话保留注册时的 Provider 配置。",
            confirmLabel = if (isManaged) "卸载并移除" else "移除",
            dismissLabel = "取消",
            destructive = true,
            onConfirm = {
                AcpAgentInstaller.uninstall(context, provider)
                deleting = null
            },
            onDismiss = { deleting = null }
        )
    }

    editing?.let { custom ->
        var name by remember(custom.id) { mutableStateOf(custom.name) }
        var commandLine by remember(custom.id) { mutableStateOf(formatAcpCommandLine(custom.command)) }
        var directory by remember(custom.id) { mutableStateOf(custom.directory) }
        var environment by remember(custom.id) { mutableStateOf(custom.environment.entries.joinToString("\n") { "${it.key}=${it.value}" }) }
        var mcp by remember(custom.id) { mutableStateOf(custom.mcpServers.takeIf { it.isNotEmpty() }?.toString().orEmpty()) }
        var showAdvanced by remember(custom.id, editingExpandAdvanced) {
            mutableStateOf(editingExpandAdvanced || custom.directory.isNotBlank() || custom.environment.isNotEmpty() || custom.mcpServers.isNotEmpty())
        }
        val parsedCommand = remember(commandLine) { parseAcpCommandLine(commandLine) }
        val servers = if (mcp.isBlank()) JsonArray(emptyList()) else runCatching { Json.parseToJsonElement(mcp) as? JsonArray }.getOrNull()
        val lines = environment.lineSequence().filter(String::isNotBlank).toList()
        val valid = servers != null && servers.all { it is JsonObject } && name.isNotBlank() && !parsedCommand.isNullOrEmpty() && parsedCommand.first().isNotBlank() &&
            (directory.isBlank() || directory.startsWith("/")) &&
            lines.all { it.substringBefore('=').matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && '=' in it }
        DsConfirmDialog(
            title = "自定义 ACP Provider",
            confirmLabel = "保存",
            dismissLabel = "取消",
            confirmEnabled = valid,
            onDismiss = { editing = null; editingExpandAdvanced = false },
            onConfirm = {
                val command = parsedCommand ?: return@DsConfirmDialog
                val overrides = lines.associate { it.substringBefore('=') to it.substringAfter('=') }
                preferences.save(
                    custom.copy(
                        name = name.trim(),
                        command = command,
                        directory = directory.trim(),
                        environment = overrides,
                        usesAgyAccount = custom.usesAgyAccount && command == custom.command && overrides == custom.environment,
                        mcpServers = servers ?: JsonArray(emptyList()),
                    )
                )
                editing = null
                editingExpandAdvanced = false
            }
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DsTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = "名称",
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = "例如 Gemini CLI",
                    colors = dsTextFieldColors(dsGroupedCardColor())
                )
                DsTextField(
                    value = commandLine,
                    onValueChange = { commandLine = it },
                    label = "启动命令（自动拆参数）",
                    isError = parsedCommand == null,
                    supportingText = if (parsedCommand == null) stringResource(R.string.acp_invalid_command_format) else null,
                    singleLine = false,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = "例如 gemini --acp 或 npx -y @kilocode/cli acp",
                    colors = dsTextFieldColors(dsGroupedCardColor())
                )
                DsButton(
                    text = if (showAdvanced) "收起高级选项" else "高级选项（工作目录 / 环境变量 / MCP）",
                    kind = DsButtonKind.TEXT,
                    onClick = { showAdvanced = !showAdvanced }
                )
                if (showAdvanced) {
                    DsTextField(value = directory, onValueChange = { directory = it }, label = "工作目录（可选）", modifier = Modifier.fillMaxWidth(), placeholder = "例如 /sdcard/Projects", colors = dsTextFieldColors(dsGroupedCardColor()))
                    DsTextField(value = environment, onValueChange = { environment = it }, label = "环境变量，每行 NAME=value", singleLine = false, modifier = Modifier.fillMaxWidth(), placeholder = "NAME=value", colors = dsTextFieldColors(dsGroupedCardColor()))
                    DsTextField(value = mcp, onValueChange = { mcp = it }, label = "MCP servers（ACP JSON 数组，可选）", singleLine = false, modifier = Modifier.fillMaxWidth(), placeholder = "例如 [{\"name\":\"fs\",\"command\":\"...\"}]", colors = dsTextFieldColors(dsGroupedCardColor()))
                }
            }
        }
    }
}

@Composable
private fun AcpInstallProgressBar(state: ai.antigem.data.agent.acp.AcpInstallState?) {
    val downloaded = state?.downloadedBytes
    val total = state?.totalBytes
    val extracting = state?.extracting == true
    val fraction = if (downloaded != null && total != null && total > 0L && !extracting) {
        (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    } else null
    if (fraction != null) {
        DsProgress(progress = fraction, modifier = Modifier.fillMaxWidth())
    } else {
        DsIndeterminateProgress(label = state?.phase?.ifBlank { "正在安装…" } ?: "正在安装…", modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun AcpAccountDialog(
    provider: AcpProvider,
    backend: AcpChatBackend,
    onDismiss: () -> Unit,
    onConfigureEnv: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    var probe by remember(provider.id, runtime.id) { mutableStateOf(backend.cachedProbe(runtime.id, provider.id)) }
    var operation by remember(provider.id) { mutableStateOf<Job?>(null) }
    var busy by remember(provider.id) { mutableStateOf(probe == null) }
    var signingIn by remember(provider.id) { mutableStateOf(false) }
    var loginAttempt by remember(provider.id) { mutableStateOf<String?>(null) }
    var busyLabel by remember(provider.id) { mutableStateOf("正在检测 ACP 握手与登录状态…") }
    var error by remember(provider.id) { mutableStateOf<String?>(null) }
    var loginUrl by remember(provider.id) { mutableStateOf<String?>(null) }
    var bridgeOpenedUrl by remember(provider.id) { mutableStateOf<String?>(null) }
    var terminal by remember(provider.id) { mutableStateOf<LocalPtySession?>(null) }

    val canTerminal = runtime.isInstalled && runtime.capabilities.supportsPty && runtime.supportsStdio &&
        !AuthPreferences.currentRemoteMode &&
        runtime.identity.type in setOf(RuntimeEnvironmentType.TERMUX, RuntimeEnvironmentType.INDEPENDENT_LINUX)

    LaunchedEffect(provider.id, signingIn) {
        if (!signingIn) return@LaunchedEffect
        LinuxBrowserBridge.openEvents.collect { event ->
            loginUrl = event.url
            if (event.openedByBridge) {
                bridgeOpenedUrl = event.url
            }
        }
    }

    AutoOpenAgentSignIn(
        attempt = loginAttempt,
        url = loginUrl,
        enabled = signingIn && (bridgeOpenedUrl == null || bridgeOpenedUrl != loginUrl),
    )

    fun launchAction(
        label: String,
        isSignIn: Boolean = false,
        block: suspend () -> Unit,
    ) {
        operation?.cancel()
        busy = true
        signingIn = isSignIn
        loginAttempt = if (isSignIn) UUID.randomUUID().toString() else null
        busyLabel = label
        error = null
        if (isSignIn) {
            loginUrl = null
            bridgeOpenedUrl = null
        }
        operation = scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "无法连接到 ${provider.name}"
            } finally {
                busy = false
                signingIn = false
                loginAttempt = null
            }
        }
    }

    fun refreshProbe(forceHandshake: Boolean = true, fallbackHandshakeIfUnauthed: Boolean = false) {
        if (!forceHandshake && probe != null && probe?.supportsProtocolAuthStatus == false) {
            operation?.cancel()
            operation = scope.launch {
                val fast = runCatching { backend.refreshCachedProbeAuth(provider) }.getOrNull()
                if (fast != null) probe = fast
                if (fallbackHandshakeIfUnauthed && !fast?.authState.equals("authenticated", ignoreCase = true)) {
                    launchAction("正在验证登录状态…") {
                        probe = backend.probe(provider)
                    }
                }
            }
            return
        }
        launchAction("正在检测 ACP 握手与登录状态…") {
            probe = backend.probe(provider)
        }
    }

    fun openTerminalLogin(method: AcpChatBackend.AuthMethod?) = launchAction("正在启动登录终端…") {
        val selected = RuntimeEnvironments.current(context)
        val cmd = backend.buildTerminalLoginCommand(selected, provider, method)
        val sessionId = "acp-login-${provider.id}-${UUID.randomUUID()}"
        val workdir = provider.directory.takeIf { it.startsWith("/") }
            ?: selected.projectsPath.takeIf { it.startsWith("/") }
            ?: selected.homePath
        terminal = LocalTerminalManager.openDedicatedSession(
            context = context.applicationContext,
            id = sessionId,
            title = "${provider.name} 登录",
            tmuxSessionName = sessionId,
            workingDirectory = workdir,
            command = cmd,
            localRuntime = selected,
        )
    }

    LaunchedEffect(provider.id, runtime.id) {
        refreshProbe(forceHandshake = probe == null)
    }
    OnAppResume {
        if (!busy && terminal == null) refreshProbe(forceHandshake = false)
    }
    DisposableEffect(Unit) {
        onDispose {
            operation?.cancel()
            terminal?.close()
        }
    }

    DsContentDialog(
        onDismiss = {
            operation?.cancel()
            terminal?.close()
            onDismiss()
        },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AcpAgentIcon(
                    registryId = provider.registryId,
                    name = provider.name,
                    iconUrl = provider.iconUrl,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "${provider.name} · 账号与登录",
                        style = AntiGemDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val verLine = probe?.let { p ->
                        listOfNotNull(p.version?.let { "v$it" }, "ACP v${p.protocol}").joinToString(" · ")
                    } ?: "ACP 认证管理"
                    Text(
                        text = verLine,
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (busy) {
                DsLoadingRow(busyLabel)
                if (signingIn && loginUrl != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        DsButton(
                            text = "打开浏览器授权页面",
                            kind = DsButtonKind.SECONDARY,
                            minHeight = 34.dp,
                            modifier = Modifier.weight(1f),
                            onClick = { loginUrl?.let { openAgentSignInBrowser(context, it) } }
                        )
                        DsButton(
                            text = "复制链接",
                            kind = DsButtonKind.TEXT,
                            minHeight = 34.dp,
                            onClick = {
                                loginUrl?.let { url ->
                                    context.getSystemService(android.content.ClipboardManager::class.java)
                                        ?.setPrimaryClip(android.content.ClipData.newPlainText("ACP login URL", url))
                                }
                            }
                        )
                    }
                }
                DsButton(
                    text = "取消",
                    kind = DsButtonKind.TEXT,
                    minHeight = 34.dp,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { operation?.cancel() }
                )
            }
            if (!signingIn && (!busy || probe != null)) {
                probe?.let { info ->
                    val isAuthed = info.authState.equals("authenticated", ignoreCase = true)
                    val isUnauthed = info.authState.equals("unauthenticated", ignoreCase = true)
                    val stateText = when {
                        isAuthed -> listOfNotNull("已登录", info.accountLabel).joinToString(" · ")
                        isUnauthed -> "未登录"
                        info.offersLogin -> "支持账号登录（状态待确认）"
                        else -> "已就绪（或通过 API Key 环境变量认证）"
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        if (isAuthed || isUnauthed) {
                            Box(
                                Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (isAuthed) QuotaGreen else MaterialTheme.colorScheme.error)
                            )
                        }
                        Text(
                            text = stateText,
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = when {
                                isAuthed -> QuotaGreen
                                isUnauthed -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }

                    val browserMethods = info.authMethods.filter { it.type == "agent" }
                    val terminalMethods = if (canTerminal) info.authMethods.filter { it.type == "terminal" } else emptyList()
                    if (browserMethods.isNotEmpty() || terminalMethods.isNotEmpty()) {
                        DsHairlineDivider()
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            browserMethods.forEach { method ->
                                DsButton(
                                    text = "浏览器登录：${method.name}",
                                    kind = DsButtonKind.PRIMARY,
                                    minHeight = 36.dp,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        launchAction(
                                            label = "正在启动 ${method.name}，请在浏览器中完成登录…",
                                            isSignIn = true,
                                        ) {
                                            probe = backend.signInProvider(provider, method.id) { url ->
                                                scope.launch {
                                                    loginUrl = url
                                                }
                                            }
                                        }
                                    }
                                )
                                if (method.description.isNotBlank()) {
                                    Text(
                                        text = method.description,
                                        style = AntiGemDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            terminalMethods.forEach { method ->
                                DsButton(
                                    text = "终端登录：${method.name}",
                                    kind = if (browserMethods.isEmpty()) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                                    minHeight = 36.dp,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = { openTerminalLogin(method) }
                                )
                                if (method.description.isNotBlank()) {
                                    Text(
                                        text = method.description,
                                        style = AntiGemDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }

                    if (info.canLogout && isAuthed) {
                        DsButton(
                            text = "退出当前账号",
                            kind = DsButtonKind.SECONDARY,
                            minHeight = 36.dp,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                launchAction("正在退出登录…") {
                                    probe = backend.signOutProvider(provider)
                                }
                            }
                        )
                    }
                }
            }

            if (!busy && loginUrl != null) {
                DsButton(
                    text = "重新在浏览器打开登录链接",
                    kind = DsButtonKind.SECONDARY,
                    minHeight = 34.dp,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { loginUrl?.let { openAgentSignInBrowser(context, it) } }
                )
            }

            if (!busy && canTerminal) {
                DsButton(
                    text = "在终端中手动登录",
                    kind = DsButtonKind.SECONDARY,
                    minHeight = 34.dp,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { openTerminalLogin(null) }
                )
            }

            error?.let { err ->
                DsHintBanner(text = err, tone = DsStatusTone.DANGER)
            }

            DsHairlineDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DsButton(
                    text = "API Key / 环境变量",
                    kind = DsButtonKind.SECONDARY,
                    minHeight = 34.dp,
                    modifier = Modifier.weight(1f),
                    onClick = onConfigureEnv,
                )
                DsButton(
                    text = "刷新状态",
                    kind = DsButtonKind.TEXT,
                    minHeight = 34.dp,
                    enabled = !busy && terminal == null,
                    onClick = { refreshProbe() },
                )
                DsButton(
                    text = "关闭",
                    kind = DsButtonKind.TEXT,
                    minHeight = 34.dp,
                    onClick = {
                        operation?.cancel()
                        terminal?.close()
                        onDismiss()
                    },
                )
            }
        }
    }

    terminal?.let { session ->
        fun closeTerminal() {
            session.close()
            terminal = null
            refreshProbe(forceHandshake = false, fallbackHandshakeIfUnauthed = true)
        }
        DsContentDialog(
            onDismiss = ::closeTerminal,
            modifier = Modifier.fillMaxSize(),
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    LocalTerminalContent(
                        onClose = ::closeTerminal,
                        customSession = session,
                        showFloatingPill = false,
                        focusScreenMode = null,
                    )
                }
                DsButton(
                    text = "返回并验证登录",
                    onClick = ::closeTerminal,
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    kind = DsButtonKind.PRIMARY,
                )
            }
        }
    }
}

// Advanced AGY ACP startup permission setting.
@Composable
fun AgyAcpPermissionControl() {
    if (ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) return
    val context = LocalContext.current
    val preferences = remember(context) { AcpPreferences.get(context) }
    val backend = remember(context) { AcpChatBackend.get(context.applicationContext as Application) }
    val fullAccess by preferences.agyFullAccessState.collectAsState()
    val sessions by backend.sessions.collectAsState()
    val canChange = sessions.let { backend.canReloadAgyPermissions() }
    var confirmEnable by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun apply(value: Boolean) {
        error = if (backend.reloadAgyPermissions(value)) null
            else "AGY 尚有运行任务或权限请求，请先完成或停止任务，再修改启动权限。"
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("ACP 跳过工具审批", style = AntiGemDesign.typography.rowTitle)
                Text("关闭时遵循 CLI 原生权限策略 · 影响所有本地 AGY ACP 会话", style = AntiGemDesign.typography.rowSubtitle)
            }
            SettingsSwitch(fullAccess, onCheckedChange = {
                if (!canChange) error = "请先完成或停止 AGY 任务。"
                else if (it) confirmEnable = true else apply(false)
            })
        }
        if (!canChange) Text("任务运行中：权限模式暂不可切换。", style = AntiGemDesign.typography.rowSubtitle)
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
    }
    if (confirmEnable) DsConfirmDialog(
        title = "启用 AGY 跳过工具审批？",
        message = "官方 --dangerously-skip-permissions 会自动批准工具权限请求。所有本地 AGY ACP 会话将以此参数重新连接；这不是沙箱隔离。仅在信任代码与工具时启用。",
        confirmLabel = "启用", dismissLabel = "取消", confirmEnabled = canChange,
        onDismiss = { confirmEnable = false },
        onConfirm = { confirmEnable = false; apply(true) }
    )
}


internal fun formatAcpCommandLine(command: List<String>): String =
    command.joinToString(" ") { arg ->
        val slash = '\\'
        val doubleQuote = '"'
        val singleQuote = '\''
        if (arg.isEmpty() || arg.any { it.isWhitespace() || it == doubleQuote || it == singleQuote || it == slash }) {
            buildString {
                append(doubleQuote)
                arg.forEach { ch ->
                    if (ch == slash || ch == doubleQuote) append(slash)
                    append(ch)
                }
                append(doubleQuote)
            }
        } else arg
    }

internal fun parseAcpCommandLine(input: String): List<String>? {
    val result = mutableListOf<String>()
    val current = StringBuilder()
    val slash = '\\'
    val doubleQuote = '"'
    val singleQuote = '\''
    var quote: Char? = null
    var escape = false
    var tokenStarted = false
    fun finishToken() {
        if (tokenStarted) {
            result += current.toString()
            current.setLength(0)
            tokenStarted = false
        }
    }
    for (ch in input) {
        when {
            escape -> {
                current.append(ch)
                escape = false
            }
            ch == slash && quote != singleQuote -> {
                escape = true
                tokenStarted = true
            }
            quote != null -> {
                if (ch == quote) quote = null else current.append(ch)
            }
            ch == doubleQuote || ch == singleQuote -> {
                quote = ch
                tokenStarted = true
            }
            ch.isWhitespace() -> finishToken()
            else -> {
                current.append(ch)
                tokenStarted = true
            }
        }
    }
    if (quote != null || escape) return null
    finishToken()
    return result
}
