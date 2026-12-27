package ai.antigem.ui.settings

import ai.antigem.theme.rememberDsPopupTriggerState
import ai.antigem.ui.designsystem.dsPopupMenuTrigger
import ai.antigem.core.resources.R
import ai.antigem.data.remote.AgyHubClient
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.ui.designsystem.DsInsetBlock

internal data class PermissionGrantRule(
    val action: String,
    val pattern: String,
    val decision: String,
    val rawString: String
) {
    val actionLabelRes: Int?
        get() = when (action.lowercase()) {
            "command" -> R.string.review_ui_action_command
            "mcp" -> R.string.review_ui_action_mcp
            "read_file" -> R.string.review_ui_action_read_file
            "write_file" -> R.string.review_ui_action_write_file
            else -> null
        }

    companion object {
        fun parse(raw: String, decision: String): PermissionGrantRule {
            val parenStart = raw.indexOf('(')
            val parenEnd = raw.lastIndexOf(')')
            if (parenStart != -1 && parenEnd > parenStart) {
                val action = raw.substring(0, parenStart).trim()
                val pattern = raw.substring(parenStart + 1, parenEnd).trim()
                return PermissionGrantRule(action, pattern, decision.uppercase(), raw)
            }
            return PermissionGrantRule("command", raw, decision.uppercase(), raw)
        }
    }
}

