package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource

import ai.antigem.data.agent.agy.AgyNativeField
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.selection.selectableGroup

private val AGY_RULE_ACTIONS = listOf(
    "command" to R.string.agclio_agy_permissions_rule_action_command,
    "read_file" to R.string.agclio_agy_permissions_rule_action_read_file,
    "write_file" to R.string.agclio_agy_permissions_rule_action_write_file,
    "mcp" to R.string.agclio_agy_permissions_rule_action_mcp,
    "read_url" to R.string.agclio_agy_permissions_rule_action_read_url,
    "execute_url" to R.string.agclio_agy_permissions_rule_action_execute_url,
    "unsandboxed" to R.string.agclio_agy_permissions_rule_action_unsandboxed
)

@Composable
private fun ruleActionPlaceholder(action: String): String {
    val example = when (action) {
        "command" -> "git status"
        "read_file" -> "/path/to/file"
        "write_file" -> "src/"
        "mcp" -> "server/tool"
        "read_url", "execute_url" -> "example.com"
        "unsandboxed" -> "docker ps"
        else -> null
    }
    return if (example == null) stringResource(R.string.agclio_agy_permissions_rule_target_hint) else stringResource(R.string.agclio_agy_permissions_rule_example, example)
}

private fun AgyNativeField?.stringOrNull(): String? =
    (this?.value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun AgyNativeField?.boolOrFalse(): Boolean =
    this?.value == JsonPrimitive(true)

private fun AgyNativeField?.stringList(): List<String> =
    (this?.value as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }

@Composable
internal fun AgyNativePermissionsPanel(
    fields: List<AgyNativeField>,
    enabled: Boolean,
    acpFullAccess: Boolean,
    onPatch: (path: List<String>, value: JsonElement?) -> Unit
) {
    val byPath = remember(fields) { fields.associateBy { it.path } }
    val agentModeField = byPath[listOf("agentMode")]
    val toolPermissionField = byPath[listOf("toolPermission")]
    val artifactReviewField = byPath[listOf("artifactReviewPolicy")]
    val sandboxField = byPath[listOf("enableTerminalSandbox")]
    val nonWorkspaceField = byPath[listOf("allowNonWorkspaceAccess")]
    val creditsField = byPath[listOf("useG1Credits")]
    val denyField = byPath[listOf("permissions", "deny")]
    val askField = byPath[listOf("permissions", "ask")]
    val allowField = byPath[listOf("permissions", "allow")]

    var showRulesPage by remember { mutableStateOf(false) }
    var confirmCredits by remember { mutableStateOf(false) }

    if (acpFullAccess) {
        DsHintBanner(text = stringResource(R.string.agclio_agy_permissions_bypassed))
    }

    // 1a. Agent Execution Mode (separated card so no single card bloats vertically)
    val rawMode = agentModeField.stringOrNull().orEmpty()
    val modeEditable = agentModeField?.structuredEditable != false
    val selectedMode = if (modeEditable && rawMode in setOf("", "auto", "accept-edits", "plan")) rawMode else ""
    SettingsSection(
        title = stringResource(R.string.agclio_agy_permissions_execution_mode),
        footer = if (modeEditable) {
            when (selectedMode) {
                "auto" -> stringResource(R.string.agclio_agy_permissions_auto_detail)
                "accept-edits" -> stringResource(R.string.agclio_agy_permissions_edit_detail)
                "plan" -> stringResource(R.string.agclio_agy_permissions_plan_detail)
                else -> stringResource(R.string.agclio_agy_permissions_default_detail)
            }
        } else null
    ) {
        if (!modeEditable) {
            DsHintBanner(text = stringResource(R.string.agclio_agy_permissions_nonstandard), tone = DsStatusTone.WARNING)
        } else {
            DsGroupedCard {
                DsOptionRow(
                    title = stringResource(R.string.agclio_agy_permissions_execution_mode),
                    options = listOf(
                        "" to stringResource(R.string.agclio_agy_permissions_default),
                        "auto" to stringResource(R.string.agclio_agy_permissions_auto),
                        "accept-edits" to stringResource(R.string.agclio_agy_permissions_edit_files),
                        "plan" to stringResource(R.string.agclio_agy_permissions_plan)
                    ).map { (v, l) -> DsSegmentOption(v, l) },
                    selected = selectedMode,
                    onSelect = { next ->
                        if (enabled && next != rawMode) {
                            onPatch(listOf("agentMode"), if (next.isEmpty()) null else JsonPrimitive(next))
                        }
                    },
                    enabled = enabled
                )
            }
        }
    }

    // 1b. Tool Permission Policy
    val rawToolPerm = toolPermissionField.stringOrNull()
    val toolPermEditable = toolPermissionField?.structuredEditable != false
    val selectedToolPerm = rawToolPerm?.takeIf {
        it in setOf("request-review", "proceed-in-sandbox", "strict", "always-proceed")
    } ?: "request-review"
    SettingsSection(
        title = stringResource(R.string.agclio_agy_permissions_tool_policy),
        footer = if (toolPermEditable) {
            when (selectedToolPerm) {
                "proceed-in-sandbox" -> stringResource(R.string.agclio_agy_permissions_sandbox_detail)
                "strict" -> stringResource(R.string.agclio_agy_permissions_strict_detail)
                "always-proceed" -> stringResource(R.string.agclio_agy_permissions_allow_always_detail)
                else -> if (rawToolPerm == null) stringResource(R.string.agclio_agy_permissions_ask_default_detail)
                    else stringResource(R.string.agclio_agy_permissions_ask_detail)
            }
        } else null
    ) {
        if (!toolPermEditable) {
            DsHintBanner(text = stringResource(R.string.agclio_agy_permissions_nonstandard), tone = DsStatusTone.WARNING)
        } else {
            DsGroupedCard {
                DsOptionRow(
                    title = stringResource(R.string.agclio_agy_permissions_tool_policy),
                    options = listOf(
                        "request-review" to stringResource(R.string.agclio_agy_permissions_ask),
                        "proceed-in-sandbox" to stringResource(R.string.agclio_agy_permissions_sandbox),
                        "strict" to stringResource(R.string.agclio_agy_permissions_strict),
                        "always-proceed" to stringResource(R.string.agclio_agy_permissions_allow_always)
                    ).map { (v, l) -> DsSegmentOption(v, l) },
                    selected = selectedToolPerm,
                    onSelect = { next ->
                        if (enabled && next != rawToolPerm) {
                            onPatch(listOf("toolPermission"), JsonPrimitive(next))
                        }
                    },
                    enabled = enabled
                )
            }
        }
    }

    // 1c. Artifact Review Policy
    val rawArtifact = artifactReviewField.stringOrNull()
    val artifactEditable = artifactReviewField?.structuredEditable != false
    val selectedArtifact = rawArtifact?.takeIf {
        it in setOf("asks-for-review", "agent-decides", "always-proceed")
    } ?: "asks-for-review"
    SettingsSection(
        title = stringResource(R.string.agclio_agy_permissions_artifact_review),
        footer = if (artifactEditable) {
            when (selectedArtifact) {
                "agent-decides" -> stringResource(R.string.agclio_agy_permissions_review_agent_detail)
                "always-proceed" -> stringResource(R.string.agclio_agy_permissions_review_auto_detail)
                else -> if (rawArtifact == null) stringResource(R.string.agclio_agy_permissions_review_default_detail)
                    else stringResource(R.string.agclio_agy_permissions_review_ask_detail)
            }
        } else null
    ) {
        if (!artifactEditable) {
            DsHintBanner(text = stringResource(R.string.agclio_agy_permissions_nonstandard), tone = DsStatusTone.WARNING)
        } else {
            DsGroupedCard {
                DsOptionRow(
                    title = stringResource(R.string.agclio_agy_permissions_artifact_review),
                    options = listOf(
                        "asks-for-review" to stringResource(R.string.agclio_agy_permissions_ask_always),
                        "agent-decides" to stringResource(R.string.agclio_agy_permissions_review_agent_decides),
                        "always-proceed" to stringResource(R.string.agclio_agy_permissions_auto)
                    ).map { (v, l) -> DsSegmentOption(v, l) },
                    selected = selectedArtifact,
                    onSelect = { next ->
                        if (enabled && next != rawArtifact) {
                            onPatch(listOf("artifactReviewPolicy"), JsonPrimitive(next))
                        }
                    },
                    enabled = enabled
                )
            }
        }
    }

    // 2. Sandbox, Access & Custom Rules (matches AGY Native CommandsSubScreen section 3)
    val totalRules = denyField.stringList().size + askField.stringList().size + allowField.stringList().size
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(title = stringResource(R.string.agclio_agy_permissions_sandbox_rules))
        DsGroupedCard {
            Column(modifier = Modifier.fillMaxWidth()) {
                val context = androidx.compose.ui.platform.LocalContext.current
                val sandboxOn = sandboxField.boolOrFalse()
                val sandboxEditable = sandboxField?.structuredEditable != false
                val toggleAgySandbox: (Boolean) -> Unit = { checked ->
                    ai.antigem.data.local.LocalCliSandboxPrefs.setEnabled(
                        context,
                        ai.antigem.data.local.LocalCliSandboxAgent.AGY,
                        checked
                    )
                    onPatch(listOf("enableTerminalSandbox"), JsonPrimitive(checked))
                }
                DsSettingsRow(
                    title = stringResource(R.string.agclio_agy_permissions_terminal_sandbox),
                    subtitle = if (!sandboxEditable) stringResource(R.string.agclio_agy_permissions_nonstandard_short)
                        else if (sandboxOn) stringResource(R.string.agclio_agy_permissions_sandbox_on)
                        else stringResource(R.string.agclio_agy_permissions_sandbox_off),
                    enabled = enabled && sandboxEditable,
                    onClick = { toggleAgySandbox(!sandboxOn) },
                    trailing = {
                        DsSwitch(
                            checked = sandboxOn,
                            enabled = enabled && sandboxEditable,
                            onCheckedChange = toggleAgySandbox
                        )
                    }
                )

                DsHairlineDivider(Modifier.padding(horizontal = AgclioDesign.spacing.lg))

                val nonWorkspaceOn = nonWorkspaceField.boolOrFalse()
                val nonWorkspaceEditable = nonWorkspaceField?.structuredEditable != false
                DsSettingsRow(
                    title = stringResource(R.string.agclio_agy_permissions_outside_workspace),
                    subtitle = if (!nonWorkspaceEditable) stringResource(R.string.agclio_agy_permissions_nonstandard_short)
                        else if (nonWorkspaceOn) stringResource(R.string.agclio_agy_permissions_outside_workspace_on)
                        else stringResource(R.string.agclio_agy_permissions_outside_workspace_off),
                    enabled = enabled && nonWorkspaceEditable,
                    trailing = {
                        DsSwitch(
                            checked = nonWorkspaceOn,
                            enabled = enabled && nonWorkspaceEditable,
                            onCheckedChange = { checked ->
                                onPatch(listOf("allowNonWorkspaceAccess"), JsonPrimitive(checked))
                            }
                        )
                    }
                )

                DsHairlineDivider(Modifier.padding(horizontal = AgclioDesign.spacing.lg))

                val creditsOn = creditsField.boolOrFalse()
                val creditsEditable = creditsField?.structuredEditable != false
                DsSettingsRow(
                    title = stringResource(R.string.agclio_agy_permissions_credits),
                    subtitle = if (!creditsEditable) stringResource(R.string.agclio_agy_permissions_nonstandard_short)
                        else if (creditsOn) stringResource(R.string.agclio_agy_permissions_credits_on)
                        else stringResource(R.string.agclio_agy_permissions_credits_off),
                    enabled = enabled && creditsEditable,
                    trailing = {
                        DsSwitch(
                            checked = creditsOn,
                            enabled = enabled && creditsEditable,
                            onCheckedChange = { checked ->
                                if (checked) confirmCredits = true
                                else onPatch(listOf("useG1Credits"), JsonPrimitive(false))
                            }
                        )
                    }
                )

                DsHairlineDivider(Modifier.padding(horizontal = AgclioDesign.spacing.lg))

                DsSettingsRow(
                    title = stringResource(R.string.agclio_agy_permissions_rule_list),
                    subtitle = stringResource(R.string.agclio_agy_permissions_rule_priority),
                    trailingText = stringResource(R.string.agclio_agy_permissions_rule_count, totalRules),
                    showChevron = true,
                    onClick = { showRulesPage = true }
                )
            }
        }
    }

    if (confirmCredits) {
        DsConfirmDialog(
            title = stringResource(R.string.agclio_agy_permissions_credits_confirm),
            message = stringResource(R.string.agclio_agy_permissions_credits_confirm_detail),
            confirmLabel = stringResource(R.string.agclio_agy_permissions_enable),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onDismiss = { confirmCredits = false },
            onConfirm = {
                confirmCredits = false
                onPatch(listOf("useG1Credits"), JsonPrimitive(true))
            }
        )
    }

    if (showRulesPage) {
        AgyNativeRulesSubPage(
            allowField = allowField,
            askField = askField,
            denyField = denyField,
            enabled = enabled,
            onBack = { showRulesPage = false },
            onPatch = onPatch
        )
    }
}

