package ai.antigem.ui.codex

import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSectionFooter
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsConfirmDialog
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.settings.AgentCatalogText
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import java.io.File
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalContext
import ai.antigem.data.local.RuntimeEnvironments
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexRpcException
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.bool
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.str
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.QuotaRed
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.DsSegmentedContent
import androidx.compose.ui.graphics.graphicsLayer

private fun toast(msg: String, ok: Boolean = true) =
    AppToastHelper.showToast(msg, if (ok) ChatToastType.SUCCESS else ChatToastType.ERROR)

/** One plugin of a marketplace, from Codex' `plugin/list`. */
private data class CxPlugin(
    val id: String,
    val name: String,
    val title: String,
    val description: String,
    val category: String?,
    val version: String?,
    val installed: Boolean,
    val enabled: Boolean?,
    val installPolicy: String?,
    val availability: String?,
    val disabledReason: String?,
    val eligiblePlanTypes: List<String>,
    val marketplace: String,
    val marketplacePath: String?,
    val logoUrl: String? = null,
    val logoUrlDark: String? = null,
    val composerIconUrl: String? = null,
    val logoPath: String? = null,
    val logoPathDark: String? = null,
    val brandColor: String? = null,
) {
    val canInstall: Boolean get() = installPolicy != "NOT_AVAILABLE" && availability != "DISABLED_BY_ADMIN"
}

private data class CxMarketplace(val name: String, val title: String, val path: String?, val plugins: List<CxPlugin>)

private data class CxPluginData(val marketplaces: List<CxMarketplace>, val loadErrors: List<String>) {
    val all: List<CxPlugin> = marketplaces.flatMap { it.plugins }
}

private fun parsePluginList(result: JsonElement): CxPluginData {
    val o = result as? JsonObject ?: error("Codex 返回的插件目录格式无效")
    val entries = o.a("marketplaces") ?: error("Codex 返回的插件目录缺少 marketplaces")
    val markets = entries.mapNotNull { m ->
        val mo = m as? JsonObject ?: return@mapNotNull null
        val name = mo.str("name") ?: return@mapNotNull null
        val path = mo.str("path")
        val plugins = mo.a("plugins").orEmpty().mapNotNull { p ->
            val po = p as? JsonObject ?: return@mapNotNull null
            val ui = po.o("interface")
            val pName = po.str("name") ?: return@mapNotNull null
            CxPlugin(
                id = po.str("id") ?: "$pName@$name",
                name = pName,
                title = ui.str("displayName") ?: pName,
                description = ui.str("shortDescription") ?: ui.str("longDescription") ?: "",
                category = ui.str("category"),
                version = po.str("localVersion") ?: po.str("version"),
                installed = po.bool("installed") == true,
                enabled = po.bool("enabled"),
                installPolicy = po.str("installPolicy"),
                availability = po.str("availability"),
                disabledReason = po.str("disabledReason"),
                eligiblePlanTypes = po.a("eligiblePlanTypes").orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content },
                marketplace = name,
                marketplacePath = path,
                logoUrl = ui.str("logoUrl"),
                logoUrlDark = ui.str("logoUrlDark"),
                composerIconUrl = ui.str("composerIconUrl"),
                logoPath = ui.str("logo"),
                logoPathDark = ui.str("logoDark"),
                brandColor = ui.str("brandColor"),
            )
        }
        CxMarketplace(name, mo.o("interface").str("displayName") ?: name, path, plugins)
    }
    val errors = o.a("marketplaceLoadErrors").orEmpty().mapNotNull { (it as? JsonObject)?.str("message") }
    return CxPluginData(markets, errors)
}

/** Fall back only when the CLI explicitly does not implement the requested method. */
private fun missingMethod(e: Throwable): Boolean =
    e is CodexRpcException && (e.code == -32601 ||
        e.message.orEmpty().contains("method not found", ignoreCase = true) ||
        e.message.orEmpty().contains("unknown variant", ignoreCase = true))

private fun friendly(e: Throwable, oldCodexMessage: String): String =
    if (missingMethod(e)) oldCodexMessage else e.message ?: "Codex 没有响应"

