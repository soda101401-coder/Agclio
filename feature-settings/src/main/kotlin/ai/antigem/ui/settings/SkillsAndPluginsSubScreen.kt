package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.remote.dto.BuildWithGooglePluginItemDto
import ai.antigem.data.remote.dto.InstalledPluginDto
import ai.antigem.data.remote.dto.SkillDefinitionDto
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.*
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsGroupedListRow
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SkillsAndPluginsSubScreen(
    skills: List<SkillDefinitionDto>,
    isSkillsLoading: Boolean,
    skillsFilterScope: String,
    onSetSkillsFilterScope: (String) -> Unit,
    onRefreshSkills: () -> Unit,
    installedPlugins: List<InstalledPluginDto>,
    isInstalledPluginsLoading: Boolean,
    onRefreshInstalledPlugins: () -> Unit,
    googlePlugins: List<BuildWithGooglePluginItemDto>,
    isGooglePluginsLoading: Boolean,
    installingGooglePluginId: String?,
    deletingPluginId: String? = null,
    onRefreshGooglePlugins: () -> Unit,
    onInstallGooglePlugin: (String, String) -> Unit,
    onDeletePlugin: (String, String) -> Unit = { _, _ -> },
    statusMessage: String?,
    errorMessage: String?,
    onClearStatus: () -> Unit,
    cardBg: Color,
    cardBorder: BorderStroke?,
    localImportsAvailable: Boolean = true
) {
    var selectedTab by remember { mutableIntStateOf(0) } // 0: Skills, 1: Installed Plugins, 2: Google Marketplace
    var selectedSkillForDetail by remember { mutableStateOf<SkillDefinitionDto?>(null) }
    var selectedInstalledPluginName by remember { mutableStateOf<String?>(null) }
    var selectedCatalogPluginId by remember { mutableStateOf<String?>(null) }
    val installedDetailsListState = key(selectedInstalledPluginName) { rememberLazyListState() }
    var showLocalSkills by remember { mutableStateOf(false) }
    var showSkillsFromGitHub by remember { mutableStateOf(false) }
    var showPluginFromGitHub by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        onRefreshSkills()
        onRefreshInstalledPlugins()
        onRefreshGooglePlugins()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = LocalPageHeaderHeight.current)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            // Status/Error Banners
            if (!errorMessage.isNullOrBlank()) {
                DsHintBanner(
                    text = errorMessage,
                    icon = DsRoundedIcons.Warning,
                    tone = DsStatusTone.DANGER,
                    actionLabel = stringResource(R.string.browser_screen_dismiss),
                    onAction = onClearStatus
                )
            }

            if (!statusMessage.isNullOrBlank()) {
                DsHintBanner(
                    text = statusMessage,
                    icon = DsRoundedIcons.Success,
                    tone = DsStatusTone.SUCCESS,
                    actionLabel = stringResource(R.string.browser_screen_dismiss),
                    onAction = onClearStatus
                )
            }

            // Top Navigation Tabs
            val navTabs = listOf(
                Triple(0, stringResource(R.string.skills_and_plugins_sub_screen_skills, skills.size.toString()), DsRoundedIcons.Skills),
                Triple(1, stringResource(R.string.skills_and_plugins_sub_screen_plugins, installedPlugins.size.toString()), DsRoundedIcons.Extensions),
                Triple(2, stringResource(R.string.skills_and_plugins_sub_screen_store), DsRoundedIcons.Store)
            )
            val navIcons = remember(navTabs) { navTabs.associate { it.first to it.third } }
            ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector(
                style = ai.antigem.ui.designsystem.DsSlidingSelectorStyle.HighContrast,
                options = navTabs.map { (id, label, _) ->
                    ai.antigem.ui.designsystem.DsSegmentOption(value = id, label = label)
                },
                selected = selectedTab,
                onSelect = { selectedTab = it },
                itemExtraWidth = AgclioDesign.iconSizes.xs + AgclioDesign.spacing.xs,
                textStyle = AgclioDesign.typography.rowSubtitle
            ) { option, _, contentColor ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    navIcons[option.value]?.let { icon ->
                        Icon(icon, contentDescription = null, tint = contentColor, modifier = Modifier.size(AgclioDesign.iconSizes.xs))
                    }
                    Text(
                        text = option.label,
                        style = AgclioDesign.typography.rowSubtitle,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Tab Content
            DsSegmentedContent(
                selected = selectedTab,
                indexOf = { it },
                modifier = Modifier.weight(1f).fillMaxWidth(),
                label = "skills_and_plugins_tab"
            ) { activeTab ->
                when (activeTab) {
                    0 -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                        if (localImportsAvailable) DsSettingsGroup(2, dividerStartIndent = 54.dp) { index ->
                            if (index == 0) DsSettingsRow(title = stringResource(R.string.agclio_agent_github_skills),
                                icon = DsRoundedIcons.Add, showChevron = true, onClick = { showSkillsFromGitHub = true })
                            else DsSettingsRow(title = "本地技能", icon = DsRoundedIcons.Folder,
                                showChevron = true, onClick = { showLocalSkills = true })
                        }
                        SkillsTabView(
                            skills = skills,
                            isLoading = isSkillsLoading,
                            filterScope = skillsFilterScope,
                            onSetScope = onSetSkillsFilterScope,
                            onSkillClick = { selectedSkillForDetail = it }
                        )
                    }
                    1 -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                        if (localImportsAvailable) DsSettingsGroup(1) {
                            DsSettingsRow(title = stringResource(R.string.agclio_agent_github_plugins),
                                icon = DsRoundedIcons.Add, showChevron = true, onClick = { showPluginFromGitHub = true })
                        }
                        InstalledPluginsTabView(
                            plugins = installedPlugins,
                            isLoading = isInstalledPluginsLoading,
                            deletingPluginId = deletingPluginId,
                            onPluginClick = { selectedInstalledPluginName = it.name },
                        )
                    }
                    2 -> GooglePluginsStoreTabView(
                        catalog = googlePlugins,
                        isLoading = isGooglePluginsLoading,
                        installedPlugins = installedPlugins,
                        installingPluginId = installingGooglePluginId,
                        onInstall = onInstallGooglePlugin,
                        onPluginClick = { selectedCatalogPluginId = it },
                    )
                }
            }
        }
    }

    if (localImportsAvailable && showLocalSkills) {
        AgentSkillsSubPage(AgentKind.AGY, AppColors.primary, "本地技能", manageOnly = true) {
            showLocalSkills = false
            onRefreshSkills()
        }
    }
    if (localImportsAvailable && showSkillsFromGitHub) {
        AgentSkillsSubPage(AgentKind.AGY, AppColors.primary, "添加技能", addOnly = true) {
            showSkillsFromGitHub = false
            onRefreshSkills()
        }
    }
    if (localImportsAvailable && showPluginFromGitHub) {
        AgyGitHubPluginDialog(
            accent = AppColors.primary,
            onInstalled = { onRefreshInstalledPlugins(); onRefreshSkills() },
            onDismiss = { showPluginFromGitHub = false }
        )
    }

    // A single route is visible: a bundled skill returns to its plugin, without stacking dialogs.
    val skill = selectedSkillForDetail
    val installedPlugin = installedPlugins.firstOrNull { it.name == selectedInstalledPluginName }
    val catalogPlugin = selectedCatalogPluginId?.let { id -> googlePlugins.firstOrNull { it.plugin?.uid == id } }
    when {
        skill != null -> SkillDetailMarkdownDialog(skill) { selectedSkillForDetail = null }
        installedPlugin != null -> InstalledPluginDetails(
            plugin = installedPlugin,
            listState = installedDetailsListState,
            availableSkills = skills,
            isDeleting = deletingPluginId == installedPlugin.name,
            onDismiss = { selectedInstalledPluginName = null },
            onDelete = { plugin ->
                selectedInstalledPluginName = null
                onDeletePlugin(plugin.name, plugin.displayName.ifBlank { plugin.name })
            },
            onSkillClick = { selectedSkillForDetail = it },
        )
        catalogPlugin != null -> CatalogPluginDetails(
            item = catalogPlugin,
            onDismiss = { selectedCatalogPluginId = null },
        )
    }
}