@Composable
internal fun PermissionRulesSubPage(
    allRules: List<PermissionGrantRule>,
    onAddPermissionRule: (action: String, pattern: String, decision: String) -> Unit,
    onRemovePermissionRule: (rawRule: String) -> Unit,
    onChangePermissionRuleDecision: (rawRule: String, newDecision: String) -> Unit,
    onBack: () -> Unit
) {
    var selectedFilter by remember { mutableStateOf("ALL") }
    var showAddRuleCard by remember { mutableStateOf(false) }
    val filteredRules = remember(allRules, selectedFilter) {
        if (selectedFilter == "ALL") allRules
        else allRules.filter { it.action.equals(selectedFilter, ignoreCase = true) }
    }

    SettingsSubPage(
        title = "权限规则",
        onBack = {
            showAddRuleCard = false
            onBack()
        }
    ) {
        DsSectionHeader(
            title = "权限规则",
            trailingAction = {
                DsTopBarExpandButton(
                    expanded = showAddRuleCard,
                    onToggle = { showAddRuleCard = !showAddRuleCard },
                    contentDescription = stringResource(R.string.settings_dialog_add_rule)
                )
            }
        )
        AddPermissionRuleExpandCard(
            expanded = showAddRuleCard,
            onDismiss = { showAddRuleCard = false },
            onAdd = { act, pat, dec ->
                onAddPermissionRule(act, pat, dec)
                showAddRuleCard = false
            }
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val filters = listOf(
                "ALL" to stringResource(R.string.permission_rule_filter_all),
                "command" to stringResource(R.string.review_ui_action_command),
                "mcp" to stringResource(R.string.review_ui_action_mcp),
                "read_file" to stringResource(R.string.review_ui_action_read_file),
                "write_file" to stringResource(R.string.review_ui_action_write_file)
            )
            filters.forEach { (key, label) ->
                val count = if (key == "ALL") allRules.size else allRules.count { it.action.equals(key, ignoreCase = true) }
                DsPresetChip(
                    label = stringResource(R.string.permission_rule_filter_count, label, count),
                    selected = selectedFilter == key,
                    onClick = { selectedFilter = key }
                )
            }
        }

        if (filteredRules.isEmpty()) {
            Text(
                text = if (allRules.isEmpty()) "暂无自定义规则，将使用全局安全预设。" else "当前筛选条件下没有规则。",
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp)
            )
        } else {
            filteredRules.forEach { rule ->
                SettingsContentCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            DsStatusPill(
                                label = rule.actionLabelRes?.let { stringResource(it) } ?: rule.action,
                                tone = DsStatusTone.NEUTRAL
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = rule.pattern,
                                style = AgclioDesign.typography.codeInline,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        DsIconButton(
                            icon = DsRoundedIcons.Delete,
                            label = stringResource(R.string.settings_dialog_delete_rule),
                            onClick = { onRemovePermissionRule(rule.rawString) },
                            tint = MaterialTheme.colorScheme.error.copy(alpha = 0.7f),
                            iconSize = 18.dp
                        )
                    }
                    PermissionDecisionChoices(
                        selected = rule.decision,
                        onSelect = { decision ->
                            if (!rule.decision.equals(decision, ignoreCase = true)) {
                                onChangePermissionRuleDecision(rule.rawString, decision)
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
internal fun ProjectOverridesSubPage(
    projectsList: List<AgyHubClient.ProjectItem>,
    isProjectsLoading: Boolean,
    onSetProjectInheritGlobal: (AgyHubClient.ProjectItem) -> Unit,
    onSetProjectPreset: (AgyHubClient.ProjectItem, presetId: String) -> Unit,
    onSetProjectReview: (AgyHubClient.ProjectItem, review: String) -> Unit,
    onBack: () -> Unit
) {
    SettingsSubPage(title = "项目规则", onBack = onBack) {
        var menuProjectId by remember { mutableStateOf<String?>(null) }
        if (isProjectsLoading && projectsList.isEmpty()) {
            DsLoadingRow(stringResource(R.string.bridge_ui_checking))
        } else if (projectsList.isEmpty()) {
            Text(
                text = "尚未注册任何工作区项目。",
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            projectsList.forEach { project ->
                SettingsContentCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = project.name.ifBlank { project.id },
                                style = AgclioDesign.typography.rowTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = project.id,
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        DsStatusPill(
                            label = if (project.isInheritingGlobal) stringResource(R.string.settings_dialog_inherits_global) else stringResource(R.string.settings_dialog_custom_override),
                            tone = if (project.isInheritingGlobal) DsStatusTone.SUCCESS else DsStatusTone.WARNING
                        )
                        Box {
                            val popupTrigger = rememberDsPopupTriggerState()
                            DsIconButton(
                                icon = DsRoundedIcons.More,
                                label = "${project.name.ifBlank { project.id }} 权限预设",
                                onClick = { menuProjectId = project.id },
                                modifier = Modifier.dsPopupMenuTrigger(expanded = menuProjectId == project.id, trigger = popupTrigger, onOpen = { menuProjectId = project.id }),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            DsAnchoredPopup(
                                expanded = menuProjectId == project.id, trigger = popupTrigger,
                                onDismissRequest = { if (menuProjectId == project.id) menuProjectId = null },
                                fitContent = true
                            ) {
                                if (!project.isInheritingGlobal) {
                                    DsActionItem(
                                        text = { Text(stringResource(R.string.settings_dialog_set_to_inherit_global_settings)) },
                                        leadingIcon = { Icon(DsRoundedIcons.Refresh, null) },
                                        onClick = { menuProjectId = null; onSetProjectInheritGlobal(project) }
                                    )
                                    DsHairlineDivider()
                                }
                                DsActionItem(
                                    text = { Text("权限预设：${stringResource(R.string.settings_dialog_default)}") },
                                    onClick = { menuProjectId = null; onSetProjectPreset(project, "manual") }
                                )
                                DsActionItem(
                                    text = { Text("权限预设：${stringResource(R.string.settings_dialog_machine)}") },
                                    onClick = { menuProjectId = null; onSetProjectPreset(project, "wide") }
                                )
                                DsActionItem(
                                    text = { Text("权限预设：${stringResource(R.string.settings_dialog_turbo)}") },
                                    onClick = { menuProjectId = null; onSetProjectPreset(project, "auto") }
                                )
                            }
                        }
                    }
                    val selectedReview = project.artifactReviewMode ?: "ARTIFACT_REVIEW_MODE_UNSPECIFIED"
                    val reviewSubtitle = when (selectedReview) {
                        "ARTIFACT_REVIEW_MODE_UNSPECIFIED" -> "跟随全局成果审阅策略"
                        "ARTIFACT_REVIEW_MODE_ALWAYS" -> "请求人工审阅"
                        "ARTIFACT_REVIEW_MODE_AUTO" -> "按需审阅"
                        else -> "无需人工审阅"
                    }
                    DsOptionRow(
                        title = "成果审阅",
                        subtitle = reviewSubtitle,
                        options = listOf(
                            DsSegmentOption("ARTIFACT_REVIEW_MODE_UNSPECIFIED", "跟随全局"),
                            DsSegmentOption("ARTIFACT_REVIEW_MODE_ALWAYS", "询问"),
                            DsSegmentOption("ARTIFACT_REVIEW_MODE_AUTO", "智能"),
                            DsSegmentOption("ARTIFACT_REVIEW_MODE_TURBO", "自动")
                        ),
                        selected = selectedReview,
                        onSelect = { mode -> onSetProjectReview(project, mode) }
                    )
                }
            }
        }
    }
}

@Composable
private fun AddPermissionRuleExpandCard(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onAdd: (action: String, pattern: String, decision: String) -> Unit
) {
    var selectedAction by remember { mutableStateOf("command") }
    var patternText by remember { mutableStateOf("") }
    var selectedDecision by remember { mutableStateOf("ALLOW") }

    LaunchedEffect(expanded) {
        if (expanded) {
            selectedAction = "command"
            patternText = ""
            selectedDecision = "ALLOW"
        }
    }

    val quickTemplates = remember(selectedAction) {
        when (selectedAction) {
            "command" -> listOf("*", "npm*", "git*", "python3*", "cargo*", "rm*")
            "mcp" -> listOf("*", "local_tools/*", "filesystem/*", "test_memory/*")
            "read_file" -> listOf("*", "/home/cat/.gemini", "/opt/*", "/tmp/*")
            "write_file" -> listOf("*", "/home/cat/extra/*", "/tmp/*")
            else -> listOf("*")
        }
    }

    val actionOptions = listOf(
        Triple("command", stringResource(R.string.review_ui_action_command), stringResource(R.string.review_ui_action_command_description)),
        Triple("mcp", stringResource(R.string.review_ui_action_mcp), stringResource(R.string.review_ui_action_mcp_description)),
        Triple("read_file", stringResource(R.string.review_ui_action_read_file), stringResource(R.string.review_ui_action_read_file_description)),
        Triple("write_file", stringResource(R.string.review_ui_action_write_file), stringResource(R.string.review_ui_action_write_file_description))
    )

    DsTopBarExpandCard(
        expanded = expanded,
        title = stringResource(R.string.settings_dialog_add_permission_grant_rule),
        autoScrollToTop = false,
        label = "add_permission_rule_expand_card"
    ) {
        // Step 1: Select Action
        DsGroupedCard {
            DsOptionRow(
                title = stringResource(R.string.settings_dialog_1_operation_type),
                subtitle = actionOptions.firstOrNull { it.first == selectedAction }?.third?.takeIf { it.isNotBlank() },
                options = actionOptions.map { (key, label, _) -> DsSegmentOption(key, label) },
                selected = selectedAction,
                onSelect = { key ->
                    selectedAction = key
                    if (patternText.isBlank() || patternText == "*") {
                        patternText = if (key == "mcp" || key == "command") "*" else ""
                    }
                }
            )
        }

        // Step 2: Target Pattern
        Text(stringResource(R.string.settings_dialog_2_target_pattern), style = AgclioDesign.typography.rowTitle)
        DsTextField(
            value = patternText,
            onValueChange = { patternText = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = when (selectedAction) {
                "command" -> stringResource(R.string.settings_dialog_e_g_npm_git)
                "mcp" -> stringResource(R.string.settings_dialog_e_g_local_tools)
                "read_file" -> stringResource(R.string.settings_dialog_e_g_home_cat_gemini)
                "write_file" -> stringResource(R.string.settings_dialog_e_g_home_cat_extra)
                else -> stringResource(R.string.settings_dialog_e_g)
            },
            singleLine = true
        )

        // Quick Templates
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            quickTemplates.forEach { tpl ->
                DsPresetChip(
                    label = tpl,
                    selected = patternText == tpl,
                    onClick = { patternText = tpl }
                )
            }
        }

        // Step 3: Decision
        Text(stringResource(R.string.settings_dialog_3_policy_decision), style = AgclioDesign.typography.rowTitle)
        PermissionDecisionChoices(
            selected = selectedDecision,
            onSelect = { selectedDecision = it }
        )

        // Preview
        if (patternText.isNotBlank()) {
            DsInsetBlock(Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(R.string.settings_dialog_rule, selectedAction, patternText.trim(), selectedDecision),
                    style = AgclioDesign.typography.codeInline,
                    modifier = Modifier.padding(8.dp)
                )
            }
        }

        DsActionPair(
            secondaryLabel = stringResource(R.string.accounts_ui_cancel),
            primaryLabel = stringResource(R.string.settings_dialog_save_rule),
            primaryEnabled = patternText.isNotBlank(),
            onSecondary = onDismiss,
            onPrimary = { onAdd(selectedAction, patternText.trim(), selectedDecision) }
        )
    }
}

/** Explicit tap selection: permission changes must not be committed by a drag gesture. */
@Composable
private fun PermissionDecisionChoices(
    selected: String,
    onSelect: (String) -> Unit
) {
    val decisions = listOf(
        "ALLOW" to stringResource(R.string.settings_dialog_allow),
        "DENY" to stringResource(R.string.settings_dialog_deny),
        "ASK" to stringResource(R.string.settings_dialog_ask)
    )
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
    ) {
        decisions.forEach { (key, label) ->
            DsPresetChip(
                label = label,
                selected = selected.equals(key, ignoreCase = true),
                onClick = { onSelect(key) }
            )
        }
    }
}