private fun localCatalogParams() = buildJsonObject {
    put("marketplaceKinds", JsonArray(listOf(JsonPrimitive("local"))))
}

/**
 * Settings → Codex → Plugins: Codex' own plugin commands over its app-server (`plugin/list`, `plugin/install`,
 * `plugin/uninstall`, `marketplace/add|upgrade|remove`), the same as `codex plugin …`. A marketplace is a git
 * repository with a plugin catalog: Codex reads its own format and Claude Code's.
 */
@Composable
fun CodexPluginsPage(backend: CodexChatBackend) {
    val context = LocalContext.current
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = RuntimeEnvironments.current(context))
    val auth = remember(context) { AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }.collectAsState(initial = AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsState(initial = AuthPreferences.currentBridgeHttpUrl)
    key(backend, runtime.id, remote, endpoint) {
        CodexPluginsContent(backend, runtime.id, remote, endpoint)
    }
}

@Composable
private fun CodexPluginsContent(backend: CodexChatBackend, runtimeId: String, remote: Boolean, endpoint: String) {
    val catalogText = AgentCatalogText.current()
    val context = LocalContext.current
    val oldCodexMessage = stringResource(R.string.upgrade_201_controls_codex_too_old_to_manage_plugins)
    val scope = rememberCoroutineScope()
    val dataByTab = remember { mutableStateMapOf<Int, CxPluginData>() }
    val errorsByTab = remember { mutableStateMapOf<Int, String>() }
    val loadingByTab = remember { mutableStateMapOf<Int, Boolean>() }
    var tab by remember { mutableIntStateOf(0) }
    val data = dataByTab[tab]
    val error = errorsByTab[tab]
    val loading = loadingByTab[tab] == true
    var onlineRequested by remember { mutableStateOf(false) }
    var inventoryRevision by remember { mutableIntStateOf(0) }
    val targetLock = remember { Mutex() }
    var targetReady by remember { mutableStateOf(false) }
    var targetBinding by remember { mutableStateOf<RustCodexRuntime.Binding?>(null) }
    var targetRemoteUrl by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var marketSource by remember { mutableStateOf("") }
    var addingMarket by remember { mutableStateOf(false) }
    val ops = remember { mutableStateMapOf<String, String>() } // plugin id / marketplace name → running action
    // Marketplaces tab: the marketplace whose plugins are shown under it, and the filter of that list
    var expandedMarket by remember { mutableStateOf<String?>(null) }
    var pendingUninstall by remember { mutableStateOf<Pair<String, String>?>(null) }
    var pendingRemoveMarket by remember { mutableStateOf<Pair<String, String>?>(null) }
    var marketQuery by remember { mutableStateOf("") }
    var scrollToMarket by remember { mutableStateOf<String?>(null) }
    // a repository Codex couldn't add as a marketplace: (source, why) for the "Set up with AI" dialog
    var aiSetup by remember { mutableStateOf<Pair<String, String?>?>(null) }
    var lastFailed by remember { mutableStateOf<Pair<String, String?>?>(null) }
    var detail by remember { mutableStateOf<Pair<CxPlugin, String>?>(null) }

    // Keep the inventory and its mutations on the same Codex instance.
    suspend fun pluginRpc(method: String, params: JsonObject, timeoutMs: Long): Result<JsonElement> =
        runCatching {
            val binding = targetLock.withLock {
                check(if (remote) AuthPreferences.isRemoteEndpoint() && AuthPreferences.currentBridgeHttpUrl == endpoint
                    else !AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(context).id == runtimeId) {
                    "Codex 运行环境已切换，请刷新插件页面。"
                }
                if (!targetReady) {
                    targetBinding = backend.client.captureLocalBinding()
                    check(targetBinding?.runtime?.id?.let { it == runtimeId } != false) { "Codex 运行环境已切换。" }
                    targetRemoteUrl = if (targetBinding == null) AuthPreferences.currentBridgeHttpUrl else null
                    targetReady = true
                }
                check(if (targetRemoteUrl != null) {
                    AuthPreferences.isRemoteEndpoint() && AuthPreferences.currentBridgeHttpUrl == targetRemoteUrl
                } else !AuthPreferences.isRemoteEndpoint()) {
                    "Codex 运行环境已切换，请重新打开插件页面。"
                }
                targetBinding
            }
            val scopedParams = if (method == "plugin/installed" || method == "plugin/list") buildJsonObject {
                params.forEach { (key, value) -> put(key, value) }
                backend.nativePluginSettingsCwd(binding)?.let { put("cwds", JsonArray(listOf(JsonPrimitive(it)))) }
            } else params
            backend.client.rpc(method, scopedParams, timeoutMs = timeoutMs, binding = binding).getOrThrow()
        }.onFailure { if (it is CancellationException) throw it }

    suspend fun reload(index: Int = tab, online: Boolean = index == 1 && onlineRequested) {
        if (loadingByTab[index] == true) return
        loadingByTab[index] = true
        errorsByTab.remove(index)
        try {
            do {
                val revision = inventoryRevision
                val response = when (index) {
                    0 -> {
                        val installed = pluginRpc("plugin/installed", buildJsonObject { }, 90_000)
                        if (installed.exceptionOrNull()?.let(::missingMethod) == true)
                            pluginRpc("plugin/list", localCatalogParams(), 90_000)
                        else installed
                    }
                    1 -> pluginRpc("plugin/list", if (online) buildJsonObject { } else localCatalogParams(), 90_000)
                    else -> pluginRpc("plugin/list", localCatalogParams(), 90_000)
                }
                // Do not let a read started before installation overwrite the new inventory.
                if (revision == inventoryRevision) {
                    response.mapCatching(::parsePluginList)
                        .onSuccess { dataByTab[index] = it }
                        .onFailure { errorsByTab[index] = friendly(it, oldCodexMessage) }
                    break
                }
            } while (index == tab)
        } finally {
            loadingByTab.remove(index)
        }
    }
    // 进入标签即加载；在线目录首次进入时直接请求网络，不再让用户先点「加载」。
    LaunchedEffect(tab) {
        if (tab == 1) onlineRequested = true
        if (dataByTab[tab] == null) {
            val index = tab
            scope.launch { reload(index) }
        }
    }

    suspend fun refreshAfterMutation() {
        // Other tabs reload when opened; the current tab retains its last result if refresh fails.
        inventoryRevision++
        val index = tab
        dataByTab.keys.toList().filter { it != index }.forEach { dataByTab.remove(it) }
        reload(index)
    }

    fun run(key: String, action: String, method: String, params: JsonObject, done: (JsonElement) -> String) {
        ops[key] = action
        scope.launch {
            pluginRpc(method, params, 300_000)
                .onSuccess {
                    toast(done(it))
                    refreshAfterMutation()
                    // a plugin brings skills: the "/" menu reads them again
                    backend.refreshSkills()
                }
                .onFailure {
                    toast(friendly(it, oldCodexMessage), ok = false)
                    if (it is CodexRpcException && it.outcomeUnknown) refreshAfterMutation()
                }
            ops.remove(key)
        }
    }

    fun install(p: CxPlugin) = run(p.id, "install", "plugin/install", buildJsonObject {
        put("pluginName", p.name)
        if (p.marketplacePath != null) put("marketplacePath", p.marketplacePath) else put("remoteMarketplaceName", p.marketplace)
    }) { res ->
        val apps = (res as? JsonObject)?.a("appsNeedingAuth").orEmpty().mapNotNull { (it as? JsonObject)?.str("name") }
        "${catalogText.name(p.title)} 已安装。" + if (apps.isNotEmpty()) " Codex 询问时请登录 ${apps.joinToString()}。" else ""
    }

    fun showDetail(p: CxPlugin) {
        ops[p.id] = "read"
        scope.launch {
            pluginRpc("plugin/read", buildJsonObject {
                put("pluginName", p.name)
                if (p.marketplacePath != null) put("marketplacePath", p.marketplacePath)
                else put("remoteMarketplaceName", p.marketplace)
            }, 90_000).onSuccess { result ->
                val plugin = (result as? JsonObject).o("plugin")
                if (plugin == null) {
                    toast("Codex 未返回插件详情", ok = false)
                } else {
                    val sections = buildList {
                        add("ID: ${p.id}")
                        plugin.str("description")?.takeIf { it.isNotBlank() }?.let { add(it) }
                        val skills = plugin.a("skills").orEmpty().mapNotNull { (it as? JsonObject)?.str("name") }
                        if (skills.isNotEmpty()) add("Skills: ${skills.joinToString()}")
                        val mcp = plugin.a("mcpServers").orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
                        if (mcp.isNotEmpty()) add("MCP: ${mcp.joinToString()}")
                        val apps = plugin.a("apps").orEmpty().mapNotNull { (it as? JsonObject)?.str("name") }
                        if (apps.isNotEmpty()) add("Apps: ${apps.joinToString()}")
                        val prompts = plugin.o("summary").o("interface").a("defaultPrompt").orEmpty()
                            .mapNotNull { (it as? JsonPrimitive)?.content }
                        if (prompts.isNotEmpty()) add("原生提示词：\n" + prompts.joinToString("\n"))
                    }
                    detail = p to sections.joinToString("\n\n")
                }
            }.onFailure { toast(friendly(it, oldCodexMessage), ok = false) }
            ops.remove(p.id)
        }
    }

    fun toggle(p: CxPlugin) {
        val enabled = p.enabled ?: return
        run(p.id, "update", "config/batchWrite", buildJsonObject {
            put("edits", JsonArray(listOf(buildJsonObject {
                put("keyPath", "plugins.${JsonPrimitive(p.id)}.enabled")
                put("value", !enabled)
                put("mergeStrategy", "replace")
            })))
            put("reloadUserConfig", true)
        }) { "已提交 Codex 原生插件配置" }
    }

    Column(Modifier.fillMaxSize()) {
        ai.antigem.ui.designsystem.DsSlidingSelector(
            options = remember {
                listOf(
                    ai.antigem.ui.designsystem.DsSegmentOption(0, "已安装"),
                    ai.antigem.ui.designsystem.DsSegmentOption(1, "发现"),
                    ai.antigem.ui.designsystem.DsSegmentOption(2, "市场")
                )
            },
            selected = tab,
            onSelect = { tab = it },
            style = DsSlidingSelectorStyle.HighContrast,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            equalWidth = true,
            contentPadding = PaddingValues(4.dp),
            itemSpacing = 2.dp,
            itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 9.dp),
            minItemHeight = 38.dp,
            textStyle = MaterialTheme.typography.labelMedium.copy(
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
        )
        val d = data
        if (d == null) {
            Column(Modifier.padding(SettingsDesign.PageGutter)) {
                if (error != null) {
                    DsHintBanner(text = error, tone = DsStatusTone.DANGER)
                    Spacer(Modifier.height(8.dp))
                    if (tab == 1) {
                        DsButton(
                            text = "重试",
                            onClick = {
                                onlineRequested = true
                                scope.launch { reload(1, online = true) }
                            },
                            kind = DsButtonKind.SECONDARY,
                            minHeight = 36.dp,
                            enabled = !loading
                        )
                    }
                } else {
                    DsLoadingRow(stringResource(R.string.codex_plugins_page_loading_plugins))
                }
            }
            return@Column
        }
        val installed = d.all.filter { it.installed }
        val available = d.all.filter { !it.installed }
        val q = query.trim().lowercase()
        val results = if (q.isEmpty()) available else available.filter { "${it.title}\n${it.name}\n${it.description}\n${it.category.orEmpty()}\n${catalogText.name(it.title)}\n${catalogText.description(it.description)}\n${catalogText.name(it.category.orEmpty())}\n${it.marketplace}".lowercase().contains(q) }
        val listState = rememberLazyListState()
        LaunchedEffect(scrollToMarket, d) {
            val name = scrollToMarket ?: return@LaunchedEffect
            val i = d.marketplaces.indexOfFirst { it.name == name }
            // before the marketplaces: the error lines and "add"; only the opened one has rows under it
            if (tab == 2 && i >= 0) listState.animateScrollToItem((if (error != null) 1 else 0) + d.loadErrors.size + 1 + i)
            scrollToMarket = null
        }
        DsSegmentedContent(
            selected = tab,
            indexOf = { it },
            modifier = Modifier.fillMaxSize(),
            label = "codex_plugins_tab"
        ) { activeTab ->
        val tabListState = if (activeTab == 2) listState else androidx.compose.foundation.lazy.rememberLazyListState()
        LazyColumn(
            Modifier.fillMaxSize(), state = tabListState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 16.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()), verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (error != null) item(key = "error") {
                DsHintBanner(text = error, tone = DsStatusTone.DANGER)
            }
            d.loadErrors.forEachIndexed { i, e -> item(key = "le$i") { DsHintBanner(text = e, tone = DsStatusTone.DANGER) } }
            when (activeTab) {
                0 -> {
                    if (installed.isEmpty()) item(key = "none") {
                        DsEmptyState(
                            icon = DsRoundedIcons.Extensions,
                            title = stringResource(R.string.codex_plugins_page_no_plugins_installed_find_some_in_discover)
                        )
                    }
                    items(installed.size, key = { "i_${installed[it].id}_$it" }) { i ->
                        val p = installed[i]
                        var pluginMenuOpen by remember(p.id) { mutableStateOf(false) }
                        PluginCard(p, ops[p.id]) {
                            if (p.enabled != null && p.canInstall && p.disabledReason == null) {
                                DsSwitch(
                                    checked = p.enabled,
                                    enabled = ops[p.id] == null,
                                    onCheckedChange = { toggle(p) }
                                )
                            }
                            Box {
                                DsIconButton(
                                    icon = DsRoundedIcons.More,
                                    label = "更多操作",
                                    enabled = ops[p.id] == null,
                                    onClick = { pluginMenuOpen = true }
                                )
                                DsAnchoredPopup(
                                    expanded = pluginMenuOpen,
                                    onDismissRequest = { pluginMenuOpen = false },
                                    fitContent = true
                                ) {
                                    DsActionItem(
                                        text = { Text("查看能力") },
                                        leadingIcon = { Icon(DsRoundedIcons.About, contentDescription = null) },
                                        onClick = {
                                            pluginMenuOpen = false
                                            showDetail(p)
                                        }
                                    )
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.claude_settings_screen_uninstall)) },
                                        leadingIcon = { Icon(DsRoundedIcons.Delete, contentDescription = null) },
                                        destructive = true,
                                        onClick = {
                                            pluginMenuOpen = false
                                            pendingUninstall = p.id to catalogText.name(p.title)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                1 -> {
                    item(key = "search") {
                        DsSearchField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = stringResource(R.string.claude_settings_screen_search_plugins, available.size.toString()),
                            clearDescription = stringResource(R.string.accounts_ui_close),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    item(key = "count") { Hint(stringResource(R.string.claude_settings_screen_plugin_s, results.size.toString())) }
                    items(results.size, key = { "a_" + results[it].id }) { i ->
                        val p = results[i]
                        PluginCard(p, ops[p.id]) {
                            DsButton(
                                text = stringResource(R.string.claude_settings_screen_install),
                                onClick = { install(p) },
                                kind = DsButtonKind.SECONDARY,
                                enabled = ops[p.id] == null && p.canInstall
                            )
                        }
                    }
                }
                else -> {
                    item(key = "add") {
                        SettingsSection(
                            footer = stringResource(R.string.codex_plugins_page_a_marketplace_is_a_git_repository_with)
                        ) {
                        SettingsContentCard {
                            Text(stringResource(R.string.claude_settings_screen_add_a_marketplace), style = AgclioDesign.typography.rowTitle)
                            Hint(stringResource(R.string.codex_plugins_page_github_owner_repo_owner_repo_branch_or))
                            lastFailed?.let { failed ->
                                ai.antigem.ui.settings.SetupWithAiLink(AppColors.primary) { aiSetup = failed }
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                DsTextField(
                                    value = marketSource,
                                    onValueChange = { marketSource = it.trim() },
                                    placeholder = "owner/repo",
                                    enabled = !addingMarket,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(Modifier.width(8.dp))
                                DsButton(
                                    text = stringResource(R.string.browser_screen_add),
                                    kind = DsButtonKind.PRIMARY,
                                    enabled = marketSource.isNotBlank() && !addingMarket,
                                    loading = addingMarket,
                                    onClick = {
                                        addingMarket = true
                                        scope.launch {
                                            pluginRpc("marketplace/add", buildJsonObject { put("source", marketSource) }, 300_000)
                                                .onSuccess { res ->
                                                    val o = res as? JsonObject
                                                    val name = o.str("marketplaceName") ?: marketSource
                                                    toast(if (o.bool("alreadyAdded") == true) "$name 之前就添加过了" else "已添加 $name：在下面挑选它的插件。")
                                                    marketSource = ""
                                                    refreshAfterMutation()
                                                    // open it with its plugins, so they can be installed right here
                                                    expandedMarket = name
                                                    marketQuery = ""
                                                    scrollToMarket = name
                                                    lastFailed = null
                                                }
                                                .onFailure {
                                                    toast(friendly(it, oldCodexMessage), ok = false)
                                                    // A timed-out mutation may already have succeeded. Do not suggest repeating it.
                                                    if (it is CodexRpcException && it.outcomeUnknown) {
                                                        aiSetup = null
                                                        lastFailed = null
                                                        refreshAfterMutation()
                                                    } else if (it is CodexRpcException) {
                                                        aiSetup = marketSource to friendly(it, oldCodexMessage)
                                                        lastFailed = aiSetup
                                                    }
                                                }
                                            addingMarket = false
                                        }
                                    }
                                )
                            }
                        }
                        }
                    }
                    d.marketplaces.forEach { m ->
                        val open = expandedMarket == m.name
                        item(key = "m_" + m.name) {
                            val op = ops["m:" + m.name]
                            // Codex' own catalog (cached under .tmp/plugins) can't be removed
                            val builtIn = m.path?.contains("/.tmp/plugins/") == true
                            SettingsContentCard {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Row(
                                        Modifier.weight(1f).clickable { expandedMarket = if (open) null else m.name; marketQuery = "" },
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(catalogText.name(m.title), style = AgclioDesign.typography.rowTitle)
                                            Hint("${m.plugins.size} 个插件" + (if (builtIn) " · Codex 内置" else "") + (if (m.title != m.name) " · ${m.name}" else ""))
                                        }
                                        val chevronRotation by AppMotion.disclosureRotation(open)
                                        Icon(
                                            DsRoundedIcons.Right,
                                            if (open) stringResource(R.string.claude_settings_screen_hide_plugins) else stringResource(R.string.claude_settings_screen_show_plugins),
                                            modifier = Modifier.graphicsLayer { rotationZ = chevronRotation }
                                        )
                                    }
                                    if (op != null) Progress(op)
                                    else {
                                        var mktMenuOpen by remember(m.name) { mutableStateOf(false) }
                                        Box {
                                            DsIconButton(
                                                icon = DsRoundedIcons.More,
                                                label = "更多操作",
                                                onClick = { mktMenuOpen = true }
                                            )
                                            DsAnchoredPopup(expanded = mktMenuOpen, onDismissRequest = { mktMenuOpen = false }, fitContent = true) {
                                                DsActionItem(
                                                    text = { Text(stringResource(R.string.codex_plugins_page_update_catalog)) },
                                                    leadingIcon = { Icon(DsRoundedIcons.Refresh, contentDescription = null) },
                                                    onClick = {
                                                        mktMenuOpen = false
                                                        run("m:" + m.name, "update", "marketplace/upgrade", buildJsonObject { put("marketplaceName", m.name) }) { res ->
                                                            val errs = (res as? JsonObject)?.a("errors").orEmpty().mapNotNull { (it as? JsonObject)?.str("message") }
                                                            if (errs.isEmpty()) "${m.title} 已是最新" else "${m.title}：${errs.first()}"
                                                        }
                                                    }
                                                )
                                                if (!builtIn) {
                                                    DsHairlineDivider()
                                                    DsActionItem(
                                                        text = { Text(stringResource(R.string.browser_screen_remove)) },
                                                        leadingIcon = { Icon(DsRoundedIcons.Delete, contentDescription = null) },
                                                        destructive = true,
                                                        onClick = {
                                                            mktMenuOpen = false
                                                            pendingRemoveMarket = m.name to m.title
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (open) {
                            // its plugins, to install right here (the same as from Discover)
                            val plugins = m.plugins.sortedBy { it.title.lowercase() }
                            if (plugins.size > 8) item(key = "mq_" + m.name) {
                                DsSearchField(
                                    value = marketQuery,
                                    onValueChange = { marketQuery = it },
                                    placeholder = stringResource(R.string.claude_settings_screen_search_plugins_in, plugins.size.toString(), catalogText.name(m.title)),
                                    clearDescription = stringResource(R.string.accounts_ui_close),
                                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp)
                                )
                            }
                            val mq = marketQuery.trim().lowercase()
                            val shown = if (mq.isEmpty()) plugins else plugins.filter { "${it.title}\n${it.name}\n${it.description}\n${it.category.orEmpty()}\n${catalogText.name(it.title)}\n${catalogText.description(it.description)}\n${catalogText.name(it.category.orEmpty())}".lowercase().contains(mq) }
                            if (plugins.isEmpty()) item(key = "me_" + m.name) {
                                Column(Modifier.padding(start = 12.dp)) { Hint(stringResource(R.string.codex_plugins_page_no_plugins_in_this_marketplace_yet_update)) }
                            }
                            items(shown.size, key = { "mp_" + m.name + "_" + shown[it].id }) { j ->
                                val p = shown[j]
                                Column(Modifier.padding(start = 12.dp)) {
                                    PluginCard(p, ops[p.id]) {
                                        if (!p.installed) DsButton(
                                            text = stringResource(R.string.claude_settings_screen_install),
                                            onClick = { install(p) },
                                            kind = DsButtonKind.SECONDARY,
                                            enabled = ops[p.id] == null && p.canInstall
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            item(key = "foot") { SettingsSectionFooter(stringResource(R.string.codex_plugins_page_plugins_are_loaded_when_a_chat_starts)) }
        }
        }
    }
    detail?.let { (p, body) ->
        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
        ai.antigem.ui.designsystem.DsConfirmDialog(
            title = catalogText.name(p.title), message = body, confirmLabel = "复制 ID", dismissLabel = "关闭",
            onConfirm = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(p.id)); detail = null },
            onDismiss = { detail = null }
        )
    }
    pendingUninstall?.let { (id, title) ->
        DsConfirmDialog(
            title = "卸载插件「$title」？",
            message = "卸载后将停用该插件提供的全部能力。",
            confirmLabel = stringResource(R.string.claude_settings_screen_uninstall),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { pendingUninstall = null },
            onConfirm = {
                pendingUninstall = null
                run(id, "uninstall", "plugin/uninstall", buildJsonObject { put("pluginId", id) }) { "$title 已卸载" }
            }
        )
    }
    pendingRemoveMarket?.let { (name, title) ->
        DsConfirmDialog(
            title = "移除插件市场「$title」？",
            message = "移除后将不再从该市场拉取插件目录。",
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { pendingRemoveMarket = null },
            onConfirm = {
                pendingRemoveMarket = null
                run("m:" + name, "remove", "marketplace/remove", buildJsonObject { put("marketplaceName", name) }) { "$title 已移除" }
            }
        )
    }
    aiSetup?.let { (src, why) ->
        ai.antigem.ui.settings.SetupWithAiDialog(src, ai.antigem.domain.model.AgentKind.CODEX, why) { aiSetup = null }
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Progress(action: String) {
    DsLoadingRow(
        when (action) {
                "install" -> stringResource(R.string.claude_settings_screen_installing)
                "uninstall", "remove" -> stringResource(R.string.claude_settings_screen_removing)
                "update" -> stringResource(R.string.claude_settings_screen_updating)
                else -> stringResource(R.string.claude_settings_screen_working)
            }
    )
}

private fun localizedPluginCategory(raw: String, catalogText: AgentCatalogText.Display): String = when {
    catalogText != AgentCatalogText.Display.CHINESE -> raw
    else -> when (raw.trim().lowercase()) {
        "communication" -> "沟通协作"
        "productivity" -> "效率办公"
        "coding", "developer tools", "development" -> "开发工具"
        "design" -> "设计"
        "data", "analytics", "data & analytics" -> "数据分析"
        "finance" -> "财务"
        "marketing" -> "营销"
        "sales" -> "销售"
        "support", "customer support" -> "客服支持"
        "security" -> "安全"
        "utilities" -> "实用工具"
        "education" -> "教育"
        "media" -> "媒体"
        "other" -> "其他"
        else -> catalogText.name(raw)
    }
}

private fun parseHexColor(hex: String?): Color? {
    val clean = hex?.trim()?.removePrefix("#") ?: return null
    if (clean.length != 6 && clean.length != 8) return null
    val value = clean.toLongOrNull(16) ?: return null
    return Color(if (clean.length == 6) (0xFF000000L or value) else value)
}

@Composable
private fun PluginIcon(p: CxPlugin) {
    val dark = isAppInDarkTheme()
    val model: Any? = remember(p.logoUrl, p.logoUrlDark, p.composerIconUrl, p.logoPath, p.logoPathDark, dark) {
        val url = (if (dark) p.logoUrlDark else p.logoUrl)
            ?: (if (dark) p.logoUrl else p.logoUrlDark)
            ?: p.composerIconUrl
        if (!url.isNullOrBlank()) url
        else {
            val local = (if (dark) p.logoPathDark else p.logoPath)
                ?: (if (dark) p.logoPath else p.logoPathDark)
            local?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
        }
    }
    val tint = remember(p.brandColor) { parseHexColor(p.brandColor) }
    val bg = tint?.copy(alpha = 0.14f) ?: MaterialTheme.colorScheme.surfaceVariant
    val fg = tint ?: MaterialTheme.colorScheme.onSurfaceVariant
    var loadFailed by remember(model) { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg),
        contentAlignment = Alignment.Center
    ) {
        if (model != null && !loadFailed) {
            AsyncImage(
                model = model,
                contentDescription = p.title,
                contentScale = ContentScale.Fit,
                onError = { loadFailed = true },
                modifier = Modifier.size(24.dp).clip(RoundedCornerShape(6.dp))
            )
        } else {
            val initial = p.title.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "P"
            Text(
                text = initial,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = fg
            )
        }
    }
}

@Composable
private fun PluginCard(p: CxPlugin, op: String?, action: @Composable () -> Unit) {
    val catalogText = AgentCatalogText.current()
    SettingsContentCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PluginIcon(p)
            Column(Modifier.weight(1f)) {
                Text(catalogText.name(p.title), style = AgclioDesign.typography.rowTitle)
                Hint(listOfNotNull(
                    p.version?.let { "v$it" },
                    p.category?.let { localizedPluginCategory(it, catalogText) },
                    catalogText.name(p.marketplace),
                    if (p.installed) when (p.enabled) {
                        true -> "已启用"
                        false -> "已停用"
                        null -> null
                    } else null,
                    if (p.installPolicy == "NOT_AVAILABLE") "不可安装" else null,
                    when (p.disabledReason) {
                        "disabled_by_admin" -> "管理员已停用"
                        "plan_not_eligible" -> "当前订阅不支持" + p.eligiblePlanTypes.takeIf { it.isNotEmpty() }
                            ?.joinToString(prefix = "（", postfix = "）").orEmpty()
                        "required_app_unavailable" -> "所需应用不可用"
                        null -> if (p.availability == "DISABLED_BY_ADMIN") "服务已停用" else null
                        else -> p.disabledReason
                    }
                ).joinToString(" · "))
            }
            if (op != null) Progress(op)
            else if (p.installed) DsStatusPill(label = stringResource(R.string.claude_settings_screen_installed), tone = DsStatusTone.SUCCESS)
        }
        if (p.description.isNotBlank()) Text(catalogText.description(p.description), style = AgclioDesign.typography.rowSubtitle, maxLines = 3, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (op == null) Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { action() }
    }
}