// ==================== TAB 1: SKILLS LIST & SCOPE ====================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SkillsTabView(
    skills: List<SkillDefinitionDto>,
    isLoading: Boolean,
    filterScope: String,
    onSetScope: (String) -> Unit,
    onSkillClick: (SkillDefinitionDto) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        // Scope Filter Row (flat chips, avoids stacking a second sliding selector below the top tabs)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            DsPresetChip(
                label = stringResource(R.string.skills_and_plugins_sub_screen_global_default),
                selected = filterScope == "GLOBAL",
                onClick = { onSetScope("GLOBAL") }
            )
            DsPresetChip(
                label = stringResource(R.string.skills_and_plugins_sub_screen_project_workspace),
                selected = filterScope == "WORKSPACE",
                onClick = { onSetScope("WORKSPACE") }
            )
            DsPresetChip(
                label = stringResource(R.string.skills_and_plugins_sub_screen_all),
                selected = filterScope == "ALL",
                onClick = { onSetScope("ALL") }
            )
        }

        if (isLoading && skills.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                DsActivityIndicator(color = AppColors.info)
            }
        } else if (skills.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    text = if (filterScope == "WORKSPACE") stringResource(R.string.skills_and_plugins_sub_screen_no_workspace_scoped_skills_agents_skills_found) else stringResource(R.string.skills_and_plugins_sub_screen_no_skills_discovered),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            val listState = androidx.compose.foundation.lazy.rememberLazyListState()
            val bounce = ai.antigem.ui.components.rememberBouncyLazyScroll(listState)
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth().then(bounce.modifier),
                contentPadding = PaddingValues(bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()),
                verticalArrangement = Arrangement.spacedBy(SettingsDesign.ItemSpacing),
                userScrollEnabled = bounce.userScrollEnabled,
                overscrollEffect = bounce.overscrollEffect
            ) {
                itemsIndexed(skills, key = { _, entry -> entry.path.ifBlank { entry.name } }) { index, skill ->
                    SkillItemCard(shape = SettingsDesign.groupShape(index, skills.size), showDivider = index < skills.size - 1, skill = skill, onClick = { onSkillClick(skill) })
                }
            }
        }
    }
}