@Composable
private fun AgyNativeRulesSubPage(
    allowField: AgyNativeField?,
    askField: AgyNativeField?,
    denyField: AgyNativeField?,
    enabled: Boolean,
    onBack: () -> Unit,
    onPatch: (path: List<String>, value: JsonElement?) -> Unit
) {
    var showAdd by remember { mutableStateOf(false) }
    var action by remember { mutableStateOf("command") }
    var target by remember { mutableStateOf("") }
    var decision by remember { mutableStateOf("allow") }
    var selectedGroup by remember { mutableStateOf<String?>(null) }
    var requestedRemoval by remember { mutableStateOf<Pair<String, String>?>(null) }
    var query by remember(selectedGroup) { mutableStateOf("") }

    val fieldByKey = mapOf("allow" to allowField, "ask" to askField, "deny" to denyField)
    val ruleGroups = listOf(
        "deny" to stringResource(R.string.agclio_agy_permissions_deny_group),
        "ask" to stringResource(R.string.agclio_agy_permissions_ask_group),
        "allow" to stringResource(R.string.agclio_agy_permissions_allow_group)
    )

    SettingsSubPage(
        title = stringResource(R.string.agclio_agy_permissions_rule_list),
        onBack = onBack,
        actions = {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Add,
                onClick = { showAdd = true },
                contentDescription = stringResource(R.string.agclio_agy_permissions_add_rule),
                enabled = enabled
            )
        }
    ) {
        SettingsSectionFooter(stringResource(R.string.agclio_agy_permissions_rules_detail))
        DsSettingsGroup(ruleGroups.size, dividerStartIndent = 54.dp) { index ->
            val (key, title) = ruleGroups[index]
            val rules = fieldByKey[key].stringList()
            DsSettingsRow(
                title = title,
                icon = DsRoundedIcons.Security,
                trailingText = stringResource(R.string.agclio_agy_permissions_rule_count, rules.size),
                showChevron = true,
                onClick = { selectedGroup = key }
            )
        }
    }

    if (showAdd) {
        var chooseAction by remember { mutableStateOf(false) }
        val selectedField = fieldByKey[decision]
        val canEditGroup = selectedField?.structuredEditable != false
        val trimmed = target.trim()
        val validTarget = trimmed.isNotBlank() && trimmed.none { it.isISOControl() }
        val actionLabels = AGY_RULE_ACTIONS.map { (key, label) -> key to stringResource(label) }
        SettingsSheet(
            title = stringResource(R.string.agclio_agy_permissions_add_rule),
            dismissible = !chooseAction,
            onDismiss = { if (!chooseAction) showAdd = false },
            leading = {
                DsTopBarIconButton(
                    icon = if (chooseAction) DsRoundedIcons.Back else DsRoundedIcons.Close,
                    contentDescription = stringResource(if (chooseAction) R.string.agent_approval_panel_back else R.string.accounts_ui_cancel),
                    onClick = { if (chooseAction) chooseAction = false else showAdd = false }
                )
            },
            headerActions = {
                if (!chooseAction) {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Check,
                        contentDescription = stringResource(R.string.agclio_agy_permissions_add),
                        enabled = enabled && canEditGroup && validTarget,
                        onClick = {
                            val rule = "$action($trimmed)"
                            val existing = selectedField.stringList()
                            if (rule !in existing) {
                                onPatch(
                                    listOf("permissions", decision),
                                    JsonArray((existing + rule).map { JsonPrimitive(it) })
                                )
                            }
                            target = ""
                            showAdd = false
                        }
                    )
                }
            }
        ) {
            BackHandler(enabled = chooseAction) { chooseAction = false }
            DsMorphingContent(
                targetState = chooseAction,
                modifier = Modifier.fillMaxWidth(),
                direction = { _, to -> if (to) 1 else -1 },
                label = "agy_permission_rule_action"
            ) { choosing ->
                Column(modifier = if (choosing) Modifier.selectableGroup() else Modifier) {
                    if (choosing) {
                        actionLabels.forEach { (key, label) ->
                            DsChoiceRow(title = label, selected = action == key, onClick = {
                                action = key
                                chooseAction = false
                            })
                        }
                    } else {
                        DsSettingsRow(
                            title = stringResource(R.string.agclio_agy_permissions_add_rule),
                            trailingText = actionLabels.firstOrNull { it.first == action }?.second,
                            showChevron = true,
                            onClick = { chooseAction = true }
                        )
                        DsFormFieldRow(
                            value = target,
                            onValueChange = { target = it },
                            label = stringResource(R.string.agclio_agy_permissions_pattern, action),
                            placeholder = ruleActionPlaceholder(action),
                            required = true,
                            showDivider = false
                        )
                        DsOptionRow(
                            title = stringResource(R.string.agclio_agy_permissions_tool_policy),
                            options = listOf(
                                DsSegmentOption("allow", stringResource(R.string.agclio_agy_permissions_allow)),
                                DsSegmentOption("ask", stringResource(R.string.agclio_agy_permissions_ask)),
                                DsSegmentOption("deny", stringResource(R.string.agclio_agy_permissions_deny))
                            ),
                            selected = decision,
                            onSelect = { decision = it }
                        )
                        if (!canEditGroup) {
                            DsHintBanner(text = stringResource(R.string.agclio_agy_permissions_group_nonstandard), tone = DsStatusTone.WARNING)
                        }
                    }
                }
            }
        }
    }

    selectedGroup?.takeIf { requestedRemoval == null }?.let { key ->
        val title = ruleGroups.first { it.first == key }.second
        val field = fieldByKey[key]
        val rules = field.stringList()
        val editable = field?.structuredEditable != false
        SettingsSheet(title = title, onDismiss = { selectedGroup = null }) {
            if (!editable) {
                DsHintBanner(text = stringResource(R.string.agclio_agy_permissions_group_nonstandard), tone = DsStatusTone.WARNING)
            } else if (rules.isEmpty()) {
                SettingsSectionFooter(stringResource(R.string.agclio_agy_permissions_rules_empty))
            } else {
                if (rules.size >= 6) {
                    DsSearchField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = stringResource(R.string.agclio_settings_picker_search),
                        clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear)
                    )
                }
                val visible = if (rules.size >= 6) rules.filter { it.contains(query.trim(), ignoreCase = true) } else rules
                if (visible.isEmpty()) SettingsSectionFooter(stringResource(R.string.agclio_settings_picker_empty))
                DsSettingsGroup(visible.size, dividerStartIndent = 54.dp) { index ->
                    val rule = visible[index]
                    DsSettingsRow(
                        title = rule,
                        trailing = {
                            DsIconButton(
                                icon = DsRoundedIcons.Delete,
                                label = stringResource(R.string.agclio_agy_permissions_delete_rule),
                                enabled = enabled,
                                tint = MaterialTheme.colorScheme.error,
                                onClick = { requestedRemoval = key to rule }
                            )
                        }
                    )
                }
            }
        }
    }

    requestedRemoval?.let { (key, rule) ->
        val currentField = fieldByKey[key]
        val currentRules = currentField.stringList()
        DsConfirmDialog(
            title = stringResource(R.string.agclio_agy_permissions_delete_rule),
            message = rule,
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            confirmEnabled = enabled && currentField?.structuredEditable != false && rule in currentRules,
            onDismiss = { requestedRemoval = null },
            onConfirm = {
                if (enabled && currentField?.structuredEditable != false && rule in currentRules) {
                    val updated = currentRules.filterNot { it == rule }
                    val nextValue = if (updated.isEmpty()) null else JsonArray(updated.map { JsonPrimitive(it) })
                    onPatch(listOf("permissions", key), nextValue)
                }
                requestedRemoval = null
            }
        )
    }
}
