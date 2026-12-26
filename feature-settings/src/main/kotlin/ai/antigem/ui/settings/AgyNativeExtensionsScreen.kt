package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyNativeConfigKind as Kind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigTarget
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.selection.selectableGroup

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
        var showAdd by remember(workspace) { mutableStateOf(false) }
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
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Add,
                    onClick = {
                        addingKind = namedKinds.first()
                        addingName = ""
                        showAdd = true
                    },
                    contentDescription = stringResource(R.string.agclio_agy_extension_new_skill),
                    enabled = !busy
                )
            }
            SettingsPageBody {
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
                    errors[kind]?.let { CliIssueSummary(stringResource(R.string.agclio_agy_extension_read_failed), it) }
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
            if (showAdd) {
                var chooseKind by remember { mutableStateOf(false) }
                val trimmedName = addingName.trim()
                val nameValid = trimmedName.isNotEmpty() &&
                    AgyNativeConfigTarget.validName(trimmedName) &&
                    (!addingKind.skill || trimmedName.matches(Regex("[a-z0-9][a-z0-9-]{0,127}"))) &&
                    inventory[addingKind]?.contains(trimmedName) != true
                val title = when {
                    chooseKind -> R.string.agclio_agy_extension_extensions
                    addingKind.skill -> R.string.agclio_agy_extension_new_skill
                    addingKind.agentDefinition -> R.string.agclio_agy_extension_new_agent
                    else -> R.string.agclio_agy_extension_new_rule
                }
                SettingsSheet(
                    title = stringResource(title),
                    dismissible = !chooseKind,
                    onDismiss = { if (!chooseKind) showAdd = false },
                    leading = {
                        DsTopBarIconButton(
                            icon = if (chooseKind) DsRoundedIcons.Back else DsRoundedIcons.Close,
                            contentDescription = stringResource(if (chooseKind) R.string.agent_approval_panel_back else R.string.accounts_ui_cancel),
                            onClick = { if (chooseKind) chooseKind = false else showAdd = false }
                        )
                    },
                    headerActions = {
                        if (!chooseKind) {
                            DsTopBarIconButton(
                                icon = DsRoundedIcons.Check,
                                contentDescription = stringResource(R.string.agclio_agy_extension_edit),
                                enabled = nameValid && !busy,
                                onClick = {
                                    selected = AgyNativeConfigTarget(addingKind, trimmedName, workspace)
                                    showAdd = false
                                    addingName = ""
                                }
                            )
                        }
                    }
                ) {
                    BackHandler(enabled = chooseKind) { chooseKind = false }
                    DsMorphingContent(
                        targetState = chooseKind,
                        modifier = Modifier.fillMaxWidth(),
                        direction = { _, to -> if (to) 1 else -1 },
                        label = "agy_native_extension_kind"
                    ) { choosing ->
                        Column(modifier = if (choosing) Modifier.selectableGroup() else Modifier) {
                            if (choosing) {
                                namedKinds.forEach { kind ->
                                    DsChoiceRow(title = kind.extensionTitle(), selected = addingKind == kind, onClick = {
                                        addingKind = kind
                                        chooseKind = false
                                    })
                                }
                            } else {
                                if (namedKinds.size in 2..5) {
                                    DsOptionRow(
                                        title = stringResource(R.string.agclio_agy_extension_extensions),
                                        options = namedKinds.map { DsSegmentOption(it, it.extensionTitle()) },
                                        selected = addingKind,
                                        onSelect = { addingKind = it }
                                    )
                                } else {
                                    DsSettingsRow(
                                        title = stringResource(R.string.agclio_agy_extension_extensions),
                                        trailingText = addingKind.extensionTitle(),
                                        showChevron = true,
                                        onClick = { chooseKind = true }
                                    )
                                }
                                DsFormFieldRow(
                                    value = addingName,
                                    onValueChange = { addingName = it },
                                    label = stringResource(R.string.agclio_agy_extension_file_name),
                                    placeholder = "code-review",
                                    isError = addingName.isNotBlank() && !nameValid,
                                    supportingText = if (addingName.isNotBlank() && !nameValid)
                                        stringResource(R.string.agclio_agy_extension_invalid_format) else null,
                                    required = true,
                                    showDivider = false
                                )
                            }
                        }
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
        var showOutput by remember(workspace) { mutableStateOf(false) }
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
            error?.let { CliIssueSummary(stringResource(R.string.agclio_agy_extension_agents_failed), it) }
            output?.let { value ->
                if (value.isBlank()) {
                    if (!busy) DsEmptyState(
                        icon = DsRoundedIcons.Account,
                        title = stringResource(R.string.agclio_agy_extension_no_agents),
                        kind = DsEmptyStateKind.INLINE
                    )
                } else DsSettingsGroup(1) {
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_agy_extension_agents),
                        icon = DsRoundedIcons.Terminal,
                        showChevron = true,
                        onClick = { showOutput = true }
                    )
                }
            }
            SettingsSectionFooter(stringResource(R.string.agclio_agy_extension_agents_guide))
        }
        if (showOutput) {
            output?.takeIf { it.isNotBlank() }?.let { value ->
                SettingsSheet(
                    title = stringResource(R.string.agclio_agy_extension_agents),
                    onDismiss = { showOutput = false }
                ) {
                    DsLogPanel(lines = value.lines(), containerColor = Color.Transparent) { line ->
                        Text(text = line, style = AgclioDesign.typography.codeBlock)
                    }
                }
            }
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