@Composable
private fun SkillItemCard(
    skill: SkillDefinitionDto,
    onClick: () -> Unit,
    shape: androidx.compose.ui.graphics.Shape,
    showDivider: Boolean = false
) {
    val category = when (skill.discoveryCategory) {
        "DISCOVERY_CATEGORY_BUILTIN" -> stringResource(R.string.agclio_agent_skill_builtin)
        "DISCOVERY_CATEGORY_INSTALLED" -> stringResource(R.string.agclio_agent_skill_installed)
        "DISCOVERY_CATEGORY_WORKSPACE" -> stringResource(R.string.agclio_agent_skill_workspace)
        else -> stringResource(R.string.agclio_agent_skill_global)
    }
    DsGroupedListRow(shape = shape, showDivider = showDivider) {
        DsSettingsRow(title = "/${skill.name}",
            leading = {
                ExtensionIconTile(logoUrl = skill.logo, fallbackIcon = DsRoundedIcons.Skills)
            },
            trailingText = category, showChevron = true, onClick = onClick)
    }
}

// ==================== TAB 2: INSTALLED PLUGINS ====================

@Composable
private fun InstalledPluginsTabView(
    plugins: List<InstalledPluginDto>,
    isLoading: Boolean,
    deletingPluginId: String?,
    onPluginClick: (InstalledPluginDto) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        Text(
            text = stringResource(R.string.skills_and_plugins_sub_screen_installed_bundles_extensions),
            style = AgclioDesign.typography.sectionTitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (isLoading && plugins.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                DsActivityIndicator(color = AppColors.info)
            }
        } else if (plugins.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.skills_and_plugins_sub_screen_no_plugin_bundles_installed_in_gemini_config),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            val listState = androidx.compose.foundation.lazy.rememberLazyListState()
            val bounce = ai.antigem.ui.components.rememberBouncyLazyScroll(listState)
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth().then(bounce.modifier),
                contentPadding = PaddingValues(bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()),
                verticalArrangement = Arrangement.spacedBy(SettingsDesign.ItemSpacing),
                userScrollEnabled = bounce.userScrollEnabled,
                overscrollEffect = bounce.overscrollEffect
            ) {
                itemsIndexed(plugins, key = { _, entry -> entry.name }) { index, plugin ->
                    InstalledPluginCard(
                        shape = SettingsDesign.groupShape(index, plugins.size),
                        showDivider = index < plugins.size - 1,
                        plugin = plugin,
                        isDeleting = deletingPluginId == plugin.name,
                        onClick = { onPluginClick(plugin) },
                    )
                }
            }
        }
    }
}

@Composable
private fun InstalledPluginCard(
    plugin: InstalledPluginDto,
    isDeleting: Boolean,
    onClick: () -> Unit,
    shape: androidx.compose.ui.graphics.Shape,
    showDivider: Boolean = false
) {
    DsGroupedListRow(shape = shape, showDivider = showDivider) {
        DsSettingsRow(
            title = plugin.displayName.ifBlank { plugin.name },
            subtitle = listOfNotNull(
                plugin.name,
                plugin.version.takeIf { it.isNotBlank() }?.let { "v$it" },
                if (plugin.isGlobal) stringResource(R.string.skills_and_plugins_sub_screen_global) else null
            ).joinToString(" · "),
            leading = { ExtensionIconTile(logoUrl = plugin.logo, fallbackIcon = DsRoundedIcons.Extensions) },
            trailing = if (isDeleting) ({ DsActivityIndicator() }) else null,
            showChevron = !isDeleting,
            enabled = !isDeleting,
            onClick = onClick,
        )
    }
}

