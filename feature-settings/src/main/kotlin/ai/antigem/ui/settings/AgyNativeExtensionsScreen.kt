package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyNativeConfigKind as Kind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigTarget
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun AgyNativeExtensionsScreen(initialTab: Int = 0) {
    var tab by remember(initialTab) { mutableStateOf(initialTab.coerceIn(0, 2)) }
    Column(Modifier.fillMaxSize().padding(top = LocalPageHeaderHeight.current)) {
        DsAdaptiveSlidingSelector(
            options = listOf(
                DsSegmentOption(0, stringResource(R.string.agclio_agy_extension_extensions)),
                DsSegmentOption(1, stringResource(R.string.agclio_agy_extension_plugins)),
                DsSegmentOption(2, stringResource(R.string.agclio_agy_extension_agents))
            ),
            selected = tab,
            onSelect = { tab = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = SettingsDesign.PageGutter, vertical = 8.dp)
        )
        CompositionLocalProvider(LocalPageHeaderHeight provides 0.dp) {
            DsSegmentedContent(
                selected = tab,
                indexOf = { it },
                modifier = Modifier.weight(1f).fillMaxWidth(),
                label = "agy_native_extensions_tab"
            ) { activeTab ->
                when (activeTab) {
                    0 -> AgyNativeCustomizationsScreen()
                    1 -> AgyNativePluginsScreen()
                    else -> AgyNativeAgentDefinitionsScreen()
                }
            }
        }
    }
}

