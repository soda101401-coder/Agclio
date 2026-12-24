package ai.antigem.ui.codex

import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSectionFooter
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsReadableForeground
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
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
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalContext
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.ComponentTasks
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
import ai.antigem.data.agent.codex.CodexSessionFacade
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

/** Fall back only when the CLI explicitly does not implement the requested method. */
private fun missingMethod(e: Throwable): Boolean =
    e is CodexRpcException && (e.code == -32601 ||
        e.message.orEmpty().contains("method not found", ignoreCase = true) ||
        e.message.orEmpty().contains("unknown variant", ignoreCase = true))

private fun friendly(e: Throwable, oldCodexMessage: String, noResponse: String): String =
    if (missingMethod(e)) oldCodexMessage else e.message ?: noResponse

/**
 * Settings → Codex → Plugins: Codex' own plugin commands over its app-server (`plugin/list`, `plugin/install`,
 * `plugin/uninstall`, `marketplace/add|upgrade|remove`), the same as `codex plugin …`. A marketplace is a git
 * repository with a plugin catalog: Codex reads its own format and Claude Code's.
 */
@Composable
fun CodexPluginsPage(backend: CodexSessionFacade, entry: CodexPluginEntry? = null) {
    val context = LocalContext.current
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    val auth = remember(context) { AuthPreferences.getInstance(context) }
    val remoteMode by remember(auth) { auth.observeRemoteMode() }.collectAsStateWithLifecycle(initialValue = AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsStateWithLifecycle(initialValue = AuthPreferences.currentBridgeHttpUrl)
    val hubUrl by auth.agyHubUrl.collectAsStateWithLifecycle(initialValue = AuthPreferences.currentHubUrl)
    val remote = AuthPreferences.isRemoteEndpoint(remoteMode, endpoint, hubUrl)
    val validEntry = when (entry) {
        is CodexPluginEntry.Source -> entry.takeIf { it.matches(runtime.id, remote, endpoint) }
        else -> entry
    }
    key(backend, runtime.id, remote, endpoint, validEntry) {
        CodexPluginsContent(backend, runtime.id, remote, endpoint, validEntry)
    }
}

@Composable
private fun CodexPluginsContent(
    backend: CodexSessionFacade, runtimeId: String, remote: Boolean, endpoint: String, entry: CodexPluginEntry?,
) {
    val catalogText = AgentCatalogText.current()
    val context = LocalContext.current
    val oldCodexMessage = stringResource(R.string.upgrade_201_controls_codex_too_old_to_manage_plugins)
    val noResponse = stringResource(R.string.agclio_codex_plugins_no_response)
    val scope = rememberCoroutineScope()
    val dataByTab = remember { mutableStateMapOf<Int, CxPluginData>() }
    val errorsByTab = remember { mutableStateMapOf<Int, String>() }
    val loadingByTab = remember { mutableStateMapOf<Int, Boolean>() }
    var tab by remember { mutableIntStateOf(when (entry) {
        is CodexPluginEntry.Source -> 2
        else -> 1
    }) }
    val data = dataByTab[tab]
    val error = errorsByTab[tab]
    val loading = loadingByTab[tab] == true
    var inventoryRevision by remember { mutableIntStateOf(0) }
    val targetLock = remember { Mutex() }
    var targetReady by remember { mutableStateOf(false) }
    var targetBinding by remember { mutableStateOf<RustCodexRuntime.Binding?>(null) }
    var targetRemoteUrl by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var marketSource by remember { mutableStateOf((entry as? CodexPluginEntry.Source)?.repo.orEmpty()) }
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
                    context.getString(R.string.agclio_codex_plugins_runtime_refresh)
                }
                if (!targetReady) {
                    targetBinding = backend.client.captureLocalBinding()
                    check(targetBinding?.runtime?.id?.let { it == runtimeId } != false) { context.getString(R.string.agclio_codex_plugins_runtime_changed) }
                    targetRemoteUrl = if (targetBinding == null) AuthPreferences.currentBridgeHttpUrl else null
                    targetReady = true
                }
                check(if (targetRemoteUrl != null) {
                    AuthPreferences.isRemoteEndpoint() && AuthPreferences.currentBridgeHttpUrl == targetRemoteUrl
                } else !AuthPreferences.isRemoteEndpoint()) {
                    context.getString(R.string.agclio_codex_plugins_runtime_reopen)
                }
                targetBinding
            }
            val scopedParams = if (method == "plugin/installed" || method == "plugin/list") buildJsonObject {
                params.forEach { (key, value) -> put(key, value) }
                backend.nativePluginSettingsCwd(binding)?.let { put("cwds", JsonArray(listOf(JsonPrimitive(it)))) }
            } else params
            backend.client.rpc(method, scopedParams, timeoutMs = timeoutMs, binding = binding).getOrThrow()
        }.onFailure { if (it is CancellationException) throw it }

    suspend fun longPluginRpc(method: String, params: JsonObject): Result<JsonElement> {
        // The remote bridge does not expose a frozen authenticated plugin binding.
        val binding = targetBinding?.takeIf { targetReady && !remote } ?: return pluginRpc(method, params, 300_000)
        val app = context.applicationContext
        val busy = app.getString(R.string.shared_tools_working)
        val changed = app.getString(R.string.agclio_codex_plugins_runtime_changed)
        return runCatching {
            ComponentTasks.awaitOwned("codex:plugin-download:${binding.bindingId}", busy) {
                check(!AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(app).identity == binding.runtime.identity) { changed }
                backend.client.rpc(method, params, timeoutMs = 300_000, binding = binding).getOrThrow()
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun parseCatalog(response: Result<JsonElement>): Result<CxPluginData> = withContext(Dispatchers.Default) {
        response.mapCatching {
            parsePluginList(
                it,
                context.getString(R.string.agclio_codex_plugins_catalog_invalid),
                context.getString(R.string.agclio_codex_plugins_catalog_missing),
            )
        }
    }

    suspend fun reload(index: Int = tab) {
        if (loadingByTab[index] == true) return
        loadingByTab[index] = true
        errorsByTab.remove(index)
        try {
            do {
                val revision = inventoryRevision
                val response = when (index) {
                    0 -> {
                        val installed = pluginRpc("plugin/installed", buildJsonObject { }, 90_000)
                        parseCatalog(if (installed.exceptionOrNull()?.let(::missingMethod) == true)
                            pluginRpc("plugin/list", CODEX_LOCAL_MARKET_PARAMS, 90_000)
                        else installed)
                    }
                    1 -> loadCodexPluginMarket(
                        requestCatalog = { parseCatalog(pluginRpc("plugin/list", it, 90_000)) },
                        curatedError = {
                            context.getString(
                                R.string.agclio_codex_plugins_curated_failed,
                                friendly(it, oldCodexMessage, noResponse),
                            )
                        },
                        standardError = {
                            context.getString(
                                R.string.agclio_codex_plugins_standard_failed,
                                friendly(it, oldCodexMessage, noResponse),
                            )
                        },
                        showPartial = { if (revision == inventoryRevision) dataByTab[index] = it },
                    )
                    else -> parseCatalog(pluginRpc("plugin/list", CODEX_LOCAL_MARKET_PARAMS, 90_000))
                }
                // Do not let a read started before installation overwrite the new inventory.
                if (revision == inventoryRevision) {
                    response.onSuccess { dataByTab[index] = it }
                        .onFailure { errorsByTab[index] = friendly(it, oldCodexMessage, noResponse) }
                    break
                }
            } while (index == tab)
        } finally {
            loadingByTab.remove(index)
        }
    }
    // 进入标签即加载；在线目录首次进入时直接请求网络，不再让用户先点「加载」。
    LaunchedEffect(tab) {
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

    fun run(key: String, action: String, method: String, params: JsonObject, download: Boolean = false, notifyResult: (JsonElement) -> Unit) {
        ops[key] = action
        scope.launch(start = if (download) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT) {
            (if (download) longPluginRpc(method, params) else pluginRpc(method, params, 300_000))
                .onSuccess {
                    notifyResult(it)
                    refreshAfterMutation()
                    // a plugin brings skills: the "/" menu reads them again
                    backend.refreshSkills()
                }
                .onFailure {
                    toast(friendly(it, oldCodexMessage, noResponse), ok = false)
                    if (it is CodexRpcException && it.outcomeUnknown) refreshAfterMutation()
                }
            ops.remove(key)
        }
    }

    fun install(p: CxPlugin) = run(p.id, "install", "plugin/install", p.targetParams(), download = true) { res ->
        val apps = (res as? JsonObject)?.a("appsNeedingAuth").orEmpty().mapNotNull { (it as? JsonObject)?.str("name") }
        val title = catalogText.name(p.title)
        toast(if (apps.isNotEmpty()) context.getString(R.string.agclio_codex_plugins_installed_auth, title, apps.joinToString())
            else context.getString(R.string.agclio_codex_plugins_installed_message, title))
    }

    fun showDetail(p: CxPlugin) {
        ops[p.id] = "read"
        scope.launch {
            pluginRpc("plugin/read", p.targetParams(), 90_000).onSuccess { result ->
                val plugin = (result as? JsonObject).o("plugin")
                if (plugin == null) {
                    toast(context.getString(R.string.agclio_codex_plugins_detail_missing), ok = false)
                } else {
                    val sections = buildList {
                        add("ID: ${p.id}")
                        plugin.str("description")?.takeIf { it.isNotBlank() }?.let { add(it) }
                        val skills = plugin.a("skills").orEmpty().mapNotNull { (it as? JsonObject)?.str("name") }
                        if (skills.isNotEmpty()) add(context.getString(R.string.agclio_codex_plugins_skills, skills.joinToString()))
                        val mcp = plugin.a("mcpServers").orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
                        if (mcp.isNotEmpty()) add("MCP: ${mcp.joinToString()}")
                        val apps = plugin.a("apps").orEmpty().mapNotNull { (it as? JsonObject)?.str("name") }
                        if (apps.isNotEmpty()) add(context.getString(R.string.agclio_codex_plugins_apps, apps.joinToString()))
                        val prompts = plugin.o("summary").o("interface").a("defaultPrompt").orEmpty()
                            .mapNotNull { (it as? JsonPrimitive)?.content }
                        if (prompts.isNotEmpty()) add(context.getString(R.string.agclio_codex_plugins_prompts, prompts.joinToString("\n")))
                    }
                    detail = p to sections.joinToString("\n\n")
                }
            }.onFailure { toast(friendly(it, oldCodexMessage, noResponse), ok = false) }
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
        }) { receipt ->
            when ((receipt as? JsonObject).str("status")) {
                "ok" -> toast(context.getString(R.string.agclio_codex_plugins_changes_submitted))
                "okOverridden" -> AppToastHelper.showToast(
                    context.getString(R.string.agclio_codex_plugins_changes_overridden), ChatToastType.INFO,
                )
                else -> toast(context.getString(R.string.agclio_codex_plugins_changes_unconfirmed), ok = false)
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(top = LocalPageHeaderHeight.current)) {
        ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector(
            options = listOf(
                ai.antigem.ui.designsystem.DsSegmentOption(0, stringResource(R.string.agclio_codex_plugins_installed)),
                ai.antigem.ui.designsystem.DsSegmentOption(1, stringResource(R.string.agclio_codex_plugins_discover)),
                ai.antigem.ui.designsystem.DsSegmentOption(2, stringResource(R.string.agclio_codex_plugins_markets)),
            ),
            selected = tab,
            onSelect = { tab = it },
            style = DsSlidingSelectorStyle.HighContrast,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            textStyle = MaterialTheme.typography.labelMedium.copy(
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            ),
        )
        if (data == null && tab != 2) {
            Column(Modifier.padding(SettingsDesign.PageGutter)) {
                if (error != null) {
                    DsHintBanner(text = error, tone = DsStatusTone.DANGER)
                    Spacer(Modifier.height(8.dp))
                    if (tab == 1) {
                        DsButton(
                            text = stringResource(R.string.chat_screen_retry),
                            onClick = { scope.launch { reload(1) } },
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
        val d = data ?: CxPluginData(emptyList(), emptyList())
        val installed = d.all.filter { it.installed }
        val q = query.trim().lowercase()
        val results = if (q.isEmpty()) d.all else d.all.filter { "${it.title}\n${it.name}\n${it.description}\n${it.category.orEmpty()}\n${catalogText.name(it.title)}\n${catalogText.description(it.description)}\n${catalogText.name(it.category.orEmpty())}\n${it.marketplace}".lowercase().contains(q) }
        val listState = rememberLazyListState()
        LaunchedEffect(scrollToMarket, d) {
            val name = scrollToMarket ?: return@LaunchedEffect
            val i = d.marketplaces.indexOfFirst { it.name == name }
            // before the marketplaces: the error lines and "add"; only the opened one has rows under it
            if (tab == 2 && i >= 0) {
                val retryRows = if (error != null || d.loadErrors.isNotEmpty()) 1 else 0
                listState.animateScrollToItem((if (error != null) 1 else 0) + d.loadErrors.size + 1 + retryRows + i)
            }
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
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 16.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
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
                        val hasSwitch = p.enabled != null && p.canInstall && p.disabledReason == null
                        PluginCard(p, ops[p.id], showSwitch = hasSwitch, showInstalledBadge = false) {
                            if (hasSwitch) {
                                DsSwitch(
                                    checked = p.enabled,
                                    enabled = ops[p.id] == null,
                                    onCheckedChange = { toggle(p) }
                                )
                            }
                            Box {
                                DsIconButton(
                                    icon = DsRoundedIcons.More,
                                    label = stringResource(R.string.agclio_codex_plugins_more),
                                    enabled = ops[p.id] == null,
                                    onClick = { pluginMenuOpen = true }
                                )
                                DsAnchoredPopup(
                                    expanded = pluginMenuOpen,
                                    onDismissRequest = { pluginMenuOpen = false },
                                    fitContent = true
                                ) {
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.agclio_codex_plugins_show_capabilities)) },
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
                            placeholder = stringResource(R.string.claude_settings_screen_search_plugins, d.all.size.toString()),
                            clearDescription = stringResource(R.string.accounts_ui_close),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    if (loading) item(key = "market_loading") {
                        DsLoadingRow(stringResource(R.string.agclio_codex_plugins_curated_loading))
                    }
                    if (error != null || d.loadErrors.isNotEmpty()) item(key = "retry") {
                        DsButton(
                            text = stringResource(R.string.chat_screen_retry),
                            onClick = { scope.launch { reload(1) } },
                            kind = DsButtonKind.SECONDARY,
                            enabled = !loading,
                        )
                    }
                    if (results.isEmpty() && error == null && d.loadErrors.isEmpty() && !loading) item(key = "empty") {
                        DsEmptyState(
                            icon = DsRoundedIcons.Extensions,
                            title = stringResource(
                                if (q.isEmpty()) R.string.agclio_codex_plugins_catalog_empty
                                else R.string.ext_plaza_empty_results
                            ),
                        )
                    } else if (results.isNotEmpty()) item(key = "count") {
                        Hint(stringResource(R.string.claude_settings_screen_plugin_s, results.size.toString()))
                    }
                    items(results.size, key = { "a_${results[it].id}_$it" }) { i ->
                        val p = results[i]
                        PluginCard(p, ops[p.id]) {
                            if (!p.installed) DsButton(
                                text = stringResource(R.string.claude_settings_screen_install),
                                onClick = { install(p) },
                                kind = DsButtonKind.SECONDARY,
                                enabled = ops[p.id] == null && p.canInstall
                            )
                            DsIconButton(
                                icon = DsRoundedIcons.About,
                                label = stringResource(R.string.agclio_codex_plugins_show_capabilities),
                                onClick = { showDetail(p) },
                            )
                        }
                    }
                }
                else -> {
                    item(key = "add") {
                        SettingsSection(
                            footer = stringResource(R.string.codex_plugins_page_a_marketplace_is_a_git_repository_with)
                        ) {
                        DsGroupedCard(
                            contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)) {
                                Text(
                                    text = stringResource(R.string.claude_settings_screen_add_a_marketplace),
                                    style = AgclioDesign.typography.rowTitle,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Hint(stringResource(R.string.codex_plugins_page_github_owner_repo_owner_repo_branch_or))
                            }
                            lastFailed?.let { failed ->
                                ai.antigem.ui.settings.SetupWithAiLink(AppColors.primary) { aiSetup = failed }
                            }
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
                                        val source = marketSource
                                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                            longPluginRpc("marketplace/add", buildJsonObject { put("source", source) })
                                                .onSuccess { res ->
                                                    val o = res as? JsonObject
                                                    val name = o.str("marketplaceName") ?: marketSource
                                                    toast(context.getString(if (o.bool("alreadyAdded") == true) R.string.agclio_codex_plugins_market_exists else R.string.agclio_codex_plugins_market_added, name))
                                                    marketSource = ""
                                                    refreshAfterMutation()
                                                    // open it with its plugins, so they can be installed right here
                                                    expandedMarket = name
                                                    marketQuery = ""
                                                    scrollToMarket = name
                                                    lastFailed = null
                                                }
                                                .onFailure {
                                                    toast(friendly(it, oldCodexMessage, noResponse), ok = false)
                                                    // A timed-out mutation may already have succeeded. Do not suggest repeating it.
                                                    if (it is CodexRpcException && it.outcomeUnknown) {
                                                        aiSetup = null
                                                        lastFailed = null
                                                        refreshAfterMutation()
                                                    } else if (it is CodexRpcException) {
                                                        aiSetup = marketSource to friendly(it, oldCodexMessage, noResponse)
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
                    if (error != null || d.loadErrors.isNotEmpty()) item(key = "source_retry") {
                        DsButton(
                            text = stringResource(R.string.chat_screen_retry),
                            onClick = { scope.launch { reload(2) } },
                            kind = DsButtonKind.SECONDARY,
                            enabled = !loading,
                        )
                    } else if (data == null && loading) item(key = "sources_loading") {
                        DsLoadingRow(stringResource(R.string.codex_plugins_page_loading_plugins))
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
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)) {
                                            Text(
                                                text = catalogText.name(m.title),
                                                style = AgclioDesign.typography.rowTitle,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = listOfNotNull(
                                                    pluralStringResource(R.plurals.agclio_codex_plugins_count, m.plugins.size, m.plugins.size),
                                                    stringResource(R.string.agclio_codex_plugins_built_in).takeIf { builtIn },
                                                    m.name.takeIf { m.title != m.name },
                                                ).joinToString(" · "),
                                                style = AgclioDesign.typography.rowSubtitle,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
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
                                                label = stringResource(R.string.agclio_codex_plugins_more),
                                                onClick = { mktMenuOpen = true }
                                            )
                                            DsAnchoredPopup(expanded = mktMenuOpen, onDismissRequest = { mktMenuOpen = false }, fitContent = true) {
                                                DsActionItem(
                                                    text = { Text(stringResource(R.string.codex_plugins_page_update_catalog)) },
                                                    leadingIcon = { Icon(DsRoundedIcons.Refresh, contentDescription = null) },
                                                    onClick = {
                                                        mktMenuOpen = false
                                                        run("m:" + m.name, "update", "marketplace/upgrade", buildJsonObject { put("marketplaceName", m.name) }, download = true) { res ->
                                                            val response = res as? JsonObject
                                                            val errors = response.a("errors")
                                                            val upgraded = response.a("upgradedRoots")
                                                            val selected = response.a("selectedMarketplaces")?.any {
                                                                it is JsonPrimitive && it.isString && it.content == m.name
                                                            } == true
                                                            val reason = errors?.firstNotNullOfOrNull { (it as? JsonObject).str("message")?.takeIf(String::isNotBlank) }
                                                            when {
                                                                reason != null -> toast("${m.title}: $reason", ok = false)
                                                                !selected || errors == null || errors.isNotEmpty() || upgraded == null ->
                                                                    toast(context.getString(R.string.agclio_codex_plugins_market_update_unconfirmed, m.title), ok = false)
                                                                else -> toast(context.getString(
                                                                    if (upgraded.isEmpty()) R.string.agclio_codex_plugins_market_current
                                                                    else R.string.agclio_codex_plugins_market_updated,
                                                                    m.title,
                                                                ))
                                                            }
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
            title = catalogText.name(p.title), message = body, confirmLabel = stringResource(R.string.agclio_codex_plugins_copy_id), dismissLabel = stringResource(R.string.agclio_codex_plugins_close),
            onConfirm = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(p.id)); detail = null },
            onDismiss = { detail = null }
        )
    }
    pendingUninstall?.let { (id, title) ->
        DsConfirmDialog(
            title = stringResource(R.string.agclio_codex_plugins_uninstall_title, title),
            message = stringResource(R.string.agclio_codex_plugins_uninstall_warning),
            confirmLabel = stringResource(R.string.claude_settings_screen_uninstall),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { pendingUninstall = null },
            onConfirm = {
                pendingUninstall = null
                run(id, "uninstall", "plugin/uninstall", buildJsonObject { put("pluginId", id) }) { toast(context.getString(R.string.agclio_codex_plugins_uninstalled, title)) }
            }
        )
    }
    pendingRemoveMarket?.let { (name, title) ->
        DsConfirmDialog(
            title = stringResource(R.string.agclio_codex_plugins_remove_title, title),
            message = stringResource(R.string.agclio_codex_plugins_remove_warning),
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { pendingRemoveMarket = null },
            onConfirm = {
                pendingRemoveMarket = null
                run("m:" + name, "remove", "marketplace/remove", buildJsonObject { put("marketplaceName", name) }) { toast(context.getString(R.string.agclio_codex_plugins_removed, title)) }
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
                color = dsReadableForeground(bg.compositeOver(dsGroupedCardColor()), fg)
            )
        }
    }
}

@Composable
private fun PluginCard(
    p: CxPlugin,
    op: String?,
    showSwitch: Boolean = false,
    showInstalledBadge: Boolean = true,
    action: @Composable () -> Unit
) {
    val catalogText = AgentCatalogText.current()
    val metaText = listOfNotNull(
        p.version?.let { "v$it" },
        p.category?.let { localizedPluginCategory(it, catalogText) },
        catalogText.name(p.marketplace),
        if (p.installed && !showSwitch) when (p.enabled) {
            true -> stringResource(R.string.agclio_codex_plugins_enabled)
            false -> stringResource(R.string.agclio_codex_plugins_disabled)
            null -> null
        } else null,
        if (p.installPolicy == "NOT_AVAILABLE") stringResource(R.string.agclio_codex_plugins_unavailable) else null,
        when (p.disabledReason) {
            "disabled_by_admin" -> stringResource(R.string.agclio_codex_plugins_admin_disabled)
            "plan_not_eligible" -> p.eligiblePlanTypes.takeIf { it.isNotEmpty() }?.let {
                stringResource(R.string.agclio_codex_plugins_plan_needed, it.joinToString())
            } ?: stringResource(R.string.agclio_codex_plugins_plan_unavailable)
            "required_app_unavailable" -> stringResource(R.string.agclio_codex_plugins_app_unavailable)
            null -> if (p.availability == "DISABLED_BY_ADMIN") stringResource(R.string.agclio_codex_plugins_service_disabled) else null
            else -> p.disabledReason
        }
    ).joinToString(" · ")
    DsGroupedCard(
        contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
            PluginIcon(p)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)) {
                Text(
                    text = catalogText.name(p.title),
                    style = AgclioDesign.typography.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (metaText.isNotBlank()) {
                    Text(
                        text = metaText,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (op != null) Progress(op)
            else if (p.installed && showInstalledBadge) DsStatusPill(label = stringResource(R.string.claude_settings_screen_installed), tone = DsStatusTone.SUCCESS)
        }
        if (p.description.isNotBlank()) {
            Text(
                text = catalogText.description(p.description),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (op == null) {
            Row(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                action()
            }
        }
    }
}