@Composable
private fun InstalledPluginDetails(
    plugin: InstalledPluginDto,
    listState: LazyListState,
    availableSkills: List<SkillDefinitionDto>,
    isDeleting: Boolean,
    onDismiss: () -> Unit,
    onDelete: (InstalledPluginDto) -> Unit,
    onSkillClick: (SkillDefinitionDto) -> Unit,
) {
    var confirmDelete by remember(plugin.name) { mutableStateOf(false) }
    val title = plugin.displayName.ifBlank { plugin.name }
    val bounce = ai.antigem.ui.components.rememberBouncyLazyScroll(listState)
    SettingsSubPage(title = title, onBack = onDismiss, scrollContent = false) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().then(bounce.modifier),
            verticalArrangement = Arrangement.spacedBy(SettingsDesign.ItemSpacing),
            userScrollEnabled = bounce.userScrollEnabled,
            overscrollEffect = bounce.overscrollEffect,
        ) {
            if (plugin.description.isNotBlank()) {
                item { DsSectionFooter(plugin.description) }
            }
            if (plugin.skills.isNotEmpty()) {
                item {
                    DsSectionHeader(stringResource(R.string.skills_and_plugins_sub_screen_bundled_skills, plugin.skills.size.toString()))
                }
                itemsIndexed(plugin.skills) { index, skill ->
                    val detail = availableSkills.firstOrNull { skill.path.isNotBlank() && it.path == skill.path }
                        ?: availableSkills.firstOrNull { it.name.equals(skill.name, ignoreCase = true) }
                    DsGroupedListRow(
                        shape = SettingsDesign.groupShape(index, plugin.skills.size),
                        showDivider = index < plugin.skills.lastIndex,
                    ) {
                        DsSettingsRow(
                            title = "/${skill.name}",
                            subtitle = skill.description.takeIf(String::isNotBlank),
                            showChevron = detail != null,
                            onClick = detail?.let { match -> { onSkillClick(match) } },
                        )
                    }
                }
            }
            item {
                DsDangerRow(
                    label = stringResource(R.string.skills_and_plugins_sub_screen_delete_plugin_2),
                    icon = DsRoundedIcons.Delete,
                    enabled = !isDeleting,
                    onClick = { confirmDelete = true },
                )
            }
        }
    }

    if (confirmDelete) {
        DsConfirmDialog(
            title = stringResource(R.string.skills_and_plugins_sub_screen_delete_plugin),
            message = stringResource(R.string.skills_and_plugins_sub_screen_are_you_sure_you_want_to_delete, title, plugin.name),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = {
                confirmDelete = false
                if (!isDeleting) onDelete(plugin)
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

// ==================== TAB 3: GOOGLE PLUGINS STORE ====================

@Composable
private fun GooglePluginsStoreTabView(
    catalog: List<BuildWithGooglePluginItemDto>,
    isLoading: Boolean,
    installedPlugins: List<InstalledPluginDto>,
    installingPluginId: String?,
    onInstall: (String, String) -> Unit,
    onPluginClick: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        Text(
            text = stringResource(R.string.skills_and_plugins_sub_screen_official_build_with_google_plugins),
            style = AgclioDesign.typography.sectionTitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (isLoading && catalog.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                DsActivityIndicator(color = AppColors.info)
            }
        } else if (catalog.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.skills_and_plugins_sub_screen_no_official_google_plugins_catalog_available),
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            val listState = androidx.compose.foundation.lazy.rememberLazyListState()
            val bounce = ai.antigem.ui.components.rememberBouncyLazyScroll(listState)
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth().then(bounce.modifier),
                contentPadding = PaddingValues(bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()),
                verticalArrangement = Arrangement.spacedBy(SettingsDesign.ItemSpacing),
                userScrollEnabled = bounce.userScrollEnabled,
                overscrollEffect = bounce.overscrollEffect
            ) {
                itemsIndexed(catalog, key = { _, entry -> entry.plugin?.uid ?: "" }) { index, item ->
                    val p = item.plugin ?: return@itemsIndexed
                    val isInstalled = installedPlugins.any { it.name.equals(p.uid, ignoreCase = true) }
                    val isInstalling = installingPluginId == p.uid

                    GoogleCatalogPluginCard(
                        shape = SettingsDesign.groupShape(index, catalog.size),
                        showDivider = index < catalog.size - 1,
                        item = item,
                        isInstalled = isInstalled,
                        isInstalling = isInstalling,
                        onInstall = { onInstall(p.uid, p.name) },
                        onDetails = { onPluginClick(p.uid) },
                    )
                }
            }
        }
    }
}