@Composable
private fun AgyNativeCustomizationsScreen() {
    val context = LocalContext.current
    val manager = remember(context) { AgyNativeConfigManager(context) }
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    val project by IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val projectPath = project?.path?.takeIf { it.isNotBlank() }
    key(runtime.id, projectPath) {
        var workspaceScope by remember { mutableStateOf(false) }
        val workspace = if (workspaceScope) projectPath else null
        var selected by remember(workspace) { mutableStateOf<AgyNativeConfigTarget?>(null) }
        var addExpanded by remember(workspace) { mutableStateOf(false) }
        var addingKind by remember(workspace) { mutableStateOf(Kind.SKILL) }
        var addingName by remember(workspace) { mutableStateOf("") }
        var inventory by remember(workspace) { mutableStateOf<Map<Kind, List<String>>>(emptyMap()) }
        var errors by remember(workspace) { mutableStateOf<Map<Kind, String>>(emptyMap()) }
        var busy by remember(workspace) { mutableStateOf(true) }
        val namedKinds = if (workspace != null) listOf(Kind.SKILL, Kind.RULE, Kind.AGENT_MD, Kind.AGENT_DIR_MD)
            else listOf(Kind.SKILL, Kind.CLI_SKILL, Kind.LEGACY_SKILL, Kind.RULE, Kind.CLI_RULE, Kind.AGENT_MD, Kind.AGENT_DIR_MD)
        // AGY 走 Hub 时指令文件在服务端，本机编辑不生效，因此不再提供指令类入口。
        val fixedKinds = listOf(Kind.HOOKS, Kind.SKILLS_MANIFEST, Kind.RULES_MANIFEST)
        LaunchedEffect(workspace, selected) {
            if (selected != null) return@LaunchedEffect
            busy = true
            inventory = emptyMap()
            errors = emptyMap()
            try {
                for (kind in namedKinds) {
                    try {
                        inventory = inventory + (kind to manager.listNames(kind, workspace))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        errors = errors + (kind to (failure.message ?: context.getString(R.string.agclio_agy_extension_read_failed)))
                    }
                }
            } finally { busy = false }
        }
        val target = selected
        if (target != null) {
            Column(Modifier.fillMaxSize()) {
                DsSettingsGroup(1) {
                    DsSettingsRow(
                        title = target.name ?: target.kind.extensionTitle(),
                        subtitle = stringResource(R.string.agclio_agy_extension_back_extensions),
                        onClick = { selected = null }
                    )
                }
                Box(Modifier.weight(1f)) { AgyNativeConfigScreen(target.kind, target) }
            }
        } else {
            SettingsTopBarActions {
                DsTopBarExpandButton(
                    expanded = addExpanded,
                    onToggle = {
                        if (addExpanded) {
                            addExpanded = false
                        } else {
                            addingKind = namedKinds.first()
                            addingName = ""
                            addExpanded = true
                        }
                    },
                    contentDescription = stringResource(R.string.agclio_agy_extension_new_skill),
                    enabled = !busy
                )
            }
            SettingsPageBody {
                val invalidNameMessage = stringResource(R.string.agclio_agy_extension_invalid_format)
                val trimmedName = addingName.trim()
                val nameValid = trimmedName.isNotEmpty() &&
                    AgyNativeConfigTarget.validName(trimmedName) &&
                    (!addingKind.skill || trimmedName.matches(Regex("[a-z0-9][a-z0-9-]{0,127}"))) &&
                    inventory[addingKind]?.contains(trimmedName) != true
                DsTopBarExpandCard(
                    expanded = addExpanded,
                    title = when {
                        addingKind.skill -> stringResource(R.string.agclio_agy_extension_new_skill)
                        addingKind.agentDefinition -> stringResource(R.string.agclio_agy_extension_new_agent)
                        else -> stringResource(R.string.agclio_agy_extension_new_rule)
                    },
                    label = "agy_native_extension_add_card"
                ) {
                    DsOptionRow(
                        title = stringResource(R.string.agclio_agy_extension_extensions),
                        options = namedKinds.map { DsSegmentOption(it, it.extensionTitle()) },
                        selected = addingKind,
                        onSelect = { addingKind = it }
                    )
                    DsTextField(
                        value = addingName,
                        onValueChange = { addingName = it },
                        label = stringResource(R.string.agclio_agy_extension_file_name),
                        placeholder = "code-review",
                        singleLine = true,
                        isError = addingName.isNotBlank() && !nameValid,
                        supportingText = if (addingName.isNotBlank() && !nameValid) invalidNameMessage else null,
                        modifier = Modifier.fillMaxWidth()
                    )
                    DsActionPair(
                        secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                        primaryLabel = stringResource(R.string.agclio_agy_extension_edit),
                        primaryEnabled = nameValid && !busy,
                        onSecondary = { addExpanded = false },
                        onPrimary = {
                            val chosenKind = addingKind
                            val chosenName = trimmedName
                            addExpanded = false
                            addingName = ""
                            selected = AgyNativeConfigTarget(chosenKind, chosenName, workspace)
                        }
                    )
                }
                if (projectPath != null) {
                    DsAdaptiveSlidingSelector(
                        options = listOf(
                            DsSegmentOption(false, stringResource(R.string.agclio_agy_extension_global)),
                            DsSegmentOption(true, stringResource(R.string.agclio_agy_extension_workspace)),
                        ),
                        selected = workspaceScope,
                        onSelect = { workspaceScope = it },
                        size = DsSlidingSelectorSize.Compact,
                    )
                }
                if (workspace != null) SettingsSectionFooter(workspace)
                if (busy) DsLoadingRow(label = stringResource(R.string.agclio_agy_extension_loading_directory))

                val populatedKinds = namedKinds.filter { kind ->
                    !inventory[kind].isNullOrEmpty() || errors[kind] != null
                }
                if (!busy && populatedKinds.isEmpty()) {
                    DsEmptyState(
                        icon = DsRoundedIcons.Folder,
                        title = stringResource(R.string.agclio_agy_extension_empty_directory),
                        kind = DsEmptyStateKind.INLINE
                    )
                }
                for (kind in populatedKinds) {
                    DsSectionHeader(kind.extensionTitle())
                    val names = inventory[kind].orEmpty()
                    errors[kind]?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                    if (names.isNotEmpty()) {
                        DsSettingsGroup(names.size) { index ->
                            DsSettingsRow(
                                title = names[index],
                                showChevron = true,
                                onClick = { selected = AgyNativeConfigTarget(kind, names[index], workspace) }
                            )
                        }
                    }
                }


                SettingsSection(
                    title = stringResource(R.string.agclio_agy_extension_native_files),
                    footer = stringResource(R.string.agclio_agy_extension_directory_guide)
                ) {
                    DsSettingsGroup(fixedKinds.size) { index ->
                        val kind = fixedKinds[index]
                        DsSettingsRow(
                            title = kind.extensionTitle(),
                            showChevron = true,
                            onClick = { selected = AgyNativeConfigTarget(kind, workspace = workspace) }
                        )
                    }
                }
            }
        }
    }
}

