package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.agent.extensions.SharedMcpManager
import com.agclio.data.agent.extensions.marketplace.McpPlazaCatalog
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.remote.AndroidLocalBridgeServer
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.theme.isJellyPopupMotionEnabled
import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsJellySearchBarHost
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSearchField
import com.agclio.ui.designsystem.DsTopBarExpandButton
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.dsGroupedCanvasColor
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsJellySearchSource
import com.agclio.ui.designsystem.dsPopupMenuTrigger
import com.agclio.ui.designsystem.dsReadableForeground
import com.agclio.ui.settings.marketplace.ExtensionSubTab
import com.agclio.ui.settings.marketplace.ExtensionSubTabBar
import com.agclio.ui.settings.marketplace.McpAttrFilter
import com.agclio.ui.settings.marketplace.McpDiscoveryContent
import com.agclio.ui.settings.marketplace.McpDiscoveryFilterAnchor
import com.agclio.ui.settings.marketplace.McpPlazaSource
import com.agclio.ui.settings.marketplace.SkillsDiscoveryContent
import com.agclio.ui.settings.marketplace.SkillsDiscoveryFilterAnchor
import com.agclio.ui.settings.marketplace.SkillsInstallSheetRequest
import com.agclio.ui.settings.marketplace.SkillsPlazaSource
import com.agclio.ui.settings.marketplace.SkillsRegionFilter
import com.agclio.ui.settings.marketplace.SkillsRepoInstallBottomSheet
import com.agclio.ui.settings.marketplace.plazaToast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Shared own-header scaffold for MCP and Skills settings pages:
 * - On `已安装`, renders standard [SettingsTopBar] with the page's `+` anchored action.
 * - On `发现`, renders in-place top-bar search via [DsJellySearchBarHost] (morphing cleanly from
 *   the top-bar search icon without inserting a second search bar into the page body).
 */
@Composable
internal fun SharedExtensionPageScaffold(
    title: String,
    onBack: () -> Unit,
    searchEnabled: Boolean,
    searchOpen: Boolean,
    onSearchOpenChange: (Boolean) -> Unit,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    searchPlaceholder: String,
    onSubmitSearch: () -> Unit,
    installedActions: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val searchFocusRequester = remember { FocusRequester() }
    val cardColor = dsGroupedCardColor()
    val colors = MaterialTheme.colorScheme
    val clearDesc = stringResource(R.string.custom_system_prompt_dialog_clear)
    val closeSearchDesc = stringResource(R.string.file_explorer_close_search)
    val closeSearch: () -> Unit = {
        onSearchQueryChange("")
        onSearchOpenChange(false)
    }

    BackHandler(enabled = searchEnabled && searchOpen) {
        closeSearch()
    }

    DsPageFrame(
        overlayHeader = true,
        containerColor = dsGroupedCanvasColor(),
        insets = WindowInsets.safeDrawing
            .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)
            .union(WindowInsets.imeAnimationTarget),
        header = {
            if (!searchEnabled) {
                SettingsTopBar(
                    title = title,
                    onBack = onBack,
                    actions = installedActions,
                )
            } else if (isJellyPopupMotionEnabled()) {
                val activeTint = if (searchQuery.isNotBlank()) colors.primary else colors.onSurface
                val glyphTint = dsReadableForeground(cardColor, activeTint, 3f)
                DsJellySearchBarHost(
                    expanded = searchOpen,
                    triggerOnEnd = true,
                    actionSlotSize = 44.dp,
                    actionVisualSize = 40.dp,
                    gap = AgclioDesign.spacing.xs,
                    expandedRowPadding = PaddingValues(
                        horizontal = AgclioDesign.spacing.md,
                        vertical = AgclioDesign.spacing.xs,
                    ),
                    collapsedContent = { searchAnchor ->
                        SettingsTopBar(
                            title = title,
                            onBack = onBack,
                            actions = {
                                DsTopBarIconButton(
                                    icon = DsRoundedIcons.Search,
                                    contentDescription = searchPlaceholder,
                                    contentColor = activeTint,
                                    onClick = {
                                        searchAnchor.capture()
                                        onSearchOpenChange(true)
                                    },
                                    modifier = Modifier.dsJellySearchSource(searchAnchor, glyphTint),
                                )
                            },
                        )
                    },
                    expandedField = { fieldModifier ->
                        LaunchedEffect(searchOpen) {
                            if (searchOpen) searchFocusRequester.requestFocus()
                        }
                        DsSearchField(
                            value = searchQuery,
                            onValueChange = onSearchQueryChange,
                            placeholder = searchPlaceholder,
                            clearDescription = clearDesc,
                            modifier = fieldModifier.focusRequester(searchFocusRequester),
                            enabled = searchOpen,
                            onSearch = onSubmitSearch,
                            floating = true,
                        )
                    },
                    expandedAction = {
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Close,
                            contentDescription = closeSearchDesc,
                            onClick = closeSearch,
                        )
                    },
                )
            } else if (searchOpen) {
                LaunchedEffect(Unit) { searchFocusRequester.requestFocus() }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = AgclioDesign.spacing.md,
                            vertical = AgclioDesign.spacing.xs,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                ) {
                    DsSearchField(
                        value = searchQuery,
                        onValueChange = onSearchQueryChange,
                        placeholder = searchPlaceholder,
                        clearDescription = clearDesc,
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(searchFocusRequester),
                        onSearch = onSubmitSearch,
                        floating = true,
                    )
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Close,
                        contentDescription = closeSearchDesc,
                        onClick = closeSearch,
                    )
                }
            } else {
                SettingsTopBar(
                    title = title,
                    onBack = onBack,
                    actions = {
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Search,
                            contentDescription = searchPlaceholder,
                            contentColor = if (searchQuery.isNotBlank()) colors.primary else colors.onSurface,
                            onClick = { onSearchOpenChange(true) },
                        )
                    },
                )
            }
        },
    ) {
        SettingsPageBody(content = content)
    }
}

