package com.agclio.ui.claude

import com.agclio.core.resources.R
import com.agclio.data.agent.claude.ClaudeConfigManager
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind
import com.agclio.ui.designsystem.DsFormFieldRow
import com.agclio.ui.designsystem.DsFullScreenDialog
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.LocalPageHeaderHeight
import com.agclio.ui.settings.SettingsSheet
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.unit.dp

private enum class PermissionRuleGroup(val key: String, val titleRes: Int, val decisionRes: Int) {
    ALLOW("allow", R.string.agclio_claude_rule_allow_list, R.string.settings_dialog_allow),
    ASK("ask", R.string.agclio_claude_rule_ask_list, R.string.settings_dialog_ask),
    DENY("deny", R.string.agclio_claude_rule_deny_list, R.string.settings_dialog_deny),
}

@Composable
internal fun ClaudePermissionRules(config: ClaudeConfigManager) {
    val settings by config.settings.collectAsStateWithLifecycle()
    val enabled = settings != null
    val ruleLists = remember(config, settings) {
        PermissionRuleGroup.entries.associateWith { config.rules(it.key) }
    }
    var adding by remember(config) { mutableStateOf(false) }
    var activeGroup by remember(config) { mutableStateOf<PermissionRuleGroup?>(null) }
    var decision by remember(config) { mutableStateOf(PermissionRuleGroup.ALLOW) }

    DsSettingsGroup(1) {
        DsSettingsRow(
            title = stringResource(R.string.claude_settings_screen_add_a_rule),
            icon = DsRoundedIcons.Add,
            showChevron = true,
            enabled = enabled,
            onClick = { adding = true },
        )
    }
    DsSettingsGroup(PermissionRuleGroup.entries.size, dividerStartIndent = 54.dp) { index ->
        val group = PermissionRuleGroup.entries[index]
        DsSettingsRow(
            title = stringResource(group.titleRes),
            icon = DsRoundedIcons.Security,
            trailingText = ruleLists.getValue(group).size.toString(),
            showChevron = true,
            enabled = enabled,
            onClick = { activeGroup = group },
        )
    }
    if (adding) {
        ClaudePermissionRuleForm(
            decision = decision,
            onDecision = { decision = it },
            enabled = enabled,
            onDismiss = { adding = false },
            onAdd = { rule ->
                config.addRule(decision.key, rule)
                adding = false
            },
        )
    }
    activeGroup?.let { group ->
        ClaudePermissionRuleList(
            title = stringResource(group.titleRes),
            rules = ruleLists.getValue(group),
            enabled = enabled,
            onDismiss = { activeGroup = null },
            onRemove = { rule ->
                if (rule in config.rules(group.key)) config.removeRule(group.key, rule)
            },
        )
    }
}

@Composable
private fun ClaudePermissionRuleForm(
    decision: PermissionRuleGroup,
    onDecision: (PermissionRuleGroup) -> Unit,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onAdd: (String) -> Unit,
) {
    var expression by remember { mutableStateOf("") }
    SettingsSheet(
        title = stringResource(R.string.claude_settings_screen_add_a_rule),
        onDismiss = onDismiss,
        leading = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Close,
                contentDescription = stringResource(R.string.accounts_ui_cancel),
                onClick = onDismiss,
            )
        },
        headerActions = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Check,
                contentDescription = stringResource(R.string.browser_screen_add),
                enabled = enabled && expression.isNotBlank(),
                onClick = { onAdd(expression) },
            )
        },
    ) {
        DsGroupedCard {
            DsFormFieldRow(
                label = stringResource(R.string.agclio_claude_rule_expression),
                value = expression,
                onValueChange = { expression = it },
                placeholder = stringResource(R.string.claude_settings_screen_bash_npm_run_test),
                enabled = enabled,
            )
            DsOptionRow(
                title = stringResource(R.string.agclio_claude_rule_decision),
                options = PermissionRuleGroup.entries.map { group ->
                    DsSegmentOption(group, stringResource(group.decisionRes))
                },
                selected = decision,
                onSelect = onDecision,
            )
        }
        DsSectionFooter(text = stringResource(R.string.claude_settings_screen_rules_use_the_cli_syntax_bash_npm))
    }
}

@Composable
private fun ClaudePermissionRuleList(
    title: String,
    rules: List<String>,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onRemove: (String) -> Unit,
) {
    var pendingRemoval by remember { mutableStateOf<String?>(null) }
    DsFullScreenDialog(onDismissRequest = onDismiss) {
        DsPageFrame(
            overlayHeader = true,
            header = {
                DsTopBar(
                    title = title,
                    navigationIcon = DsRoundedIcons.Back,
                    navigationDescription = stringResource(R.string.agent_approval_panel_back),
                    onNavigateBack = onDismiss,
                )
            },
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = AgclioDesign.spacing.lg,
                    top = LocalPageHeaderHeight.current + AgclioDesign.spacing.sm,
                    end = AgclioDesign.spacing.lg,
                    bottom = AgclioDesign.spacing.lg,
                ),
            ) {
                if (rules.isEmpty()) {
                    item {
                        DsEmptyState(
                            icon = DsRoundedIcons.Security,
                            title = stringResource(R.string.claude_settings_screen_no_rules),
                            kind = DsEmptyStateKind.INLINE,
                        )
                    }
                }
                items(rules) { rule ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = AgclioDesign.spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SelectionContainer(modifier = Modifier.weight(1f)) {
                            Text(text = rule, style = AgclioDesign.typography.codeInline)
                        }
                        DsIconButton(
                            icon = DsRoundedIcons.Delete,
                            label = stringResource(R.string.browser_screen_remove),
                            enabled = enabled,
                            onClick = { pendingRemoval = rule },
                        )
                    }
                    DsHairlineDivider()
                }
            }
        }
        pendingRemoval?.let { rule ->
            DsConfirmDialog(
                title = stringResource(R.string.agclio_claude_rule_remove_title),
                confirmLabel = stringResource(R.string.browser_screen_remove),
                dismissLabel = stringResource(R.string.accounts_ui_cancel),
                destructive = true,
                confirmEnabled = enabled && rule in rules,
                onDismiss = { pendingRemoval = null },
                onConfirm = {
                    pendingRemoval = null
                    onRemove(rule)
                },
            )
        }
    }
}