/** Read-only native inventory; never selects a custom primary agent. */
@Composable
private fun AgyNativeAgentDefinitionsScreen() {
    val context = LocalContext.current
    val manager = remember(context) { AgyNativeConfigManager(context) }
    val runtime by remember(context) { RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = RuntimeEnvironments.current(context))
    val project by IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val projectPath = project?.path?.takeIf { it.isNotBlank() }
    key(runtime.id, projectPath) {
        var workspaceScope by remember { mutableStateOf(projectPath != null) }
        val workspace = if (workspaceScope) projectPath else null
        var busy by remember(workspace) { mutableStateOf(true) }
        var output by remember(workspace) { mutableStateOf<String?>(null) }
        var error by remember(workspace) { mutableStateOf<String?>(null) }
        LaunchedEffect(workspace) {
            busy = true
            output = null
            error = null
            try {
                output = manager.listAgentDefinitions(workspace)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: context.getString(R.string.agclio_agy_extension_agents_failed)
            } finally {
                busy = false
            }
        }
        SettingsPageBody {
            if (projectPath != null) {
                DsAdaptiveSlidingSelector(
                    options = listOf(
                        DsSegmentOption(false, stringResource(R.string.agclio_agy_extension_home)),
                        DsSegmentOption(true, stringResource(R.string.agclio_agy_extension_workspace)),
                    ),
                    selected = workspaceScope,
                    onSelect = { workspaceScope = it },
                    size = DsSlidingSelectorSize.Compact,
                )
            }
            if (busy) DsLoadingRow(label = stringResource(R.string.agclio_agy_extension_cli_reading))
            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            output?.let { value ->
                if (value.isBlank()) {
                    if (!busy) DsEmptyState(
                        icon = DsRoundedIcons.Account,
                        title = stringResource(R.string.agclio_agy_extension_no_agents),
                        kind = DsEmptyStateKind.INLINE
                    )
                } else DsGroupedCard {
                    Text(
                        value,
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            SettingsSectionFooter(stringResource(R.string.agclio_agy_extension_agents_guide))
        }
    }
}

@Composable
private fun Kind.extensionTitle(): String = when (this) {
    Kind.SKILL -> stringResource(R.string.agclio_agy_extension_shared_skills)
    Kind.CLI_SKILL -> stringResource(R.string.agclio_agy_extension_cli_skills)
    Kind.LEGACY_SKILL -> stringResource(R.string.agclio_agy_extension_legacy_skills)
    Kind.RULE -> stringResource(R.string.agclio_agy_extension_rules)
    Kind.CLI_RULE -> stringResource(R.string.agclio_agy_extension_cli_rules)
    Kind.AGENT_MD -> stringResource(R.string.agclio_agy_extension_agents_files)
    Kind.AGENT_DIR_MD -> stringResource(R.string.agclio_agy_extension_agent_dirs)
    Kind.HOOKS -> stringResource(R.string.agclio_agy_extension_hooks)
    Kind.SKILLS_MANIFEST -> stringResource(R.string.agclio_agy_extension_skill_manifest)
    Kind.RULES_MANIFEST -> stringResource(R.string.agclio_agy_extension_rules_manifest)
    else -> title
}