/** Complete MCP settings destination: `已安装` (with built-in capabilities + top-bar `+` menu) and `发现`. */
@Composable
internal fun SharedMcpScreen(
    manager: SharedMcpManager,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val bridge = AndroidLocalBridgeServer.instance
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    val auth = remember(context) { AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }
        .collectAsStateWithLifecycle(initialValue = AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl
        .collectAsStateWithLifecycle(initialValue = AuthPreferences.currentBridgeHttpUrl)
    val epoch = observedSettingsReadEpoch(context)
    val skillsTarget = remember(runtime.id, remote, endpoint, epoch) {
        SkillsSettingsRead.target(context, runtime)
    }

    var activeTab by rememberSaveable { mutableStateOf(ExtensionSubTab.INSTALLED) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var searchTrigger by remember { mutableIntStateOf(0) }
    var mcpSource by rememberSaveable { mutableStateOf(McpPlazaSource.CURATED) }
    var mcpAttr by rememberSaveable { mutableStateOf(McpAttrFilter.ALL) }
    var mcpCategory by rememberSaveable { mutableStateOf<String?>(null) }
    var filterMenuOpen by remember { mutableStateOf(false) }
    var showAddMenu by remember { mutableStateOf(false) }
    var addBusy by remember { mutableStateOf(false) }
    var pendingAddDraft by remember { mutableStateOf<Pair<Int, McpDraft>?>(null) }
    var addRequestSeq by remember { mutableIntStateOf(0) }
    var inventoryRevision by remember { mutableIntStateOf(0) }

    val availableMcpCategories = remember {
        McpPlazaCatalog.allPresets.map { it.category }.filter { it.isNotBlank() }.distinct()
    }

    fun requestAdd(draft: McpDraft) {
        showAddMenu = false
        addRequestSeq += 1
        pendingAddDraft = addRequestSeq to draft
    }

    val filterTriggerLabel = when (mcpSource) {
        McpPlazaSource.CURATED -> stringResource(R.string.ext_plaza_source_curated)
        McpPlazaSource.REGISTRY -> stringResource(R.string.ext_plaza_filter_registry)
        McpPlazaSource.MODELSCOPE -> stringResource(R.string.ext_plaza_filter_modelscope)
    }
    val hasActiveFilter = mcpSource == McpPlazaSource.CURATED && (mcpAttr != McpAttrFilter.ALL || mcpCategory != null)

    SharedExtensionPageScaffold(
        title = stringResource(R.string.settings_section_shared_mcp_title),
        onBack = onBack,
        searchEnabled = activeTab == ExtensionSubTab.DISCOVER,
        searchOpen = searchOpen,
        onSearchOpenChange = { searchOpen = it },
        searchQuery = query,
        onSearchQueryChange = { query = it },
        searchPlaceholder = stringResource(R.string.shared_mcp_search_placeholder),
        onSubmitSearch = { searchTrigger += 1 },
        installedActions = {
            val addMenuTrigger = rememberDsPopupTriggerState()
            Box {
                DsTopBarExpandButton(
                    expanded = showAddMenu,
                    onToggle = { showAddMenu = !showAddMenu },
                    contentDescription = stringResource(R.string.shared_mcp_add),
                    modifier = Modifier.dsPopupMenuTrigger(
                        expanded = showAddMenu,
                        trigger = addMenuTrigger,
                        onOpen = { showAddMenu = true },
                        enabled = !addBusy,
                    ),
                    enabled = !addBusy,
                )
                DsAnchoredPopup(
                    expanded = showAddMenu,
                    trigger = addMenuTrigger,
                    onDismissRequest = { showAddMenu = false },
                    fitContent = true,
                    belowAnchor = true,
                ) {
                    DsActionItem(
                        text = { Text(stringResource(R.string.agent_mcp_add_remote)) },
                        leadingIcon = { Icon(DsRoundedIcons.Link, null) },
                        onClick = { requestAdd(McpDraft(remote = true)) },
                    )
                    DsActionItem(
                        text = { Text(stringResource(R.string.agent_mcp_add_local)) },
                        leadingIcon = { Icon(DsRoundedIcons.Terminal, null) },
                        onClick = { requestAdd(McpDraft(remote = false)) },
                    )
                    DsActionItem(
                        text = { Text(stringResource(R.string.agent_mcp_import_json)) },
                        leadingIcon = { Icon(DsRoundedIcons.Code, null) },
                        onClick = { requestAdd(McpDraft()) },
                    )
                    DsHairlineDivider()
                    val presets = listOf(
                        Triple("terminal", "/terminal", R.string.shared_mcp_terminal),
                        Triple("theme", "/theme", R.string.shared_mcp_theme),
                    )
                    presets.forEach { (name, path, labelRes) ->
                        DsActionItem(
                            text = { Text(stringResource(labelRes)) },
                            leadingIcon = { Icon(DsRoundedIcons.Mcp, null) },
                            onClick = {
                                val deviceId = android.provider.Settings.Secure.getString(
                                    context.contentResolver,
                                    android.provider.Settings.Secure.ANDROID_ID,
                                ).orEmpty()
                                requestAdd(
                                    McpDraft(
                                        name = name,
                                        url = "http://127.0.0.1:" + bridge.boundPort + path,
                                        headers = if (deviceId.isBlank()) "" else "X-Device-Id: $deviceId",
                                    )
                                )
                            },
                        )
                    }
                }
            }
        },
    ) {
        ExtensionSubTabBar(
            selectedTab = activeTab,
            onSelectTab = { next ->
                activeTab = next
                if (next == ExtensionSubTab.INSTALLED) {
                    searchOpen = false
                    query = ""
                    filterMenuOpen = false
                } else {
                    showAddMenu = false
                }
            },
            trailing = if (activeTab == ExtensionSubTab.DISCOVER) {
                {
                    McpDiscoveryFilterAnchor(
                        triggerLabel = filterTriggerLabel,
                        hasActiveFilter = hasActiveFilter,
                        expanded = filterMenuOpen,
                        onExpandedChange = { filterMenuOpen = it },
                        mcpSource = mcpSource,
                        onSelectMcpSource = { mcpSource = it },
                        mcpAttr = mcpAttr,
                        onSelectMcpAttr = { mcpAttr = it },
                        mcpCategory = mcpCategory,
                        availableMcpCategories = availableMcpCategories,
                        onSelectMcpCategory = { mcpCategory = it },
                    )
                }
            } else null,
        )

        when (activeTab) {
            ExtensionSubTab.INSTALLED -> SharedMcpContent(
                manager = manager,
                inventoryRevision = inventoryRevision,
                externalAddRequest = pendingAddDraft,
                onExternalAddConsumed = { pendingAddDraft = null },
                onBusyChanged = { addBusy = it },
            )

            ExtensionSubTab.DISCOVER -> McpDiscoveryContent(
                mcpManager = manager,
                skillsTarget = skillsTarget,
                query = query,
                searchTrigger = searchTrigger,
                mcpSource = mcpSource,
                mcpAttr = mcpAttr,
                mcpCategory = mcpCategory,
                onResetFilters = {
                    mcpAttr = McpAttrFilter.ALL
                    mcpCategory = null
                },
                onNavigateToInstalled = {
                    searchOpen = false
                    query = ""
                    inventoryRevision += 1
                    activeTab = ExtensionSubTab.INSTALLED
                },
            )
        }
    }
}

/** Complete Skills settings destination: `已安装` (with top-bar `+`) and `发现`. */
@Composable
internal fun SharedSkillsScreen(
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    val auth = remember(context) { AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }
        .collectAsStateWithLifecycle(initialValue = AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl
        .collectAsStateWithLifecycle(initialValue = AuthPreferences.currentBridgeHttpUrl)
    val epoch = observedSettingsReadEpoch(context)
    val skillsTarget = remember(runtime.id, remote, endpoint, epoch) {
        SkillsSettingsRead.target(context, runtime)
    }

    var activeTab by rememberSaveable { mutableStateOf(ExtensionSubTab.INSTALLED) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var searchTrigger by remember { mutableIntStateOf(0) }
    var skillsSource by rememberSaveable { mutableStateOf(SkillsPlazaSource.CURATED) }
    var skillsRegion by rememberSaveable { mutableStateOf(SkillsRegionFilter.ALL) }
    var filterMenuOpen by remember { mutableStateOf(false) }
    var addRequestSeq by remember { mutableIntStateOf(0) }
    var skillsBusy by remember { mutableStateOf(false) }
    var inventoryRevision by remember { mutableIntStateOf(0) }
    var skillInstallSheet by remember { mutableStateOf<SkillsInstallSheetRequest?>(null) }

    val filterTriggerLabel = when (skillsSource) {
        SkillsPlazaSource.CURATED -> stringResource(R.string.ext_plaza_skills_filter_curated)
        SkillsPlazaSource.TRENDING -> stringResource(R.string.ext_plaza_skills_filter_trending)
    }
    val hasActiveFilter = skillsSource == SkillsPlazaSource.CURATED && skillsRegion != SkillsRegionFilter.ALL

    SharedExtensionPageScaffold(
        title = stringResource(R.string.extension_skills),
        onBack = onBack,
        searchEnabled = activeTab == ExtensionSubTab.DISCOVER,
        searchOpen = searchOpen,
        onSearchOpenChange = { searchOpen = it },
        searchQuery = query,
        onSearchQueryChange = { query = it },
        searchPlaceholder = stringResource(R.string.shared_skills_search_placeholder),
        onSubmitSearch = { searchTrigger += 1 },
        installedActions = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Add,
                contentDescription = stringResource(R.string.extension_add_skill),
                enabled = !skillsBusy,
                onClick = { addRequestSeq += 1 },
            )
        },
    ) {
        ExtensionSubTabBar(
            selectedTab = activeTab,
            onSelectTab = { next ->
                activeTab = next
                if (next == ExtensionSubTab.INSTALLED) {
                    searchOpen = false
                    query = ""
                    filterMenuOpen = false
                }
            },
            trailing = if (activeTab == ExtensionSubTab.DISCOVER) {
                {
                    SkillsDiscoveryFilterAnchor(
                        triggerLabel = filterTriggerLabel,
                        hasActiveFilter = hasActiveFilter,
                        expanded = filterMenuOpen,
                        onExpandedChange = { filterMenuOpen = it },
                        skillsSource = skillsSource,
                        onSelectSkillsSource = { skillsSource = it },
                        skillsRegion = skillsRegion,
                        onSelectSkillsRegion = { skillsRegion = it },
                    )
                }
            } else null,
        )

        when (activeTab) {
            ExtensionSubTab.INSTALLED -> AgentSkillsContent(
                agent = null,
                accent = AppColors.primary,
                showAdd = true,
                showInstalled = true,
                inventoryRevision = inventoryRevision,
                externalAddRequest = addRequestSeq,
                showAddAction = false,
                onBusyChanged = { skillsBusy = it },
            )

            ExtensionSubTab.DISCOVER -> SkillsDiscoveryContent(
                skillsTarget = skillsTarget,
                query = query,
                searchTrigger = searchTrigger,
                skillsSource = skillsSource,
                skillsRegion = skillsRegion,
                onResetFilters = { skillsRegion = SkillsRegionFilter.ALL },
                onInspectSkillRepo = { skillInstallSheet = it },
                onNavigateToInstalled = {
                    searchOpen = false
                    query = ""
                    inventoryRevision += 1
                    activeTab = ExtensionSubTab.INSTALLED
                },
            )
        }
    }

    skillInstallSheet?.let { req ->
        SkillsRepoInstallBottomSheet(
            request = req,
            skillsTarget = skillsTarget,
            onDismiss = { skillInstallSheet = null },
            onInstalled = { count ->
                plazaToast(context.getString(R.string.ext_plaza_skills_installed_toast, count), ok = true)
                skillInstallSheet = null
                searchOpen = false
                query = ""
                inventoryRevision += 1
                activeTab = ExtensionSubTab.INSTALLED
            },
        )
    }
}