@Composable
private fun GoogleCatalogPluginCard(
    item: BuildWithGooglePluginItemDto,
    isInstalled: Boolean,
    isInstalling: Boolean,
    onInstall: () -> Unit,
    onDetails: () -> Unit,
    shape: androidx.compose.ui.graphics.Shape,
    showDivider: Boolean = false
) {
    val p = item.plugin ?: return
    val hasDetails = p.description.isNotBlank() || item.versionShas.isNotEmpty()

    DsGroupedListRow(shape = shape, showDivider = showDivider) {
        DsSettingsRow(
            title = p.name,
            subtitle = listOf(p.uid, p.trustLevel).filter { it.isNotBlank() }.joinToString(" · "),
            leading = { ExtensionIconTile(logoUrl = null, fallbackIcon = DsRoundedIcons.Extensions) },
            showChevron = hasDetails,
            onClick = onDetails.takeIf { hasDetails },
            trailing = {
                if (isInstalled) DsStatusPill(
                    label = stringResource(R.string.claude_settings_screen_installed),
                    tone = DsStatusTone.SUCCESS, icon = DsRoundedIcons.Check
                ) else DsButton(
                    text = stringResource(R.string.claude_settings_screen_install),
                    onClick = onInstall, kind = DsButtonKind.PRIMARY,
                    enabled = !isInstalling, loading = isInstalling, minHeight = 36.dp
                )
            },
        )
    }
}

@Composable
private fun CatalogPluginDetails(
    item: BuildWithGooglePluginItemDto,
    onDismiss: () -> Unit,
) {
    val plugin = item.plugin ?: return
    val listState = rememberLazyListState()
    val bounce = ai.antigem.ui.components.rememberBouncyLazyScroll(listState)
    val versions = remember(item.versionShas) { item.versionShas.keys.toList() }
    SettingsSubPage(title = plugin.name, onBack = onDismiss, scrollContent = false) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().then(bounce.modifier),
            verticalArrangement = Arrangement.spacedBy(SettingsDesign.ItemSpacing),
            userScrollEnabled = bounce.userScrollEnabled,
            overscrollEffect = bounce.overscrollEffect,
        ) {
            if (plugin.description.isNotBlank()) {
                item { DsSectionFooter(plugin.description) }
            }
            if (versions.isNotEmpty()) {
                item { DsSectionHeader(stringResource(R.string.skills_and_plugins_sub_screen_versions)) }
                itemsIndexed(versions) { index, version ->
                    DsGroupedListRow(
                        shape = SettingsDesign.groupShape(index, versions.size),
                        showDivider = index < versions.lastIndex,
                    ) {
                        DsSettingsRow(title = version)
                    }
                }
            }
        }
    }
}

// ==================== SKILL DETAIL MARKDOWN DIALOG ====================

@Composable
fun SkillDetailMarkdownDialog(
    skill: SkillDefinitionDto,
    onDismiss: () -> Unit
) {
    SettingsSubPage(title = "/${skill.name}", onBack = onDismiss,
        titleLeading = {
            if (!skill.logo.isNullOrBlank()) AsyncImage(model = skill.logo, contentDescription = null, modifier = Modifier.size(24.dp))
            else Icon(DsRoundedIcons.Skills, contentDescription = null, modifier = Modifier.size(24.dp))
        }) {
        SettingsContentCard {
            if (!skill.displayName.isNullOrBlank()) {
                Text(
                    text = skill.displayName.orEmpty(),
                    style = AgclioDesign.typography.rowTitle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            AgentCliPath(skill.path.ifBlank { skill.discoveredIn }, title = "技能路径")
        }
        if (skill.content.isNotBlank()) SettingsContentCard {
            MarkdownContent(content = skill.content)
        } else DsEmptyState(icon = DsRoundedIcons.File,
            title = stringResource(R.string.skills_and_plugins_sub_screen_no_markdown_content_found_in_skill_md))
    }
}

@Composable
private fun ExtensionIconTile(
    logoUrl: String?,
    fallbackIcon: androidx.compose.ui.graphics.vector.ImageVector
) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)),
        contentAlignment = Alignment.Center
    ) {
        if (!logoUrl.isNullOrBlank()) {
            AsyncImage(
                model = logoUrl,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(24.dp).clip(RoundedCornerShape(6.dp))
            )
        } else {
            Icon(
                imageVector = fallbackIcon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
